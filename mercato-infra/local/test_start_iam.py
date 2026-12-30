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
                                    "MERCATO_DB_PASSWORD": "private-db",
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
            self.assertIsNone(call.kwargs.get("stdout"))
            self.assertIsNone(call.kwargs.get("stderr"))
            self.assertFalse(call.kwargs.get("capture_output"))
            self.assertTrue(call.kwargs["check"])
            self.assertEqual(set(call.kwargs["env"]) & set(os.environ), {"MERCATO_DB_PASSWORD"})
            self.assertEqual(call.kwargs["env"]["MERCATO_DB_PASSWORD"], "private-db")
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
        run.side_effect = subprocess.CalledProcessError(1, "private-diagnostic")
        self.assertEqual(launcher.run(), 1)
        run.assert_called_once()
        self.assertIn("Failed during staff import", self.output.getvalue())

    def test_prerequisite_hints(self):
        with patch.dict(os.environ, {"JAVA_HOME": ""}):
            self.assertEqual(launcher.run(), 1)
            self.assertIn("JAVA_HOME", self.output.getvalue())
        with patch.object(launcher.Path, "is_file", side_effect=[True, False]):
            self.assertEqual(launcher.run(), 1)
            self.assertIn("./mvnw -DskipTests package", self.output.getvalue())

    @patch("start_iam.subprocess.run")
    @patch("start_iam.http.client.HTTPConnection")
    def test_keycloak_hints(self, connection, run):
        client = connection.return_value
        client.request.side_effect = ConnectionRefusedError("private-details")
        self.assertEqual(launcher.run(), 1)
        self.assertIn("Cannot reach local Keycloak", self.output.getvalue())
        client.request.side_effect = None
        client.getresponse.return_value.status = 401
        self.assertEqual(launcher.run(), 1)
        self.assertIn("administrator login failed", self.output.getvalue())
        with patch("start_iam.request", side_effect=[{"access_token": "private-token"}, []]):
            self.assertEqual(launcher.run(), 1)
            self.assertIn("Missing client mercato-iam-sync in mercato-staff", self.output.getvalue())
        run.assert_not_called()

    @patch("start_iam.subprocess.run")
    @patch("start_iam.http.client.HTTPConnection")
    def test_reject_overrides_and_redirects(self, connection, run):
        for key, value in (("KEYCLOAK_PORT", "8180@example.invalid"), ("KEYCLOAK_PORT", "65536"),
                           ("MERCATO_STAFF_ISSUER_URI", "http://localhost@example.invalid"),
                           ("MERCATO_DB_URL", "jdbc:postgresql://example.invalid/mercato"),
                           ("SPRING_DATA_REDIS_HOST", "example.invalid")):
            with patch.dict(os.environ, {key: value}):
                self.assertEqual(launcher.run(), 1)
                self.assertIn(key, self.output.getvalue().splitlines()[-1])
                self.assertNotIn(value, self.output.getvalue())
        connection.assert_not_called()
        connection.return_value.getresponse.return_value.status = 307
        self.assertEqual(launcher.run(), 1)
        connection.assert_called_once_with("127.0.0.1", 8180, timeout=10)
        connection.return_value.request.assert_called_once()
        self.assertIn("redirect refused", self.output.getvalue())
        run.assert_not_called()
