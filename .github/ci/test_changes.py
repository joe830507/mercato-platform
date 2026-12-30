import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from changes import needs_backend


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


class ChangesTest(unittest.TestCase):
    def setUp(self):
        repo = tempfile.TemporaryDirectory()
        self.addCleanup(repo.cleanup)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(repo.name)
        git("init", "-q")
        git("config", "user.name", "CI")
        git("config", "user.email", "ci@example.invalid")
        git("config", "commit.gpgsign", "false")
        self.write("docs/api/schema.yaml")
        self.write("mercato-core/file.md")
        self.base = self.commit()

    def write(self, name):
        path = Path(name)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"content")

    def commit(self):
        git("add", "-A")
        git("commit", "-qm", "fixture", "--allow-empty")
        return git("rev-parse", "HEAD")

    def merge(self):
        self.head = self.commit()
        merge = git("commit-tree", "HEAD^{tree}", "-p", self.base, "-p", self.head, "-m", "merge")
        git("update-ref", "HEAD", merge)
        return needs_backend("pull_request", self.base, self.head)

    def test_docs(self):
        self.write("docs/api/規格 [1].yaml")
        self.assertFalse(self.merge())

    def test_web(self):
        self.write("mercato-web/src/app.ts")
        self.assertFalse(self.merge())

    def test_root_markdown_and_main(self):
        self.write("README.md")
        self.assertFalse(self.merge())
        self.assertTrue(needs_backend("push", self.base, self.head))

    def test_docs_and_core(self):
        self.write("docs/update")
        self.write("mercato-core/pom.xml")
        self.assertTrue(self.merge())

    def test_infra(self):
        self.write("mercato-infra/readme.md")
        self.assertTrue(self.merge())

    def test_rename_to_core(self):
        Path("docs/api/schema.yaml").rename("mercato-core/schema.yaml")
        self.assertTrue(self.merge())

    def test_rename_from_core(self):
        Path("mercato-core/file.md").rename("docs/file.md")
        self.assertTrue(self.merge())

    def test_empty(self):
        self.assertTrue(self.merge())

    def test_unconfirmed_parents(self):
        self.write("docs/update")
        self.assertFalse(self.merge())
        self.assertTrue(needs_backend("pull_request", self.head, self.base))
        Path(".git/shallow").write_text(git("rev-parse", "HEAD") + "\n", encoding="ascii")
        self.assertTrue(needs_backend("pull_request", self.base, self.head))

    def test_diff_failure(self):
        with patch("subprocess.check_output", side_effect=[b"a b", subprocess.CalledProcessError(1, "git")]):
            self.assertTrue(needs_backend("pull_request", "a", "b"))

    def test_raw_paths(self):
        for diff, required in [
            (b"docs/a\nb\t\xff\0", False),
            (b"docs/a\0other\nREADME.md/file\0", True),
            (b"docs/truncated", True),
        ]:
            with self.subTest(diff=diff), patch("subprocess.check_output", side_effect=[b"a b", diff]):
                self.assertEqual(needs_backend("pull_request", "a", "b"), required)
