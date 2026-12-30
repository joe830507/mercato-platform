import io
import os
import subprocess
import unittest
from unittest.mock import patch

import start_iam as launcher


class LocalIamTest(unittest.TestCase):
    def setUp(self):
        self.output = io.StringIO()
        for change in (
            patch("sys.stdout", self.output), patch("sys.stderr", self.output),
            patch.dict(os.environ, {"JAVA_HOME": os.getcwd(), "KEYCLOAK_ADMIN_PASSWORD": "private-admin",
                                    "SPRING_APPLICATION_JSON": "private-config", "JAVA_TOOL_OPTIONS": "private-jvm"},
                       clear=True),
            patch.object(launcher.Path, "is_file", return_value=True),
            patch("start_iam.socket.getaddrinfo", return_value=[(0, 0, 0, "", ("127.0.0.1", 8180))]),
        ):
            change.start()
            self.addCleanup(change.stop)

    def tearDown(self):
        self.assertNotIn("private-", self.output.getvalue())

    @patch("start_iam.subprocess.run")
    @patch("start_iam.credentials")
    def test_scoped_children_and_failure(self, credentials, run):
        credentials.return_value = {
            f"MERCATO_{realm}_{client}_SECRET": f"private-{realm}-{client}"
            for realm in ("STAFF", "BUYER") for client in ("IAM_SYNC", "AUDIT_READER")
        }
        self.assertEqual(launcher.run(), 0)
        first, second = run.call_args_list
        for call in (first, second):
            self.assertNotIn("private-", str(call.args))
            self.assertEqual(call.kwargs["stdout"], subprocess.DEVNULL)
            self.assertEqual(call.kwargs["stderr"], subprocess.DEVNULL)
            self.assertTrue(call.kwargs["check"])
            self.assertFalse(set(call.kwargs["env"]) & set(os.environ))
        env = first.kwargs["env"]
        self.assertEqual(env["MERCATO_STAFF_IMPORT_ENABLED"], "true")
        self.assertEqual(set(env) & credentials.return_value.keys(), {"MERCATO_STAFF_IAM_SYNC_SECRET"})
        env = second.kwargs["env"]
        self.assertNotIn("MERCATO_STAFF_IMPORT_ENABLED", env)
        self.assertEqual(env["MERCATO_AUTHORIZATION_SOURCE"], "database")
        for feature in ("ADMIN_API", "SYNC", "EVENT_PULL"):
            self.assertEqual(env[f"MERCATO_IAM_{feature}_ENABLED"], "true")
        self.assertTrue(credentials.return_value.items() <= env.items())
        run.reset_mock()
        run.side_effect = RuntimeError("private-diagnostic")
        self.assertEqual(launcher.run(), 1)
        run.assert_called_once()

    @patch("start_iam.subprocess.run")
    @patch("start_iam.http.client.HTTPConnection")
    def test_reject_overrides_and_redirects(self, connection, run):
        for key, value in (("KEYCLOAK_PORT", "8180@example.invalid"), ("KEYCLOAK_PORT", "65536"),
                           ("MERCATO_STAFF_ISSUER_URI", "http://localhost@example.invalid"),
                           ("MERCATO_DB_URL", "jdbc:postgresql://example.invalid/mercato"),
                           ("SPRING_DATA_REDIS_HOST", "example.invalid")):
            with patch.dict(os.environ, {key: value}):
                self.assertEqual(launcher.run(), 1)
        connection.assert_not_called()
        connection.return_value.getresponse.return_value.status = 307
        self.assertEqual(launcher.run(), 1)
        connection.assert_called_once_with("127.0.0.1", 8180, timeout=10)
        connection.return_value.request.assert_called_once()
        run.assert_not_called()
