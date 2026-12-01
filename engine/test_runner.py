import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import runner


class RunnerTest(unittest.TestCase):
    def test_validates_edges(self):
        with tempfile.TemporaryDirectory() as directory:
            graph = Path(directory) / "graph.json"
            graph.write_text(json.dumps({"nodes": [{"id": "a"}], "links": [{"source": "a", "target": "b"}]}))
            with self.assertRaises(ValueError):
                runner.validate_graph(graph)

    def test_rolls_back_incomplete_publication(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            staged = out / "stage"
            staged.mkdir()
            names = ("manifest.json", "graph.json")
            for name in names:
                (out / name).write_text("old")
                (staged / name).write_text("new")
            replace = runner.os.replace

            def fail_graph(source, target):
                if source == staged / "graph.json":
                    raise OSError("fixture")
                return replace(source, target)

            with patch.object(runner.os, "replace", side_effect=fail_graph), self.assertRaises(OSError):
                runner.publish(staged, out, names)
            self.assertEqual([(out / name).read_text() for name in names], ["old", "old"])

    def test_remove_and_restore_keep_scope(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            (out / "scope.json").write_text("settings")
            index = json.dumps({"nodes": [], "links": []})
            (out / "graph.json").write_text(index)
            runner.backup_index(out, remove=True)
            self.assertFalse((out / "graph.json").exists())
            (out / "scope.json").write_text("new settings")
            runner.restore_index(out)
            self.assertTrue((out / ".scope_changed").exists())
            self.assertEqual((out / "graph.json").read_text(), index)
            self.assertEqual((out / "scope.json").read_text(), "new settings")

    def test_provider_timeout_and_incomplete_results_remain_pending(self):
        import os
        import sys
        from types import ModuleType

        graphify = ModuleType("graphify")
        llm = ModuleType("graphify.llm")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fixture = root / "fixture.md"
            fixture.write_text("# Example")
            env = {"OPENAI_BASE_URL": "https://synthetic.invalid/v1", "OPENAI_API_KEY": "test-key",
                   "OPENAI_MODEL": "example"}
            with patch.dict(os.environ, env), patch.dict(sys.modules, {"graphify": graphify, "graphify.llm": llm}):
                from unittest.mock import Mock
                llm.extract_corpus_parallel = Mock(side_effect=TimeoutError("test-key"))
                self.assertIsNone(runner.extract_documents(root, root, [fixture]))
                llm.extract_corpus_parallel = Mock(return_value={"uncovered_files": [str(fixture)]})
                self.assertIsNone(runner.extract_documents(root, root, [fixture]))

    def test_enrichment_manifest_mismatch_is_detected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            out = root / "graphify-out"
            out.mkdir()
            file = root / "fixture.php"
            file.write_text("<?php\n")
            manifest = out / "manifest.json"
            manifest.write_text(json.dumps({"fixture.php": 2}))
            scope = {"knowledge_layers": {"soo-deep": {"source_manifests": ["graphify-out/manifest.json"]}}}
            self.assertEqual(runner.check_knowledge_sources(root, out, scope), 1)


@unittest.skipUnless(__import__("importlib").util.find_spec("graphify"), "requires graphifyy")
class GraphifyLifecycleTest(unittest.TestCase):
    def setUp(self):
        import subprocess
        self.subprocess = subprocess
        sandbox = tempfile.TemporaryDirectory()
        self.addCleanup(sandbox.cleanup)
        self.root = Path(sandbox.name).resolve()
        self.out = self.root / ".agents/graphify"
        self.source = self.root / "src" / "main.php"
        self.source.parent.mkdir()
        self.out.mkdir(parents=True)
        self.source.write_text("<?php\nfunction alpha() {}\n")
        self.git("init", "-q")
        self.git("add", "src")
        self.git("commit", "-qm", "initial")

    def git(self, *args):
        return self.subprocess.check_output(
            ["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", *args],
            cwd=self.root,
        ).decode().strip()

    def run_operation(self, operation, data=None, **kwargs):
        return runner.execute(self.root, self.out, operation, data, **kwargs)

    def test_initialize_only_on_request_and_ignore_the_index(self):
        destination = self.root / ".agents" / "custom-index"
        self.assertEqual(runner.execute(self.root, destination, "check", None)["state"], "missing")
        self.assertEqual(runner.execute(self.root, destination, "backups", None)["backups"], [])
        self.assertFalse(destination.exists())
        self.assertEqual(runner.execute(self.root, destination, "initialize", None)["state"], "updated")
        self.assertEqual((destination / ".gitignore").read_text(), "/*\n")
        self.assertEqual(self.git("status", "--porcelain", "--untracked-files=all"), "")
        self.assertEqual(runner.execute(self.root, destination, "initialize", None)["state"], "current")

    def test_initialize_without_git_returns_actionable_state_and_creates_no_files(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            dest = root / ".agents" / "graphify"
            self.assertEqual(runner.execute(root, dest, "initialize", None)["state"], "git-required")
            self.assertFalse(dest.exists())

    def test_git_update_rebuild_and_recovery(self):
        self.assertEqual(self.run_operation("rebuild")["state"], "updated")
        self.assertEqual(self.run_operation("check")["state"], "current")
        self.source.write_text("<?php\nfunction beta() {}\n")
        self.assertEqual(self.run_operation("update-code")["state"], "dirty")
        self.git("commit", "-qam", "rename symbol")
        self.assertEqual(self.run_operation("check")["state"], "stale")
        self.assertEqual(self.run_operation("update-code")["state"], "updated")
        self.assertEqual(self.run_operation("nodes", {"query": "beta"})["nodes"][0]["label"], "beta()")
        self.assertEqual(self.run_operation("remove")["state"], "removed")
        self.assertEqual(self.run_operation("check")["state"], "missing")
        self.assertEqual(self.run_operation("restore")["state"], "restored")
        self.assertEqual(self.run_operation("check")["state"], "current")

    def test_unchanged_scope_does_not_force_reindex(self):
        (self.out / "scope.json").write_text(json.dumps({"include_roots": ["src", "."]}))
        result = self.run_operation("save-scope", {"include_roots": [".", "src"], "exclude": []})
        self.assertEqual(result["state"], "ok")
        self.assertFalse((self.out / ".scope_changed").exists())

    def test_wizard_creates_graph_pointer_and_latest_project_skill(self):
        import skill_release
        agents = self.root / "AGENTS.md"
        agents.write_text("# Project rules\n")

        def upstream(url):
            if url == skill_release.RELEASES:
                return json.dumps({"tag_name": "v0.9.124"}).encode()
            if url.endswith("skill-agents.md"):
                return b"---\nname: graphify\n---\n# Latest Graphify\nSee references/query.md.\n"
            return b"# Reference\n"

        stages = []
        with patch.object(skill_release, "fetch", side_effect=upstream):
            result = self.run_operation("setup-project", {
                "include_roots": ["src"], "exclude": ["*.png"], "write_rules": True,
            }, progress=stages.append)
            self.assertEqual(stages, ["scope", "index", "skill-check", "skill-download", "rules"])
            self.assertEqual(result["state"], "ok")
            self.assertEqual(result["skill_release"], "v0.9.124")
            self.assertTrue((self.out / "graph.json").is_file())
            self.assertEqual(json.loads((self.out / "scope.json").read_text())["include_roots"], ["src"])
            self.assertIn("# Project rules", agents.read_text())
            self.assertEqual(agents.read_text().count("graphify:managed:start"), 1)
            skill = self.root / ".agents/skills/graphify"
            entry = (skill / "SKILL.md").read_text()
            self.assertIn("# Latest Graphify", entry)
            self.assertIn("../../graphify/AGENT_RULES.md", entry)
            self.assertIn("upstream-v0.9.124/references/query.md", entry)
            self.assertTrue((skill / "upstream-v0.9.124/references/query.md").is_file())
            final = self.run_operation("setup-project", {"write_rules": True})
            self.assertEqual(final["skill"], "current")
            self.assertEqual(agents.read_text().count("graphify:managed:start"), 1)

    def test_applying_index_settings_updates_scope_and_rule_files(self):
        self.run_operation("rebuild")
        agents = self.root / "AGENTS.md"
        agents.write_text("# Existing project rules\n")
        self.git("add", "AGENTS.md")
        self.git("commit", "-qm", "add project rules")
        preview = self.run_operation("index-settings", {"prepare_rules": True})
        self.assertIn("AGENT_RULES.md", preview["rules"])
        self.assertEqual(agents.read_text(), "# Existing project rules\n")
        result = self.run_operation("index-settings", {
            "save": True, "write_rules": True, "include_roots": ["src"], "exclude": ["*.png"],
        })
        self.assertEqual(result["state"], "ok")
        self.assertEqual(self.run_operation("check")["state"], "reindex")
        self.assertIn("*.png", (self.out / "AGENT_RULES.md").read_text())
        self.assertIn("# Existing project rules", agents.read_text())
        self.assertNotIn("*.png", agents.read_text())
        self.assertEqual(agents.read_text().count("graphify:managed:start"), 1)

    def test_scope_editor_can_repair_missing_previous_directory(self):
        (self.out / "scope.json").write_text(json.dumps({"include_roots": ["missing"]}))
        self.assertEqual(self.run_operation("scope")["count"], 0)
        result = self.run_operation("save-scope", {"include_roots": ["src"], "exclude": ["*.php"]})
        self.assertEqual(result["count"], 0)
        self.assertEqual(result["include_roots"], ["src"])
        self.assertTrue((self.out / ".scope_changed").is_file())

    def test_excluded_changes_do_not_make_index_stale(self):
        (self.out / "scope.json").write_text(json.dumps({"include_roots": ["src"], "exclude": ["ignored.php"]}))
        ignored = self.source.with_name("ignored.php")
        ignored.write_text("<?php\nfunction ignored() {}\n")
        self.git("add", "src")
        self.git("commit", "-qm", "add excluded source")
        self.assertEqual(self.run_operation("rebuild")["state"], "updated")
        ignored.write_text("<?php\nfunction changed() {}\n")
        self.assertEqual(self.run_operation("check")["state"], "current")
        self.git("commit", "-qam", "change excluded source")
        self.assertEqual(self.run_operation("check")["state"], "current")

    def test_export_is_isolated_from_active_index(self):
        self.run_operation("rebuild")
        html = self.out / "graph.html"
        html.write_text("active graph")
        result = self.run_operation("export", {"kind": "html"})
        self.assertEqual(result["state"], "ok")
        self.assertTrue((Path(result["path"]) / "graph.html").is_file())
        self.assertEqual(html.read_text(), "active graph")

    def test_runner_reports_busy_while_hook_has_shared_lock(self):
        from graphify.watch import _rebuild_lock
        with _rebuild_lock(self.out) as acquired:
            self.assertTrue(acquired)
            self.assertEqual(self.run_operation("rebuild")["state"], "busy")

    def test_head_change_during_extraction_preserves_index(self):
        self.run_operation("rebuild")
        old_graph = (self.out / "graph.json").read_bytes()
        from graphify.extract import extract

        def change_head(*args, **kwargs):
            result = extract(*args, **kwargs)
            self.git("commit", "--allow-empty", "-qm", "concurrent commit")
            return result

        with patch("graphify.extract.extract", side_effect=change_head):
            self.assertEqual(self.run_operation("rebuild")["state"], "dirty")
        self.assertEqual((self.out / "graph.json").read_bytes(), old_graph)


class BackupHistoryTest(unittest.TestCase):
    def test_retention_and_restore_by_id(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            unrelated = out / ".graphify-backup-user-files"
            unrelated.mkdir()
            for commit in ("one", "two", "three"):
                (out / "graph.json").write_text(json.dumps({
                    "built_at_commit": commit, "nodes": [], "links": [],
                }))
                runner.backup_index(out)
            runner.prune_backups(out, 2)
            backups = runner.backup_history(out)
            self.assertEqual([entry["commit"] for entry in backups], ["three", "two"])
            runner.restore_index(out, backups[1]["id"])
            self.assertEqual(json.loads((out / "graph.json").read_text())["built_at_commit"], "two")
            self.assertTrue(unrelated.is_dir())

    def test_restore_rejects_unknown_id(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(ValueError):
                runner.restore_index(Path(directory), "../graph.json")


class IndexIgnoreTest(unittest.TestCase):
    def test_ignore_covers_the_whole_index_without_touching_root_gitignore(self):
        import subprocess

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            out = root / ".agents/graphify"
            out.mkdir(parents=True)
            (out / ".gitignore").write_text("# existing rule\n!graph.json\n")
            runner.ensure_index_ignored(out)
            runner.ensure_index_ignored(out)
            self.assertEqual((out / ".gitignore").read_text().count("/*"), 1)
            self.assertFalse((root / ".gitignore").exists())
            for artifact in ("graph.json", ".gitignore", "nested/graph.json"):
                self.assertEqual(subprocess.run(
                    ["git", "check-ignore", "-q", "--", f".agents/graphify/{artifact}"],
                    cwd=root,
                ).returncode, 0)

    def test_ignore_rejects_symlink(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            target = out / "unrelated"
            target.write_text("keep")
            (out / ".gitignore").symlink_to(target)
            with self.assertRaises(ValueError):
                runner.ensure_index_ignored(out)
            self.assertEqual(target.read_text(), "keep")
