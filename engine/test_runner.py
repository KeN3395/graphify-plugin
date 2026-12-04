import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import runner


class RunnerTest(unittest.TestCase):
    def test_label_progress_keeps_successful_batch_when_another_batch_fails(self):
        try:
            import graphify.llm
        except ImportError:
            self.skipTest("Graphify runtime is not installed")
        communities = {i: [str(i)] for i in range(41)}
        stages = []

        def labels(graph, batch, **_):
            if 40 in batch:
                raise TimeoutError("private upstream details")
            return {0: "Входящие обращения", 1: "Community 1"}

        with patch.dict(runner.os.environ, {"OPENAI_MODEL": "fixture", "GRAPHIFY_CONCURRENCY": "1"}), \
                patch("graphify.llm.label_communities", side_effect=labels):
            names, metrics = runner.label_report_communities(None, communities, [], stages.append)
        self.assertEqual(names, {0: "Входящие обращения"})
        self.assertEqual(metrics, {"groups_named": 1, "groups_total": 41, "label_batches_failed": 1})
        updates = [json.loads(stage.split(":", 1)[1]) for stage in stages]
        self.assertEqual([update["done"] for update in updates], [0, 1, 2])
        self.assertEqual(updates[-1]["examples"], ["Входящие обращения"])
        self.assertNotIn("private upstream details", str(stages))

    def test_validates_edges(self):
        with tempfile.TemporaryDirectory() as directory:
            graph = Path(directory) / "graph.json"
            graph.write_text(json.dumps({"nodes": [{"id": "a"}], "links": [{"source": "a", "target": "b"}]}))
            with self.assertRaises(ValueError):
                runner.validate_graph(graph)

    def test_automatic_index_attempt_is_linkable_in_the_log(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            attempt_id = "a1234567-1234-1234-1234-123456789abc"
            commit = "a" * 40
            runner.log_operation(out, "update-code", {"state": "failed", "error": "ValueError"},
                                 {"automatic_id": attempt_id, "automatic_head": commit, "key": "fixture-secret"})
            log = (out / "ide-update.log").read_text()
            item = json.loads(log)
            self.assertEqual((item["automatic_id"], item["commit"], item["state"]), (attempt_id, commit, "failed"))
            self.assertNotIn("fixture-secret", log)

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
        llm._resolve_api_timeout = lambda: 600.0
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fixture = root / "fixture.md"
            fixture.write_text("# Example")
            env = {"OPENAI_BASE_URL": "https://synthetic.invalid/v1", "OPENAI_API_KEY": "test-key",
                   "OPENAI_MODEL": "example"}
            with patch.dict(os.environ, env), patch.dict(sys.modules, {"graphify": graphify, "graphify.llm": llm}), \
                    patch.object(runner, "openai_available", return_value=True):
                from unittest.mock import Mock
                llm.extract_corpus_parallel = Mock(side_effect=TimeoutError("test-key"))
                details = {}
                self.assertIsNone(runner.extract_documents(root, root, [fixture], details))
                self.assertEqual(details["reason"], "provider-timeout")
                self.assertNotIn("test-key", str(details))
                llm.extract_corpus_parallel = Mock(return_value={"uncovered_files": [str(fixture)]})
                details = {}
                self.assertIsNone(runner.extract_documents(root, root, [fixture], details))
                self.assertEqual(details["reason"], "incomplete")
                self.assertEqual(details["uncovered"], ["fixture.md"])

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

    def test_document_queue_and_attempt_keep_paths_and_safe_diagnostics(self):
        import os

        doc = self.root / "src" / "guide.md"
        doc.write_text("# Guide\n\nExample project instructions.\n")
        self.git("add", "src")
        self.git("commit", "-qm", "add guide")
        self.assertEqual(self.run_operation("initialize")["state"], "partial")
        (self.out / "documents-queue.json").unlink()
        self.assertEqual(self.run_operation("document-queue")["documents"], 1)
        queue = json.loads((self.out / "documents-queue.json").read_text())
        self.assertEqual(queue["files"], [{"path": "src/guide.md", "size_bytes": doc.stat().st_size, "changed": False}])

        with patch.dict(os.environ, {"OPENAI_BASE_URL": "", "OPENAI_MODEL": "", "OPENAI_API_KEY": ""}):
            result = self.run_operation("update-docs")
            self.assertEqual(result["reason"], "provider-not-configured")
            self.assertEqual(result["missing_provider_fields"], ["url", "model", "key"])
        attempt = json.loads((self.out / "documents-attempt.json").read_text())
        self.assertEqual(attempt["files"], ["src/guide.md"])
        self.assertNotIn("destination", attempt)

        def incomplete(_documents, **kwargs):
            import sys
            print("[graphify] chunk 1/1 failed: Error code: 401 - ignored-key", file=sys.stderr)
            return {"uncovered_files": [str(doc)], "failed_chunks": 1}

        before = (self.out / "graph.json").read_bytes()
        stages = []
        provider = {"OPENAI_BASE_URL": "https://example.invalid/private?token=ignored-key",
                    "OPENAI_MODEL": "example", "OPENAI_API_KEY": "ignored-key"}
        with patch.dict(os.environ, provider), patch.object(runner, "openai_available", return_value=False):
            self.assertEqual(self.run_operation("update-docs")["reason"], "openai-sdk-missing")
        attempt = json.loads((self.out / "documents-attempt.json").read_text())
        self.assertNotIn("destination", attempt)
        with patch.dict(os.environ, provider), patch.object(runner, "openai_available", return_value=True), \
                patch("graphify.llm.extract_corpus_parallel", side_effect=incomplete):
            result = self.run_operation("update-docs", progress=stages.append)
        self.assertEqual(result["state"], "partial")
        self.assertEqual(stages, ["documents-provider", "documents-progress:0:1:1"])
        attempt_text = (self.out / "documents-attempt.json").read_text()
        self.assertNotIn("ignored-key", attempt_text)
        self.assertNotIn("/private", attempt_text)
        attempt = json.loads(attempt_text)
        self.assertEqual(attempt["destination"], "https://example.invalid")
        self.assertEqual(attempt["uncovered"], ["src/guide.md"])
        self.assertEqual(attempt["failures"], {"HTTP 401": 1})
        self.assertEqual(attempt["failed_files"], [{"path": "src/guide.md", "reasons": ["HTTP 401"]}])
        self.assertEqual((self.out / "graph.json").read_bytes(), before)

        complete = {"nodes": [{"id": "guide_concept", "label": "Guide concept",
                               "source_file": "src/guide.md", "_origin": "semantic"}], "edges": []}
        with patch.dict(os.environ, provider), patch.object(runner, "openai_available", return_value=True), \
                patch("graphify.llm.extract_corpus_parallel", return_value=complete):
            result = self.run_operation("update-docs")
        self.assertEqual((result["state"], result["indexed"]), ("updated", 1))
        self.assertEqual(json.loads((self.out / "documents-queue.json").read_text())["count"], 0)
        self.assertIn("Guide concept", {node["label"] for node in runner.validate_graph(self.out / "graph.json")["nodes"]})
        doc.write_text("")
        self.git("commit", "-qam", "empty the document")
        self.run_operation("update-code")
        with patch.dict(os.environ, provider), patch("graphify.llm.extract_corpus_parallel") as call:
            result = self.run_operation("update-docs")
            call.assert_not_called()
        self.assertEqual((result["state"], result["removed"], result["documents"]), ("updated", 1, 0))
        self.assertNotIn("Guide concept", {node["label"] for node in runner.validate_graph(self.out / "graph.json")["nodes"]})


    def test_documents_resume_from_complete_file_checkpoints(self):
        import os

        files = [self.root / "src" / f"{name}.md" for name in ("alpha", "beta", "gamma")]
        for file in files:
            file.write_text(f"# {file.stem}\n\nSample documentation.\n")
        files[1].write_text("# Beta\n" + "Large fixture.\n" * 6)
        files[2].write_text("# Gamma\n" + "Medium fixture.\n" * 3)
        self.git("add", "src")
        self.git("commit", "-qm", "add docs")
        self.assertEqual(self.run_operation("initialize")["state"], "partial")

        initial_queue = json.loads((self.out / "documents-queue.json").read_text())
        self.assertEqual([row["path"] for row in initial_queue["files"]],
                         ["src/alpha.md", "src/gamma.md", "src/beta.md"])

        def complete(file):
            return {"nodes": [{"id": file.stem, "label": file.stem, "source_file": str(file),
                               "_origin": "semantic"}], "edges": []}

        provider = {"OPENAI_BASE_URL": "https://example.invalid/v1", "OPENAI_MODEL": "fixture",
                    "OPENAI_API_KEY": "fixture", "GRAPHIFY_CONCURRENCY": "1"}
        with patch.dict(os.environ, provider), patch.object(runner, "openai_available", return_value=True):
            def cancel_after_first(stage):
                if stage == "documents-progress:1:3":
                    raise runner.Cancelled()

            with patch("graphify.llm.extract_corpus_parallel", side_effect=lambda docs, **_: complete(docs[0])):
                with self.assertRaises(runner.Cancelled):
                    self.run_operation("update-docs", progress=cancel_after_first)
            self.assertEqual(json.loads((self.out / "documents-queue.json").read_text())["count"], 2)
            self.assertEqual(self.run_operation("update-code")["documents"], 2)
            self.assertEqual(self.run_operation("document-queue")["documents"], 2)

            calls = []
            def partial(docs, **_):
                calls.extend(docs)
                if docs[0] == files[2]:
                    raise TimeoutError("fixture timeout")
                return complete(docs[0])

            with patch("graphify.llm.extract_corpus_parallel", side_effect=partial):
                result = self.run_operation("update-docs")
            self.assertEqual(calls, [files[2], files[1]])
            self.assertEqual((result["state"], result["indexed"], result["documents"]), ("partial", 2, 1))
            attempt = json.loads((self.out / "documents-attempt.json").read_text())
            self.assertEqual(attempt["failed_files"][0]["path"], "src/gamma.md")
            self.assertEqual(attempt["failed_files"][0]["reasons"], ["provider-timeout"])
            with patch("graphify.llm.extract_corpus_parallel", side_effect=lambda docs, **_: complete(docs[0])) as call:
                result = self.run_operation("update-docs")
                self.assertEqual(call.call_args.args[0], files[2:])
            self.assertEqual((result["state"], result["indexed"], result["documents"]), ("updated", 1, 0))

    def test_swallowed_provider_timeout_reports_reason_and_document_timings(self):
        from subprocess import TimeoutExpired

        timed_out = self.root / "src" / "timed-out.md"
        complete = self.root / "src" / "complete.md"
        for file in (timed_out, complete):
            file.write_text("# Graphify fixture\n\nDocument body.\n")
        self.git("add", "src")
        self.git("commit", "-qm", "add timings fixtures")
        self.run_operation("initialize")
        provider = {"OPENAI_BASE_URL": "https://example.invalid/v1", "OPENAI_MODEL": "fixture",
                    "OPENAI_API_KEY": "fixture", "GRAPHIFY_API_TIMEOUT": "350"}

        def answer(units, **_):
            if units[0] == timed_out:
                raise TimeoutExpired("sensitive-request-details", 350)
            return {"nodes": [{"id": "complete_fixture", "label": "Graphify fixture",
                               "source_file": "src/complete.md"}], "edges": []}

        with patch.dict(runner.os.environ, provider), patch.object(runner, "openai_available", return_value=True), \
                patch("graphify.llm.extract_files_direct", side_effect=answer) as extract:
            result = self.run_operation("update-docs")
        self.assertEqual((result["indexed"], result["documents"], extract.call_count), (1, 1, 2))
        text = (self.out / "documents-attempt.json").read_text()
        attempt = json.loads(text)
        self.assertNotIn("sensitive-request-details", text)
        self.assertEqual(attempt["failed_files"], [{"path": "src/timed-out.md", "reasons": ["provider-timeout"],
                                                    "request_timeout_seconds": 350}])
        self.assertEqual(attempt["request_timeout_seconds"], 350)
        timings = attempt["file_timings"]
        self.assertEqual({path: data["state"] for path, data in timings.items()},
                         {"src/timed-out.md": "failed", "src/complete.md": "completed"})
        self.assertTrue(all(data["elapsed_ms"] >= 0 for data in timings.values()))

    def test_edge_only_slice_does_not_mark_long_document_as_complete(self):
        doc = self.root / "src" / "large.md"
        doc.write_text("# Introduction\n\n" + ("Substantive explanation of the constraints.\n" * 1200))
        self.git("add", "src")
        self.git("commit", "-qm", "add sliced document")
        self.run_operation("initialize")
        provider = {"OPENAI_BASE_URL": "https://example.invalid/v1", "OPENAI_MODEL": "fixture",
                    "OPENAI_API_KEY": "fixture"}
        calls = []

        def answer(units, **_):
            unit = units[0]
            calls.append(unit.index)
            if unit.index == 0:
                return {"nodes": [{"id": "introduction", "label": "Introduction", "source_file": "src/large.md"}],
                        "edges": []}
            return {"nodes": [], "edges": [{"source": "x", "target": "y", "relation": "references"}]}

        with patch.dict(runner.os.environ, provider), patch.object(runner, "openai_available", return_value=True), \
                patch("graphify.llm.extract_files_direct", side_effect=answer):
            result = self.run_operation("update-docs")
        self.assertEqual(result["documents"], 1)
        self.assertNotIn("indexed", result)
        self.assertEqual(calls.count(0), 2)
        attempt = json.loads((self.out / "documents-attempt.json").read_text())
        failure = attempt["failed_files"][0]
        self.assertIn("edges-without-nodes", failure["reasons"])
        self.assertGreater(failure["response"]["incomplete_chunks"], 0)

    def test_missing_source_requires_text_evidence_and_edges_only_retries(self):
        guide = self.root / "src" / "guide.md"
        empty = self.root / "src" / "only-edges.md"
        for doc in (guide, empty):
            doc.write_text("# Guide\n\nUse incomplete_message for errors.\n")
        self.git("add", "src")
        self.git("commit", "-qm", "add evidence fixtures")
        self.run_operation("initialize")
        provider = {"OPENAI_BASE_URL": "https://example.invalid/v1", "OPENAI_MODEL": "fixture",
                    "OPENAI_API_KEY": "fixture"}
        calls = []

        def answer(units, **_):
            from graphify.llm import unit_path

            doc = unit_path(units[0])
            calls.append(doc)
            if doc == empty:
                return {"nodes": [], "edges": [{"source": "x", "target": "y", "relation": "references"}]}
            return {"nodes": [
                {"id": "supported", "label": "incomplete_message"},
                {"id": "unsupported", "label": "incomplete"},
            ], "edges": []}

        with patch.dict(runner.os.environ, provider), patch.object(runner, "openai_available", return_value=True), \
                patch("graphify.llm.extract_files_direct", side_effect=answer):
            result = self.run_operation("update-docs")
        self.assertEqual((calls.count(guide), calls.count(empty)), (1, 2))
        self.assertEqual((result["indexed"], result["documents"]), (1, 1))
        nodes = {n["id"]: n for n in runner.validate_graph(self.out / "graph.json")["nodes"]}
        self.assertEqual(nodes["supported"]["source_file"], "src/guide.md")
        self.assertNotIn("unsupported", nodes)
        attempt = json.loads((self.out / "documents-attempt.json").read_text())
        self.assertEqual(attempt["failed_files"], [{"path": "src/only-edges.md", "reasons": ["edges-without-nodes"],
                                                    "response": {"nodes": 0, "edges": 1, "without_source": 0}}])
        self.assertEqual(attempt["failed_file_count"], 1)

    def test_single_document_recovers_basename_without_rebinding_other_sources(self):
        guide = self.root / "src" / "guide"
        guide.mkdir()
        file = guide / "index.md"
        file.write_text("# Dashboard\n\nWidgets and filters.\n")
        other = self.root / "outside.md"
        other.write_text("# Unrelated\n")
        self.git("add", "src", "outside.md")
        self.git("commit", "-qm", "add attribution fixtures")
        self.run_operation("initialize")
        provider = {"OPENAI_BASE_URL": "https://example.invalid/v1", "OPENAI_MODEL": "fixture",
                    "OPENAI_API_KEY": "fixture"}
        response = {"nodes": [
            {"id": "dashboard", "label": "Dashboard", "source_file": "index.md"},
            {"id": "foreign", "label": "Foreign", "source_file": "outside.md"},
        ], "edges": []}
        with patch.dict(runner.os.environ, provider), patch.object(runner, "openai_available", return_value=True), \
                patch("graphify.llm.extract_files_direct", return_value=response):
            result = self.run_operation("update-docs", {"selected_documents": ["src/guide/index.md"]})
        self.assertEqual(result["indexed"], 1)
        graph = runner.validate_graph(self.out / "graph.json")
        sources = {node["id"]: node.get("source_file") for node in graph["nodes"]}
        self.assertEqual(sources["dashboard"], "src/guide/index.md")
        self.assertNotIn("foreign", sources)

    def test_document_hollow_response_is_retried_and_wrong_source_is_reported(self):
        first = self.root / "src" / "first.md"
        omitted = self.root / "src" / "omitted.md"
        for file in (first, omitted):
            file.write_text("# Guide\n\nSample documentation.\n")
        self.git("add", "src")
        self.git("commit", "-qm", "add diagnostics fixtures")
        self.run_operation("initialize")
        provider = {"OPENAI_BASE_URL": "https://example.invalid/v1", "OPENAI_MODEL": "fixture",
                    "OPENAI_API_KEY": "fixture", "GRAPHIFY_CONCURRENCY": "1"}
        calls = []

        def direct(chunks, **_):
            from graphify.llm import _mark_hollow, unit_path

            file = unit_path(chunks[0])
            calls.append(file)
            if file == first and calls.count(first) == 1:
                return _mark_hollow({"nodes": [], "edges": []}, "", "openai")
            path = str(file) if file == first else "invented.md"
            return {"nodes": [{"id": file.stem, "label": file.stem, "source_file": path}], "edges": []}

        with patch.dict(runner.os.environ, provider), patch.object(runner, "openai_available", return_value=True), \
                patch("graphify.llm.extract_files_direct", side_effect=direct):
            result = self.run_operation("update-docs")
        self.assertEqual((calls.count(first), calls.count(omitted)), (2, 1))
        self.assertEqual((result["indexed"], result["documents"]), (1, 1))
        attempt = json.loads((self.out / "documents-attempt.json").read_text())
        self.assertEqual(attempt["failed_files"], [{"path": "src/omitted.md", "reasons": ["source-mismatch"]}])

    def test_selected_document_retry_keeps_other_files_pending(self):
        files = [self.root / "src" / f"retry_{name}.md" for name in ("alpha", "beta", "gamma")]
        for file in files:
            file.write_text(f"# {file.stem}\n\nSample documentation.\n")
        self.git("add", "src")
        self.git("commit", "-qm", "add retry fixtures")
        self.run_operation("initialize")
        provider = {"OPENAI_BASE_URL": "https://example.invalid/v1", "OPENAI_MODEL": "fixture",
                    "OPENAI_API_KEY": "fixture", "GRAPHIFY_CONCURRENCY": "1"}

        def complete(docs, **_):
            file = docs[0]
            return {"nodes": [{"id": file.stem, "label": file.stem, "source_file": str(file),
                               "_origin": "semantic"}], "edges": []}

        with patch.dict(runner.os.environ, provider), patch.object(runner, "openai_available", return_value=True):
            with patch("graphify.llm.extract_corpus_parallel", side_effect=TimeoutError):
                self.run_operation("update-docs")
            with patch("graphify.llm.extract_corpus_parallel", side_effect=complete) as extract:
                result = self.run_operation("update-docs", {"selected_documents": ["src/retry_gamma.md"]})
                self.assertEqual([call.args[0][0] for call in extract.call_args_list], files[2:])
                self.assertEqual((result["indexed"], result["documents"]), (1, 2))
                attempt = json.loads((self.out / "documents-attempt.json").read_text())
                self.assertEqual({item["path"] for item in attempt["failed_files"]},
                                 {"src/retry_alpha.md", "src/retry_beta.md"})
                result = self.run_operation("update-docs", {"selected_documents": ["src/retry_gamma.md", "../outside.md"]})
                self.assertEqual(result["state"], "selection-empty")
                self.assertEqual(extract.call_count, 1)

    def test_scope_preview_is_read_only_and_uses_draft_paths(self):
        for path, content in {"src/guide.md": "# Main guide\n\nDocumentation for preview.\n",
                              "src/deep/guide.md": "# Deep guide\n\nDocumentation for preview.\n",
                              "src/ignored/main.php": "<?php function excluded() {}\n"}.items():
            file = self.root / path
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(content)
        self.git("add", "src")
        self.git("commit", "-qm", "add preview fixtures")
        (self.root / "src/untracked.php").write_text("<?php function untracked() {}")
        preview_out = self.root / ".agents" / "draft-preview"
        result = runner.execute(self.root, preview_out, "scope-preview", {
            "include_roots": ["src"], "exclude": ["@dir:src/ignored"], "deep_roots": ["src/deep"],
        })
        self.assertEqual(result["state"], "ok")
        groups = result["groups"]
        self.assertEqual(groups["code"]["paths"], ["src/main.php"])
        self.assertEqual(groups["documents"]["paths"], ["src/guide.md"])
        self.assertEqual(groups["deep"]["paths"], ["src/deep/guide.md"])
        self.assertEqual(groups["excluded"]["paths"], ["src/ignored/main.php"])
        self.assertFalse(preview_out.exists())

    def test_scoped_deep_refresh_and_report_preview(self):
        import os

        deep = self.root / "src" / "deep"
        deep.mkdir()
        doc = deep / "guide.md"
        doc.write_text("# Guide\n\nSemantic documentation.\n")
        (self.root / "src/standard.md").write_text("# Standard\n\nOther documentation.\n")
        self.git("add", "src")
        self.git("commit", "-qm", "add documentation")
        self.run_operation("initialize")
        self.assertEqual(self.run_operation("index-settings", {
            "save": True, "include_roots": ["src"], "deep_roots": ["src/deep"],
        })["state"], "ok")
        self.run_operation("rebuild")
        sent = []

        def extract(files, **kwargs):
            sent.append((files[0], kwargs["deep_mode"]))
            return {"nodes": [{"id": "guide", "label": "Guide", "source_file": str(doc),
                               "_origin": "semantic"}], "edges": []}

        provider = {"OPENAI_BASE_URL": "https://example.invalid/v1", "OPENAI_MODEL": "test",
                    "OPENAI_API_KEY": "fixture"}
        with patch.dict(os.environ, provider), patch.object(runner, "openai_available", return_value=True), \
                patch("graphify.llm.extract_corpus_parallel", side_effect=extract):
            result = self.run_operation("update-docs", {"deep_only": True})
        self.assertEqual(sent, [(doc, True)])
        self.assertEqual((result["indexed"], result["documents"]), (1, 1))
        self.assertEqual(self.run_operation("document-queue")["documents"], 1)
        graph = (self.out / "graph.json").read_bytes()
        preview = self.run_operation("report-preview")
        self.assertEqual([(v["resolution"], v["hub_limit"]) for v in preview["variants"]],
                         [(0.7, None), (1.0, None), (1.0, 99)])
        self.assertEqual((self.out / "graph.json").read_bytes(), graph)
        self.assertIn("Покрытие индекса", (self.out / "GRAPH_REPORT.md").read_text())
        self.assertEqual(self.run_operation("report-review")["state"], "ok")
        with patch.dict(os.environ, provider), patch("graphify.llm.label_communities",
                side_effect=lambda graph, communities, **_: {cid: "Named fixture" for cid in communities}):
            self.assertIn(self.run_operation("label-report")["state"], ("updated", "partial"))
        self.assertIn("Named fixture", (self.out / "GRAPH_REPORT.md").read_text())

    def test_index_and_refresh_from_repository_inside_workspace(self):
        nested = self.root
        workspace = nested
        self.root = workspace / "backend"
        self.root.mkdir()
        (workspace / ".git").rename(self.root / ".git")
        (workspace / "src").rename(self.root / "src")
        self.source = self.root / "src/main.php"
        destination = workspace / ".agents/graphify"
        with patch("skill_release.release_operation", return_value={"state": "failed", "error": "github-network"}):
            result = runner.execute(workspace, destination, "setup-project", {
                "include_roots": ["backend/src"], "exclude": [], "write_rules": True,
            })
        self.assertEqual(result["state"], "ok")
        self.assertTrue((workspace / "AGENTS.md").is_file())
        self.assertEqual(runner.check(workspace, destination)["state"], "current")
        self.source.write_text("<?php\nfunction nested_beta() {}\n")
        self.assertEqual(runner.check(workspace, destination)["state"], "dirty")
        self.git("commit", "-qam", "update nested code")
        self.assertEqual(runner.check(workspace, destination)["state"], "stale")
        self.assertEqual(runner.execute(workspace, destination, "update-code", None)["state"], "updated")
        self.assertEqual(runner.execute(workspace, destination, "document-queue", None)["documents"], 0)
        nodes = runner.validate_graph(destination / "graph.json")["nodes"]
        self.assertTrue(any(node.get("source_file") == "backend/src/main.php" for node in nodes))

    def test_setup_reports_unparseable_sources_without_publishing_graph(self):
        with patch("graphify.extract.extract", return_value={"failed_sources": [str(self.source)]}):
            result = self.run_operation("setup-project", {"include_roots": ["src"]})
        self.assertEqual(result["error"], "ast-failed-sources")
        self.assertEqual(result["failed_count"], 1)
        self.assertEqual(result["failed_files"], ["src/main.php"])
        self.assertFalse((self.out / "graph.json").exists())

        other = self.root / "src" / "keep.php"
        other.write_text("<?php function other_fixture() {}\n")
        self.git("add", "src")
        self.git("commit", "-qm", "add another source")
        with patch("skill_release.release_operation", return_value={"state": "failed", "error": "github-network"}):
            retry = self.run_operation("setup-project", {
                "include_roots": ["src"], "exclude_files": result["failed_files"],
            })
        self.assertEqual(retry["state"], "ok")
        self.assertIn("@file:src/main.php", json.loads((self.out / "scope.json").read_text())["exclude"])
        nodes = runner.validate_graph(self.out / "graph.json")["nodes"]
        self.assertTrue(any(node.get("source_file") == "src/keep.php" for node in nodes))
        self.assertFalse(any(node.get("source_file") == "src/main.php" for node in nodes))
        self.assertTrue(all(not node["community_name"].startswith("Community ") for node in nodes))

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

    def test_folder_exclusion_is_project_relative_and_covers_nested_changes(self):
        excluded = self.root / "src" / "generated" / "nested" / "ignored.php"
        included = self.root / "other" / "generated" / "kept.php"
        for file in (excluded, included):
            file.parent.mkdir(parents=True)
            file.write_text(f"<?php\nfunction {file.stem}() {{}}\n")
        self.git("add", "src", "other")
        self.git("commit", "-qm", "add generated folders")
        (self.out / "scope.json").write_text(json.dumps({
            "include_roots": ["src", "other"], "exclude": ["@dir:src/generated"],
        }))
        self.assertEqual(self.run_operation("rebuild")["state"], "updated")
        graph = (self.out / "graph.json").read_text()
        self.assertNotIn("ignored.php", graph)
        self.assertIn("kept.php", graph)
        excluded.write_text("<?php\nfunction ignoredChanged() {}\n")
        self.git("commit", "-qam", "change excluded folder")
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
