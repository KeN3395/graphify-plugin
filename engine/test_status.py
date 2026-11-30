import json
from pathlib import Path
import subprocess
import tempfile
import unittest

from status import check


class IndexStatusTest(unittest.TestCase):
    def setUp(self):
        sandbox = tempfile.TemporaryDirectory()
        self.addCleanup(sandbox.cleanup)
        self.root = Path(sandbox.name).resolve()
        self.out = self.root / ".agents/graphify"
        self.out.mkdir(parents=True)
        (self.root / "src").mkdir()
        self.code = self.root / "src/main.php"
        self.code.write_text("original")
        self.git("init", "-q")
        self.git("add", "src")
        self.git("commit", "-qm", "initial")
        self.head = self.git("rev-parse", "HEAD").strip()
        (self.out / "scope.json").write_text(json.dumps({"include_roots": ["src"]}))
        (self.out / "graph.json").write_text(json.dumps({
            "built_at_commit": self.head, "nodes": [{}], "links": []
        }))

    def git(self, *args):
        return subprocess.check_output(
            ["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", *args],
            cwd=self.root, text=True,
        )

    def test_missing_index(self):
        (self.out / "graph.json").unlink()
        self.assertEqual(check(self.root, self.out)["state"], "missing")

    def test_pending_documents_even_at_same_commit(self):
        (self.out / "needs_update").touch()
        result = check(self.root, self.out)
        self.assertEqual(result["state"], "stale")
        self.assertTrue(result["documents_pending"])
        self.assertFalse(result["scoped_commit_changes"])

    def test_unrelated_commit_keeps_index_current(self):
        (self.root / "README").touch()
        self.git("add", "README")
        self.git("commit", "-qm", "unrelated")
        self.assertEqual(check(self.root, self.out)["state"], "current")

    def test_working_changes_block_updates(self):
        self.code.write_text("changed")
        self.assertEqual(check(self.root, self.out)["state"], "dirty")

    def test_commit_in_scope_makes_index_stale(self):
        self.code.write_text("changed")
        self.git("commit", "-qam", "changed")
        result = check(self.root, self.out)
        self.assertEqual(result["state"], "stale")
        self.assertTrue(result["scoped_commit_changes"])

    def test_missing_index_commit_requires_reindex(self):
        (self.out / "graph.json").write_text(json.dumps({
            "built_at_commit": "1" * 40, "nodes": [], "links": [],
        }))
        self.assertEqual(check(self.root, self.out)["state"], "reindex")

    def test_symlinked_scope_is_rejected(self):
        scope = self.out / "scope.json"
        scope.rename(self.root / "external-scope")
        scope.symlink_to(self.root / "external-scope")
        with self.assertRaises(ValueError):
            check(self.root, self.out)

    def test_scope_outside_project_is_rejected(self):
        (self.out / "scope.json").write_text(json.dumps({"include_roots": ["../other"]}))
        with self.assertRaises(ValueError):
            check(self.root, self.out)
