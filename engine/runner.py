"""Structured Graphify operations for the PhpStorm plugin."""
import argparse
from contextlib import redirect_stdout, redirect_stderr
from concurrent.futures import ThreadPoolExecutor, as_completed
from threading import local
from time import monotonic
from collections import Counter
from importlib.metadata import version
import hashlib
from datetime import datetime, timezone
import uuid
from unicodedata import normalize
import json
import os
import re
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit

from status import check, explicitly_excluded, git, repository_for_scope, scoped_diff, scope_exclusions, visible_changes, working_changes

ARTIFACTS = ("manifest.json", "graph.html", "GRAPH_REPORT.md", ".graphify_labels.json",
             "needs_update", "documents-queue.json", "graph.json")
OPERATIONS = ("check", "scope", "scope-preview", "save-scope", "index-settings", "setup-project", "skill-release", "skill-update", "document-queue", "update-code", "update-docs",
              "test-provider", "provider-models", "backups", "prune-backups", "initialize", "rebuild", "remove", "restore", "nodes", "navigate", "export", "mcp", "recluster", "report-preview", "report-review", "label-report")


class Cancelled(BaseException):
    pass


def validate_graph(file):
    graph = json.loads(file.read_text(encoding="utf-8"))
    ids = {node["id"] for node in graph["nodes"]}
    if len(ids) != len(graph["nodes"]) or any(
        edge["source"] not in ids or edge["target"] not in ids for edge in graph["links"]
    ):
        raise ValueError("invalid graph links")
    return graph


def publish(staged, out, names=ARTIFACTS):
    """Publish known files, restoring the previous versions upon failure."""
    with tempfile.TemporaryDirectory(prefix=".rollback-", dir=out) as temp:
        rollback = Path(temp)
        for name in names:
            if (out / name).is_file():
                shutil.copy2(out / name, rollback / name)
        changed = []
        try:
            for name in names:
                changed.append(name)
                if (staged / name).is_file():
                    os.replace(staged / name, out / name)
                else:
                    (out / name).unlink(missing_ok=True)
        except BaseException:
            for name in reversed(changed):
                if (rollback / name).is_file():
                    os.replace(rollback / name, out / name)
                else:
                    (out / name).unlink(missing_ok=True)
            raise


def scope_fingerprint(out):
    scope = out / "scope.json"
    return hashlib.sha256(scope.read_bytes()).hexdigest() if scope.is_file() else ""


def backup_index(out, remove=False):
    graph = validate_graph(out / "graph.json")
    scope_file = out / "scope.json"
    try:
        scope = json.loads(scope_file.read_text(encoding="utf-8")) if scope_file.is_file() else {}
    except (OSError, ValueError):
        scope = {}
    if not isinstance(scope, dict):
        scope = {}
    metadata = {
        "commit": graph.get("built_at_commit"), "nodes": len(graph["nodes"]),
        "soo_deep_nodes": sum(node.get("enrichment") == "soo-deep" for node in graph["nodes"]),
        "include_roots": scope.get("include_roots", ["."]),
        "exclude": scope.get("exclude", []),
    }
    name = datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S%f") + "-" + uuid.uuid4().hex[:8]
    backup = out / (".graphify-backup-" + name)
    with tempfile.TemporaryDirectory(prefix=".backup-stage-", dir=out) as directory:
        staged = Path(directory)
        for artifact in ARTIFACTS:
            if (out / artifact).is_file():
                shutil.copy2(out / artifact, staged / artifact)
        (staged / "scope.hash").write_text(scope_fingerprint(out))
        (staged / "snapshot.json").write_text(json.dumps(metadata), encoding="utf-8")
        if (out / ".scope_changed").is_file():
            (staged / ".scope_changed").touch()
        os.replace(staged, backup)
    if remove:
        with tempfile.TemporaryDirectory(dir=out) as empty:
            publish(Path(empty), out)
    return backup


def backup_paths(out):
    pattern = re.compile(r"\.graphify-backup-(?:[0-9]{20}-[0-9a-f]{8}|[a-z0-9_]{8})")
    return sorted((p for p in out.glob(".graphify-backup-*")
                   if pattern.fullmatch(p.name) and p.is_dir() and not p.is_symlink()
                   and (p / "scope.hash").is_file() and not (p / "scope.hash").is_symlink()
                   and (p / "graph.json").is_file() and not (p / "graph.json").is_symlink()),
                  key=lambda p: (p.stat().st_mtime_ns, p.name), reverse=True)


def backup_history(out):
    result = []
    for path in backup_paths(out):
        try:
            metadata_file = path / "snapshot.json"
            if metadata_file.is_file() and not metadata_file.is_symlink():
                metadata = json.loads(metadata_file.read_text(encoding="utf-8"))
            else:
                graph = validate_graph(path / "graph.json")
                metadata = {
                    "commit": graph.get("built_at_commit"), "nodes": len(graph["nodes"]),
                    "soo_deep_nodes": sum(node.get("enrichment") == "soo-deep" for node in graph["nodes"]),
                }
        except (OSError, KeyError, TypeError, ValueError):
            continue
        result.append({
            **metadata,
            "id": path.name,
            "created": datetime.fromtimestamp(path.stat().st_mtime, timezone.utc).isoformat(),
            "scope_matches": (path / "scope.hash").read_text() == scope_fingerprint(out)
                             and not (path / ".scope_changed").exists(),
        })
    return result


def prune_backups(out, keep):
    if type(keep) is not int or not 1 <= keep <= 100:
        raise ValueError("invalid backup retention")
    for path in backup_paths(out)[keep:]:
        # Only remove directories made of known snapshot files.
        allowed = {*ARTIFACTS, "scope.hash", ".scope_changed", "snapshot.json"}
        if all(file.name in allowed and not file.is_symlink() and file.is_file() for file in path.iterdir()):
            shutil.rmtree(path)


def restore_index(out, snapshot_id=None, *, root=None, keep=5):
    paths = backup_paths(out)
    source = next((path for path in paths if snapshot_id is None or path.name == snapshot_id), None)
    if source is None:
        raise ValueError("backup unavailable")
    with tempfile.TemporaryDirectory(dir=out) as staging:
        staged = Path(staging)
        for name in ARTIFACTS:
            if (source / name).is_file() and not (source / name).is_symlink():
                shutil.copy2(source / name, staged / name)
        validate_graph(staged / "graph.json")
        recorded = source / "scope.hash"
        if (source / ".scope_changed").is_file() or not recorded.is_file() or (
            recorded.read_text() != scope_fingerprint(out)
        ):
            (staged / ".scope_changed").touch()
        if root is not None and (out / "graph.json").exists():
            backup_index(out)
        publish(staged, out, ARTIFACTS + (".scope_changed",))
        prune_backups(out, keep)


def scope_paths(root, entries, *, require_existing=True):
    if not isinstance(entries, list) or not entries:
        raise ValueError("empty scope")
    directories = [(root / entry).resolve(strict=require_existing) for entry in entries]
    if require_existing and not all(directory.is_dir() for directory in directories):
        raise ValueError("scan roots must be directories")
    return sorted({str(directory.relative_to(root)) for directory in directories})


def read_scope(root, out, *, require_existing=True):
    file = out / "scope.json"
    scope = json.loads(file.read_text(encoding="utf-8")) if file.is_file() else {"include_roots": ["."]}
    paths = scope_paths(root, scope["include_roots"], require_existing=require_existing)
    return scope, paths


def tracked_files(repo, head):
    return {repo / os.fsdecode(file) for file in git(repo, "ls-tree", "-rz", "--name-only", head).split(b"\0") if file}


def code_candidates(scans, tracked):
    return {Path(file) for item in scans for file in item["files"]["code"]} & tracked


def scan(root, out, paths, scope):
    from graphify.detect import detect
    patterns, exact, directories = scope_exclusions(scope)
    scans = [detect(root / path, cache_root=out, extra_excludes=patterns)
             for path in paths if (root / path).is_dir()
             and not explicitly_excluded(Path(path), exact, directories)]
    if exact or directories:
        for result in scans:
            for category, files in result["files"].items():
                result["files"][category] = [
                    file for file in files if not explicitly_excluded(Path(file).relative_to(root), exact, directories)
                ]
    return scans


def write_document_state(out, name, state):
    with tempfile.TemporaryDirectory(dir=out) as directory:
        staged = Path(directory) / name
        staged.write_text(json.dumps(state, ensure_ascii=False), encoding="utf-8")
        os.replace(staged, out / name)


def document_paths(root, paths):
    return [str(path.relative_to(root)) for path in paths if path.is_relative_to(root)]


def document_size(path):
    try:
        return path.stat().st_size
    except OSError:
        return None


def document_order(path):
    size = document_size(path)
    return (size is None, size or 0, path.as_posix())


def document_queue(root, documents, manifest):
    return {
        "count": len(documents),
        "files": [{"path": str(path.relative_to(root)), "size_bytes": document_size(path),
                   "changed": bool(manifest.get(str(path), {}).get("semantic_hash"))}
                  for path in documents[:2000]],
    }


def in_deep_scope(root, file, deep_roots):
    return any(file.is_relative_to(root / entry) for entry in deep_roots)


def document_candidates(scans, tracked, root):
    return ({Path(f) for item in scans for f in item["files"]["document"]} & tracked) - {root / "AGENTS.md"}


def pending_documents(scans, tracked, root, out, deep_roots=()):
    from graphify.detect import classify_manifest_files, load_manifest

    docs = document_candidates(scans, tracked, root)
    manifest = load_manifest(str(out / "manifest.json"), root=root)
    dirty, _ = classify_manifest_files({"document": sorted(map(str, docs))}, manifest, kind="semantic")
    pending = set(map(Path, dirty["document"]))
    pending.update(file for file in docs if in_deep_scope(root, file, deep_roots)
                   and manifest.get(str(file), {}).get("semantic_mode") != "deep")
    ordered = sorted(pending, key=document_order)
    return [file for file in ordered if document_size(file) != 0], manifest


class DocumentFailureSummary:
    """Keep only recognized failure categories from the pinned engine's chunk diagnostics."""

    def __init__(self):
        self.worker = local()

    def start_file(self):
        self.worker.counts = Counter()
        return self.worker.counts

    def write(self, text):
        counts = getattr(self.worker, "counts", None)
        if counts is None:
            return len(text)
        match = re.match(r"\[graphify\] chunk \d+/\d+ failed: ([^\n]*)", text)
        diagnostic = None
        if match:
            detail = match[1].lower()
            code = re.search(r"(?:error code:|http) ([45]\d{2})\b", detail)
            if code:
                diagnostic = "HTTP " + code[1]
            elif "timed out" in detail or "timeout" in detail:
                diagnostic = "timeout"
            else:
                diagnostic = "other"
        elif re.match(r"\[graphify\] \S+ returned a hollow response \(content=empty,", text):
            diagnostic = "response-empty"
        elif re.match(r"\[graphify\] \S+ returned a hollow response \(content=no nodes/edges,", text):
            diagnostic = "response-no-graph"
        elif text.startswith("[graphify] single-file chunk "):
            if " timed out and cannot be split further:" in text:
                diagnostic = "provider-timeout"
            elif " truncated at max_completion_tokens" in text:
                diagnostic = "response-truncated"
        if diagnostic is not None:
            counts[diagnostic] += 1
        return len(text)

    def flush(self):
        pass


def openai_available():
    try:
        from openai import OpenAI
    except ImportError:
        return False
    return callable(OpenAI)


SEMANTIC_GROUPS = ("nodes", "edges", "hyperedges")


def document_checkpoint(root, out, document, profile, deep=False):
    relative = str(document.relative_to(root))
    name = hashlib.sha256(os.fsencode(relative)).hexdigest() + ".json"
    with document.open("rb") as contents:
        digest = hashlib.file_digest(contents, "sha256").hexdigest()
    directory = "document-checkpoints-deep" if deep else "document-checkpoints"
    return out / "cache" / directory, name, [1, profile, relative, digest]


def restore_document_basename(root, document, chunk):
    """Restore the abbreviated provenance of a single dispatched document."""
    relative = document.relative_to(root).as_posix()
    basename = document.name
    if relative == basename or os.path.lexists(root / basename):
        return
    items = [item for group in SEMANTIC_GROUPS for item in chunk.get(group, [])]
    aliases = {basename, f"./{basename}"}
    for item in items:
        source = item.get("source_file")
        if isinstance(source, str) and source not in aliases and Path(source).name == basename:
            if root / source != document:
                return
    for item in items:
        if isinstance(item.get("source_file"), str) and item["source_file"] in aliases:
            item["source_file"] = relative
            # Upstream checked code evidence before the shortened path resolved.
            if item.get("file_type") == "code":
                item.setdefault("verification", "unverified")


def restore_grounded_sources(root, document, nodes, text):
    relative = document.relative_to(root).as_posix()
    restored = False
    for node in nodes:
        if node.get("source_file") not in (None, "") or node.get("_partial"):
            continue
        label = node.get("label")
        if not isinstance(label, str):
            continue
        label = label.strip()
        if len(label) < 4 or not re.search(r"(?<!\w)" + re.escape(label) + r"(?!\w)", text, re.IGNORECASE):
            continue
        node["source_file"] = relative
        restored = True
        if node.get("file_type") == "code":
            node.setdefault("verification", "unverified")
    return restored


def complete_document(root, document, result):
    if result.get("failed_chunks") or result.get("uncovered_files") or result.get("_partial_files"):
        return False
    return not any(item.get("_partial") for group in SEMANTIC_GROUPS for item in result.get(group, [])) and any(
        root / (item.get("source_file") or "") == document
        for group in ("nodes", "hyperedges") for item in result.get(group, [])
    )


def document_profile():
    return hashlib.sha256(json.dumps([
        os.environ.get("OPENAI_BASE_URL", ""), os.environ.get("OPENAI_MODEL", ""), "0.9.96"
    ]).encode()).hexdigest()


def read_document_checkpoint(root, document, checkpoint):
    directory, name, identity = checkpoint
    file = directory / name
    if not file.is_file() or file.is_symlink():
        return None
    try:
        saved = json.loads(file.read_text(encoding="utf-8"))
        if saved.get("identity") == identity and complete_document(root, document, saved["result"]):
            return saved["result"]
    except (OSError, ValueError, AttributeError, KeyError, TypeError):
        pass
    return None


def documents_without_checkpoints(root, out, documents, deep_roots=()):
    profile = document_profile()
    if not any((out / "cache" / name).is_dir() for name in ("document-checkpoints", "document-checkpoints-deep")):
        return documents

    def has_checkpoint(file):
        try:
            return read_document_checkpoint(root, file, document_checkpoint(root, out, file, profile, in_deep_scope(root, file, deep_roots))) is not None
        except OSError:
            return False

    return [file for file in documents if not has_checkpoint(file)]


def queue_without_checkpoints(root, out, documents, manifest, deep_roots=()):
    return document_queue(root, documents_without_checkpoints(root, out, documents, deep_roots), manifest)


def extract_documents(root, out, documents, attempt, progress=lambda stage: None, checkpointed=lambda file: None, deep_roots=()):
    if not documents:
        return None
    base = urlsplit(os.environ.get("OPENAI_BASE_URL", ""))
    key = os.environ.get("OPENAI_API_KEY")
    model = os.environ.get("OPENAI_MODEL")
    missing = [name for name, available in (
        ("url", base.scheme == "https" and base.hostname), ("model", model), ("key", key),
    ) if not available]
    if missing:
        attempt.update(reason="provider-not-configured", missing_provider_fields=missing)
        return None
    if not openai_available():
        attempt["reason"] = "openai-sdk-missing"
        return None
    from graphify.llm import _resolve_api_timeout, extract_corpus_parallel

    # Only publish the origin. An endpoint path, user info or query may contain credentials.
    attempt.update(destination=f"{base.scheme}://{base.netloc.rsplit('@', 1)[-1]}", model=model if model != key else "",
                   state="processing", request_timeout_seconds=_resolve_api_timeout())
    write_document_state(out, "documents-attempt.json", attempt)
    progress("documents-provider")

    # Separate our complete-file checkpoints from the engine's per-slice cache.
    profile = document_profile()
    failures = DocumentFailureSummary()
    completed = {}
    missing = []
    totals = Counter()
    pending = {}

    def report_progress():
        suffix = f":{len(missing)}" if missing else ""
        progress(f"documents-progress:{len(completed)}:{len(documents)}{suffix}")

    def fail(document, reasons, response=None):
        missing.append(document)
        attempts = attempt.setdefault("failed_files", [])
        if len(attempts) < 2000:
            record = {"path": str(document.relative_to(root)), "reasons": list(reasons)}
            if response is not None:
                record["response"] = response
            if {"timeout", "provider-timeout"}.intersection(reasons):
                record["request_timeout_seconds"] = attempt["request_timeout_seconds"]
            attempts.append(record)
        attempt["failed_file_count"] = len(missing)
        attempt["uncovered"] = document_paths(root, sorted(missing)[:2000])
        write_document_state(out, "documents-attempt.json", attempt)
        report_progress()

    def merge(document, details):
        completed[document] = details
        checkpointed(document)
        report_progress()

    for document in documents:
        try:
            checkpoint = document_checkpoint(root, out, document, profile, in_deep_scope(root, document, deep_roots))
        except OSError:
            fail(document, ["local-io"])
            continue
        saved = read_document_checkpoint(root, document, checkpoint)
        if saved is not None:
            merge(document, saved)
        else:
            pending[document] = checkpoint
    attempt["reused"] = len(completed)
    tokens = {"input_tokens": 0, "output_tokens": 0}

    def extract_one(document):
        text = None

        def extract(depth):
            nonlocal text
            counts = failures.start_file()
            wrong_source = False
            grounded = False
            incomplete_chunks = 0

            def restore_sources(_index, total, chunk):
                nonlocal wrong_source, text, grounded, incomplete_chunks
                restore_document_basename(root, document, chunk)
                nodes = chunk.get("nodes", [])
                if any(node.get("source_file") in (None, "") for node in nodes):
                    if text is None:
                        try:
                            with document.open(encoding="utf-8") as source_file:
                                text = source_file.read(262_144)
                        except (OSError, UnicodeError):
                            text = ""
                    grounded |= restore_grounded_sources(root, document, nodes, text)
                wrong_source |= any(
                    isinstance(source := item.get("source_file"), str) and source and root / source != document
                    for item in chunk.get("nodes", [])
                )
                if total > 1 and (nodes or chunk.get("edges") or chunk.get("hyperedges")):
                    attributed = any(root / (node.get("source_file") or "") == document for node in nodes)
                    if not attributed:
                        incomplete_chunks += 1
                        if not nodes and chunk.get("edges"):
                            counts["edges-without-nodes"] += 1


            result = extract_corpus_parallel(
                [document], backend="openai", api_key=key, model=model, root=root, cache_root=out,
                chunk_size=1, token_budget=None, max_retry_depth=depth, max_concurrency=1,
                deep_mode=in_deep_scope(root, document, deep_roots), on_chunk_done=restore_sources,
            )
            if counts["provider-timeout"]:
                # The pinned engine returns an empty successful chunk on SDK timeout.
                result["failed_chunks"] = result.get("failed_chunks", 0) + counts["provider-timeout"]
            if incomplete_chunks:
                result["_partial_files"] = sorted({*result.get("_partial_files", []), str(document)})
                result["incomplete_chunks"] = incomplete_chunks
                if "edges-without-nodes" not in counts:
                    counts["unattributed-slices"] += 1
            if result.get("uncovered_files") and not result.get("failed_chunks"):
                nodes = result.get("nodes", [])
                if wrong_source:
                    counts["source-mismatch"] += 1
                if any(node.get("source_file") in (None, "") for node in nodes):
                    counts["nodes-without-source"] += 1
                if not nodes and result.get("edges") and not incomplete_chunks:
                    counts["edges-without-nodes"] += 1
            if grounded and complete_document(root, document, result):
                bound = [node for node in result["nodes"] if node.get("source_file")]
                removed = {node.get("id") for node in result["nodes"] if not node.get("source_file")} - {
                    node.get("id") for node in bound
                }
                result["nodes"] = bound
                result["edges"] = [edge for edge in result.get("edges", [])
                                   if edge.get("source") not in removed and edge.get("target") not in removed]
                result["hyperedges"] = [edge for edge in result.get("hyperedges", [])
                                        if not removed.intersection(edge.get("nodes") or [])]
            return result, counts

        result, counts = extract(0)
        retryable = {"response-empty", "response-no-graph", "response-truncated", "edges-without-nodes"}
        if result.get("failed_chunks") or complete_document(root, document, result) or not retryable.intersection(counts):
            return result, counts, False
        # A usable HTTP response with missing output is different from a transport
        # failure. Retry it once, asking Graphify to split slices only on truncation.
        recovered, recovered_counts = extract(int("response-truncated" in counts))
        return recovered, recovered_counts, True

    durations = {}
    file_timings = attempt.setdefault("file_timings", {})

    def timed_extract(document):
        started = monotonic()
        try:
            return extract_one(document)
        finally:
            durations[document] = round((monotonic() - started) * 1000)

    def record_timing(document, state):
        path = document.relative_to(root).as_posix()
        if path in file_timings or len(file_timings) < 2000:
            file_timings[path] = {
                "elapsed_ms": durations[document], "state": state,
            }

    if pending:
        workers = min(len(pending), max(1, int(os.environ.get("GRAPHIFY_CONCURRENCY", "1"))))
        attempt["workers"] = workers
        pool = ThreadPoolExecutor(max_workers=workers)
        try:
            with redirect_stderr(failures):
                futures = {pool.submit(timed_extract, document): document for document in pending}
                for future in as_completed(futures):
                    document = futures[future]
                    try:
                        result, counts, retried = future.result()
                    except Exception as error:
                        record_timing(document, "failed")
                        code = getattr(error, "status_code", None)
                        reason = ("provider-timeout" if isinstance(error, TimeoutError)
                                  or type(error).__name__ == "APITimeoutError" else "provider-error")
                        attempt.setdefault("reason", reason)
                        if type(code) is int and 400 <= code <= 599:
                            attempt["http_status"] = code
                            reason = f"HTTP {code}"
                        fail(document, [reason])
                        continue
                    record_timing(document, "failed")
                    if counts["provider-timeout"]:
                        attempt.setdefault("reason", "provider-timeout")
                    if retried:
                        attempt["retried"] = attempt.get("retried", 0) + 1
                    totals.update(counts)
                    attempt["failures"] = dict(totals)
                    attempt["failed_chunks"] = attempt.get("failed_chunks", 0) + result.get("failed_chunks", 0)
                    directory, name, identity = pending[document]
                    if not complete_document(root, document, result):
                        reasons = list(counts)
                        if not reasons:
                            if result.get("failed_chunks"):
                                reasons.append("provider-error")
                            elif result.get("_partial_files") or any(
                                item.get("_partial") for group in SEMANTIC_GROUPS for item in result.get(group, [])
                            ):
                                reasons.append("incomplete")
                            else:
                                reasons.append("source-omitted")
                        response = None
                        if {"nodes-without-source", "edges-without-nodes", "unattributed-slices"}.intersection(reasons):
                            nodes = result.get("nodes", [])
                            response = {"nodes": len(nodes), "edges": len(result.get("edges", [])),
                                        "without_source": sum(node.get("source_file") in (None, "") for node in nodes)}
                            if result.get("incomplete_chunks"):
                                response["incomplete_chunks"] = result["incomplete_chunks"]
                        fail(document, reasons, response)
                        continue
                    try:
                        if document_checkpoint(root, out, document, profile, in_deep_scope(root, document, deep_roots))[2] != identity:
                            fail(document, ["file-changed"])
                            continue
                        directory.mkdir(parents=True, exist_ok=True)
                        write_document_state(directory, name, {"identity": identity, "result": result})
                    except OSError:
                        fail(document, ["local-io"])
                        continue
                    record_timing(document, "completed")
                    merge(document, result)
                    write_document_state(out, "documents-attempt.json", attempt)
                    for field in tokens:
                        tokens[field] += result.get(field) or 0
        finally:
            pool.shutdown(wait=False, cancel_futures=True)
    attempt["failures"] = dict(totals)
    attempt["uncovered"] = document_paths(root, sorted(missing)[:2000])
    if missing:
        attempt.setdefault("reason", "incomplete")
    if not completed:
        return None
    combined = {group: [] for group in SEMANTIC_GROUPS}
    for document in documents:
        if document in completed:
            details = completed[document]
            for group in SEMANTIC_GROUPS:
                combined[group].extend(details.get(group, []))
    return {**combined, **tokens}, set(completed)


def report_connections(graph, communities):
    from graphify.analyze import surprising_connections

    connections = surprising_connections(graph, communities)
    node_ids = {}
    for node, attrs in graph.nodes(data=True):
        node_ids.setdefault((attrs.get("label", node), attrs.get("source_file", "")), []).append(node)
    for connection in connections:
        source, target = (
            node_ids.get((connection[role], source_file), [])
            for role, source_file in zip(("source", "target"), connection["source_files"])
        )
        if len(source) != 1 or len(target) != 1:
            continue
        src, dst = source[0], target[0]
        connection.update(source_id=src, target_id=dst)
        between = graph.get_edge_data(src, dst) or {}
        scores = {attrs["confidence_score"] for attrs in (between.values() if graph.is_multigraph() else [between])
                  if attrs.get("relation") == connection["relation"]
                  and attrs.get("confidence", "EXTRACTED") == connection["confidence"]
                  and isinstance(attrs.get("confidence_score"), (float, int))}
        if len(scores) == 1:
            connection["confidence_score"] = next(iter(scores))
    return connections


def check_knowledge_sources(root, out, scope):
    warnings = 0
    for manifest in scope.get("knowledge_layers", {}).get("soo-deep", {}).get("source_manifests", []):
        file = (root / manifest).resolve()
        if not file.is_relative_to(out) or not file.is_file():
            warnings += 1
            continue
        for relative, expected in json.loads(file.read_text(encoding="utf-8")).items():
            source = (root / relative).resolve()
            if not source.is_relative_to(root) or not source.is_file():
                warnings += 1
            elif isinstance(expected, int):
                with source.open("rb") as lines:
                    warnings += sum(1 for _ in lines) != expected
            else:
                warnings += hashlib.sha256(source.read_bytes()).hexdigest() != expected
    return warnings


def enrich_graph_html(path, graph, communities, aggregate):
    """Add source context to the pinned Graphify HTML exporter."""
    def location(attrs):
        file = attrs.get("source_file") or ""
        return file + (f":{attrs['source_location']}" if file and attrs.get("source_location") else "")

    def kind(attrs):
        if attrs.get("external"):
            return "Внешний символ"
        if attrs.get("_callable"):
            return "Метод" if attrs.get("_callable_class") else "Функция"
        if attrs.get("file_type") == "document":
            return "Сущность документа"
        return "Файл" if attrs.get("label") == Path(attrs.get("source_file") or "").name else "Символ"

    def describe(node):
        attrs = graph.nodes[node]
        return {"name": str(attrs.get("label") or node), "source": location(attrs), "kind": kind(attrs)}

    if aggregate:
        details = {}
        for cid, members in communities.items():
            ordered = sorted((node for node in members if node in graph),
                             key=lambda node: (-graph.degree(node), str(node)))
            files = list(dict.fromkeys(graph.nodes[node].get("source_file") for node in ordered
                                       if graph.nodes[node].get("source_file")))
            details[str(cid)] = {"kind": "Группа узлов", "members": [describe(node) for node in ordered[:8]],
                                 "files": files, "fileCount": len(files)}
    else:
        details = {str(node): describe(node) for node in graph}

    html = path.read_text(encoding="utf-8")
    payload = json.dumps(details).replace("<", "\\u003c")
    fixes = {
        "#info-content { font-size:": "#info-content { max-height: 48vh; overflow-y: auto; font-size:",
        'placeholder="Search nodes..."': 'placeholder="Название узла или путь файла"',
        "// Build vis datasets": f"const SOURCE_DETAILS = new Map(Object.entries({payload}));\n// Build vis datasets",
        "font: n.font, title: n.title,": """font: n.font, title: [n.title, SOURCE_DETAILS.get(String(n.id))?.kind,
    SOURCE_DETAILS.get(String(n.id))?.source].filter(Boolean).join(' · '),""",
        "  html += `<div class=\"field\">Degree: ${n.degree}</div>`;": """  const detail = SOURCE_DETAILS.get(String(n.id));
  if (detail) {
    html += `<div class="field">Тип узла: ${esc(detail.kind)}</div>`;
    if (detail.source) html += `<div class="field" style="overflow-wrap:anywhere">Путь: ${esc(detail.source)}</div>`;
    if (detail.members) {
      html += '<div class="field"><b>Ключевые узлы группы</b></div>';
      for (const member of detail.members) {
        html += `<div class="field" style="overflow-wrap:anywhere"><b>${esc(member.name)}</b> · ${esc(member.kind)}<br>${esc(member.source)}</div>`;
      }
    }
    if (detail.files?.length) {
      html += `<div class="field"><b>Файлы группы (${esc(detail.fileCount)})</b></div>`;
      for (const file of detail.files.slice(0, 20)) html += `<div class="field" style="overflow-wrap:anywhere">${esc(file)}</div>`;
      if (detail.fileCount > 20) html += `<div class="field">Показаны первые 20. Поиск проверяет все пути.</div>`;
    }
  }
  html += `<div class="field">Degree: ${n.degree}</div>`;""",
        "n.label.toLowerCase().includes(q)": """[n.label, n.source_file, ...(SOURCE_DETAILS.get(String(n.id))?.files || [])]
    .some(value => value && value.toLowerCase().includes(q))""",
    }
    for original, replacement in fixes.items():
        if original not in html:
            raise ValueError("unexpected Graphify HTML template")
        html = html.replace(original, replacement, 1)
    path.write_text(html, encoding="utf-8")


def label_report_communities(graph, communities, gods, progress):
    from graphify.llm import label_communities

    batch_size = 40
    ordered = sorted(communities.items(), key=lambda entry: -len(entry[1]))
    batches = [dict(ordered[i:i + batch_size]) for i in range(0, len(ordered), batch_size)]
    names = {}
    metrics = {"groups_named": 0, "groups_total": len(communities), "label_batches_failed": 0}
    if not batches:
        return names, metrics

    def label_batch(batch):
        return label_communities(graph, batch, backend="openai", model=os.environ["OPENAI_MODEL"],
                                 gods=gods, batch_size=batch_size, max_concurrency=1)

    examples = []

    def publish_progress(done):
        progress("label-progress:" + json.dumps({
            "done": done, "total": len(batches), "examples": examples, **metrics,
        }))

    publish_progress(0)
    workers = max(1, min(len(batches), int(os.environ.get("GRAPHIFY_CONCURRENCY", "1"))))
    with ThreadPoolExecutor(max_workers=workers) as pool:
        futures = {pool.submit(label_batch, batch): batch for batch in batches}
        for done, future in enumerate(as_completed(futures), 1):
            try:
                generated = {cid: name for cid, name in future.result().items()
                             if cid in futures[future] and not re.fullmatch(r"Community \d+", name)}
            except Exception:
                metrics["label_batches_failed"] += 1
            else:
                if generated:
                    names.update(generated)
                    examples = [" ".join(name.split())[:100] for name in list(generated.values())[:3]]
            metrics["groups_named"] = len(names)
            publish_progress(done)
    return names, metrics


def update_index(root, out, operation, scope, paths, keep=5, attempt=None, progress=lambda stage: None, deep_only=False, label_report=False, selected_documents=None):
    if label_report:
        progress("label-prepare")
    from graphify.analyze import god_nodes, suggest_questions
    from graphify.build import _is_ast_tier, build_merge
    from graphify.cluster import cluster, label_communities_by_hub, remap_communities_to_previous, score_all
    from graphify.detect import save_manifest
    from graphify.export import to_html, to_json
    from graphify.report import generate

    rebuild = operation == "rebuild"
    graph_file = out / "graph.json"
    if not graph_file.is_file() and not rebuild:
        return {"state": "missing"}
    graph = validate_graph(graph_file) if graph_file.is_file() else {"nodes": [], "links": []}
    repo = repository_for_scope(root, paths)
    if repo is None:
        return {"state": "git-required"}
    head = git(repo, "rev-parse", "HEAD").decode().strip()
    if working_changes(root, paths, scope, repo):
        return {"state": "dirty"}
    indexed = graph.get("built_at_commit")
    if operation in ("update-docs", "recluster") and indexed != head:
        if not indexed or visible_changes(root, paths, scope, scoped_diff(root, repo, paths, indexed, head)):
            return {"state": "code-first"}
    if (out / ".scope_changed").exists() and not rebuild:
        return {"state": "reindex"}
    layer_warning = check_knowledge_sources(root, out, scope) if rebuild else 0
    scans = scan(root, out, paths, scope)
    tracked = tracked_files(repo, head)
    eligible = code_candidates(scans, tracked)
    deep_roots = scope.get("deep_roots", [])
    documents, manifest_rows = pending_documents(scans, tracked, root, out, deep_roots)
    waiting = set(documents_without_checkpoints(root, out, documents, deep_roots))
    queue = document_queue(root, [file for file in documents if file in waiting], manifest_rows)
    changed_paths = set()
    if operation == "update-code" and indexed != head:
        changed_paths = {root / os.fsdecode(f) for f in scoped_diff(root, repo, paths, indexed, head).split(b"\0") if f}
    sources = sorted(eligible if rebuild else eligible & changed_paths)
    deleted = {str(p.relative_to(root)) for p in changed_paths if not p.exists()}
    deleted_docs = {
        f for f in manifest_rows
        if manifest_rows[f].get("semantic_hash")
        and any(Path(f).is_relative_to(root / path) for path in paths)
        and (not Path(f).exists() or document_size(Path(f)) == 0)
    }
    deferred_deletions = bool(deleted_docs) and selected_documents is not None
    sem = None
    refreshed = set()
    remaining = set(documents)
    if attempt is not None:
        selected = [file for file in documents
                    if (not deep_only or in_deep_scope(root, file, deep_roots))
                    and (selected_documents is None or file.relative_to(root).as_posix() in selected_documents)]
        if selected_documents is not None:
            deleted_docs = set()
            if not selected:
                return {"state": "selection-empty", "documents": queue["count"]}
        if deep_only and not deep_roots:
            return {"state": "failed", "error": "no-deep-roots"}
        if deep_only and not selected:
            return {"state": "current", "documents": queue["count"]}
        attempt["queued"] = len(selected)
        attempt["files"] = document_paths(root, selected[:2000])
        write_document_state(out, "documents-queue.json", queue)

        def checkpointed(document):
            remaining.discard(document)
            waiting.discard(document)
            attempt["processed"] = attempt.get("processed", 0) + 1
            if selected_documents is not None:
                attempt.setdefault("completed_selection", []).append(document.relative_to(root).as_posix())
            write_document_state(out, "documents-queue.json", document_queue(root, [file for file in documents if file in waiting], manifest_rows))

        extraction = extract_documents(root, out, selected, attempt, progress, checkpointed, deep_roots)
        if extraction is not None:
            sem, refreshed = extraction
            progress("documents-publish")
    pending = bool(remaining) or deferred_deletions or bool(deleted_docs and operation != "update-docs")
    if operation != "update-docs":
        deleted_docs = set()
    if pending:
        (out / "needs_update").touch()
    if operation == "update-docs" and pending and sem is None:
        return {"state": "partial", "documents": queue["count"]}
    if not rebuild and operation != "recluster" and not sources and not deleted and not deleted_docs and sem is None and indexed == head:
        write_document_state(out, "documents-queue.json", queue)
        return {"state": "partial" if pending else "current", "documents": queue["count"]}
    from graphify.extract import extract
    ast = extract(sources, cache_root=out, root=root, parallel=False) if sources else {"nodes": [], "edges": []}
    if failed_sources := ast.get("failed_sources"):
        files = document_paths(root, [root / file for file in failed_sources])
        return {"state": "failed", "error": "ast-failed-sources",
                "failed_count": len(failed_sources), "failed_files": files[:12]}
    with tempfile.TemporaryDirectory(prefix=".graphify-ast-", dir=out) as directory:
        staged = Path(directory)
        base = staged / "base.json"
        for key in ("nodes", "links"):
            graph[key] = [
                item for item in graph[key]
                if not _is_ast_tier(item) or (not rebuild and item.get("source_file") not in deleted)
            ]
        base.write_text(json.dumps(graph, ensure_ascii=False))
        G = build_merge([ast] + ([sem] if sem else []), graph_path=base,
                        prune_sources=list(deleted_docs), root=root, directed=graph.get("directed", True))
        if sem and G.graph.get("_unverified_semantic_shrink"):
            attempt["reason"] = "graph-validation"
            if not sources and not deleted and not deleted_docs:
                (out / "needs_update").write_text("1\n")
                return {"state": "partial", "documents": len(remaining)}
            pending = True
            sem = None
            refreshed.clear()
            G = build_merge([ast], graph_path=base, prune_sources=list(deleted_docs),
                            root=root, directed=graph.get("directed", True))
        replaced = refreshed | set(map(Path, deleted_docs))
        def retain_semantic(item):
            return not _is_ast_tier(item) and root / item.get("source_file", "") not in replaced
        preserved = {
            n["id"]: n for n in graph["nodes"] if retain_semantic(n) and n["id"] not in G
        }
        if not G:
            raise ValueError("candidate graph is empty")
        # The merge can drop an orphan whose only AST link was deleted.
        # Preserve its semantic record while documentation awaits refresh.
        for node_id, attrs in preserved.items():
            G.add_node(node_id, **{k: v for k, v in attrs.items() if k != "id"})
        for edge in graph["links"]:
            source, target = edge["source"], edge["target"]
            if (source in preserved or target in preserved) and source in G and target in G and retain_semantic(edge):
                G.add_edge(source, target, **{k: v for k, v in edge.items() if k not in {"source", "target", "key"}})
        communities = cluster(G)
        previous = {n["id"]: n["community"] for n in graph["nodes"] if isinstance(n.get("community"), int)}
        communities = remap_communities_to_previous(communities, previous)
        labels = {}
        for n in graph["nodes"]:
            name = n.get("community_name")
            if isinstance(n.get("community"), int) and name and not re.fullmatch(r"Community \d+", name):
                labels.setdefault(n["community"], name)
        labels = {cid: labels.get(cid, name) for cid, name in label_communities_by_hub(G, communities).items()}
        gods = god_nodes(G)
        surprises = report_connections(G, communities)
        label_metrics = {}
        if label_report:
            if not all(os.environ.get(name) for name in ("OPENAI_BASE_URL", "OPENAI_MODEL", "OPENAI_API_KEY")):
                return {"state": "failed", "error": "report-provider"}
            generated, label_metrics = label_report_communities(G, communities, gods, progress)
            if not generated:
                return {"state": "failed", "error": "report-labeling", **label_metrics}
            labels.update(generated)
            progress("label-publish")
        report = generate(
            G, communities, score_all(G, communities), labels, gods, surprises,
            {"files": {"code": sorted(map(str, eligible))}, "total_files": len(eligible),
             "total_words": sum(scan["total_words"] for scan in scans)},
            {"input": (sem or {}).get("input_tokens", 0), "output": (sem or {}).get("output_tokens", 0)}, str(root),
            suggested_questions=suggest_questions(G, communities, labels), built_at_commit=head,
        )
        pending_note = "\n\nAST extraction ran locally."
        if sem:
            pending_note += f" The configured provider refreshed {len(refreshed)} documents."
        if pending:
            pending_note += " Semantic refresh is pending."
        if layer_warning:
            pending_note += f" soo-deep retained; {layer_warning} source manifest differences require review."
        (staged / "GRAPH_REPORT.md").write_text(report + pending_note + "\n")
        (staged / ".graphify_labels.json").write_text(json.dumps(labels, ensure_ascii=False))
        if not to_json(G, communities, str(staged / "graph.json"), community_labels=labels, built_at_commit=head):
            raise ValueError("graph export declined")
        if G.number_of_nodes() > 5000:
            print("Graphify: HTML будет представлен на уровне сообществ.", flush=True)
        if not to_html(G, communities, str(staged / "graph.html"), community_labels=labels, node_limit=5000):
            raise ValueError("HTML export declined")
        enrich_graph_html(staged / "graph.html", G, communities, G.number_of_nodes() > 5000)
        if (out / "manifest.json").is_file():
            shutil.copy2(out / "manifest.json", staged / "manifest.json")
        manifest = staged / "manifest.json"
        save_manifest(
            {"code": list(map(str, sources))}, manifest_path=str(manifest), root=root, kind="ast",
            ast_empty={str(root / p) for p in ast.get("skipped_sources", [])},
            clear_ast={str(root / p) for p in deleted} |
                ({f for f in manifest_rows if Path(f) not in eligible} if rebuild else set()),
        )
        if sem:
            from graphify.cli import _stamped_manifest_files
            found = _stamped_manifest_files({"document": list(map(str, refreshed))}, sem, root)
            if set(found["document"]) != set(map(str, refreshed)):
                raise ValueError("Semantic result did not cover every document")
            save_manifest(found, manifest_path=str(manifest), root=root, kind="semantic")
        if refreshed or deleted_docs:
            rows = json.loads(manifest.read_text())
            for file in refreshed:
                rows[normalize("NFC", file.relative_to(root).as_posix())]["semantic_mode"] = (
                    "deep" if in_deep_scope(root, file, deep_roots) else "standard"
                )
            for path in deleted_docs:
                rows.pop(str(Path(path).relative_to(root)), None)
            manifest.write_text(json.dumps(rows, ensure_ascii=False, indent=2))
        from graphify.detect import load_manifest
        exported = load_manifest(str(manifest), root=root)
        candidates = document_candidates(scans, tracked, root)
        staged_queue = queue_without_checkpoints(root, out, [file for file in documents if file in remaining], manifest_rows, deep_roots)
        ready = len(remaining) - staged_queue["count"]
        coverage = [
            "## Покрытие индекса", "",
            f"- Код с отметкой AST: {sum(bool(exported.get(str(f), {}).get('ast_hash')) for f in eligible)} из {len(eligible)} файлов.",
            f"- Документы в области: {len(candidates)}. Пустых: {sum(document_size(f) == 0 for f in candidates)}.",
            f"- Документы в опубликованной семантике: {sum(bool(exported.get(str(f), {}).get('semantic_hash')) for f in candidates)}.",
            f"- Опубликованы в режиме Deep: {sum(exported.get(str(f), {}).get('semantic_mode') == 'deep' for f in candidates)}.",
            f"- В очереди: {staged_queue['count']}. Готовы к записи в граф: {ready}.",
            f"- Ошибки в последней попытке: {(attempt or {}).get('failed_file_count', 0)}."
            if attempt is not None else "- Ход последней попытки и ошибки доступны во вкладке «Очередь».", "",
        ]
        first, separator, body = (staged / "GRAPH_REPORT.md").read_text().partition("\n\n")
        (staged / "GRAPH_REPORT.md").write_text(first + separator + "\n".join(coverage) + "\n" + body)
        result = validate_graph(staged / "graph.json")
        ids = {node["id"] for node in result["nodes"]}
        if any(node["id"] not in ids for node in graph["nodes"] if retain_semantic(node)):
            raise ValueError("export omitted semantic nodes")
        if git(repo, "rev-parse", "HEAD").decode().strip() != head or working_changes(root, paths, scope, repo):
            return {"state": "dirty"}
        if pending:
            (staged / "needs_update").touch()
        write_document_state(staged, "documents-queue.json", staged_queue)
        if (out / "graph.json").is_file():
            backup_index(out)
        publish(staged, out)
        prune_backups(out, keep)
        if rebuild:
            (out / ".scope_changed").unlink(missing_ok=True)
        if attempt is not None:
            attempt["indexed"] = len(refreshed)
            attempt["removed"] = len(deleted_docs)
        return {"state": "partial" if pending else "updated", "documents": staged_queue["count"],
                "nodes": len(G), "links": G.number_of_edges(), "layer_warnings": layer_warning, **label_metrics}


def run_graph_command(root, args):
    return subprocess.run([sys.executable, "-m", "graphify", *args], cwd=root,
                          capture_output=True, text=True, timeout=120)


def graph_tools(root, out, operation, data):
    graph_path = out / "graph.json"
    if not graph_path.is_file() or graph_path.is_symlink():
        return {"state": "missing"}
    if operation in ("report-preview", "report-review"):
        from networkx import node_link_graph
        from graphify.analyze import god_nodes, suggest_questions
        from graphify.cluster import cluster, label_communities_by_hub, score_all
        from graphify.report import generate

        snapshot = validate_graph(graph_path)
        graph = node_link_graph(snapshot, edges="links")
        if operation == "report-review":
            membership = {}
            for node, attrs in graph.nodes(data=True):
                if attrs.get("community") is not None:
                    membership.setdefault(attrs["community"], []).append(node)
            return {"state": "ok", "connections": report_connections(graph, membership)}
        variants = []
        files = {attrs.get("source_file") for _, attrs in graph.nodes(data=True) if attrs.get("source_file")}
        for name, resolution, hub_limit in (
            ("Обзор", 0.7, None), ("Подробный", 1.0, None), ("С фильтром хабов", 1.0, 99),
        ):
            groups = cluster(graph, resolution=resolution, exclude_hubs_percentile=hub_limit)
            labels = label_communities_by_hub(graph, groups)
            text = generate(graph, groups, score_all(graph, groups), labels, god_nodes(graph),
                            report_connections(graph, groups),
                            {"total_files": len(files), "warning": "Preview from existing graph."}, {}, str(root),
                            suggested_questions=suggest_questions(graph, groups, labels),
                            built_at_commit=snapshot.get("built_at_commit"))
            variants.append({"name": name, "resolution": resolution, "hub_limit": hub_limit,
                             "groups": len(groups), "text": text[:100000],
                             "truncated": len(text) > 100000})
        return {"state": "ok", "variants": variants}
    if operation == "nodes":
        graph = validate_graph(graph_path)
        needle = data["query"].casefold()
        nodes = []
        for node in graph["nodes"]:
            if any(needle in (node.get(key) or "").casefold()
                   for key in ("label", "source_file", "community_name")):
                nodes.append({key: node.get(key) for key in
                              ("id", "label", "source_file", "source_location", "community_name")})
                if len(nodes) == 100:
                    break
        return {"state": "ok", "nodes": nodes}
    if operation == "navigate":
        kind = data["kind"]
        if kind == "diagnose":
            args = ["diagnose", "multigraph"]
        elif kind in ("query", "explain", "affected"):
            args = [kind, data["first"]]
        elif kind == "path":
            args = ["path", data["first"], data["second"]]
        else:
            raise ValueError("unknown navigation operation")
        result = run_graph_command(root, [*args, "--graph", str(graph_path)])
        return {"state": "ok" if result.returncode in (0, 3, 4) else "failed",
                "text": (result.stdout or result.stderr)[-50000:]}
    if operation == "export":
        kind = data["kind"]
        if kind == "svg":
            from importlib.util import find_spec
            if find_spec("matplotlib") is None:
                return {"state": "failed", "error": "svg-dependency"}
        if kind not in ("html", "svg", "graphml", "obsidian", "wiki", "callflow-html", "neo4j", "tree"):
            raise ValueError("unknown export")
        folder = out / "exports"
        if folder.is_symlink():
            raise ValueError("symlinked export folder")
        folder.mkdir(exist_ok=True)
        target = Path(tempfile.mkdtemp(prefix=kind + "-", dir=folder))
        env = {**os.environ, "GRAPHIFY_OUT": str(target)}
        staged_graph = target / "graph.json"
        shutil.copy2(graph_path, staged_graph)
        args = ["export", kind, "--graph", str(staged_graph)]
        if kind == "tree":
            args = ["tree", "--graph", str(staged_graph), "--output", str(target / "GRAPH_TREE.html")]
        if kind == "obsidian":
            args.extend(["--dir", str(target)])
        if kind == "callflow-html":
            args.extend(["--output", str(target / "callflow.html")])
        try:
            result = subprocess.run([sys.executable, "-m", "graphify", *args], cwd=target,
                                    env=env, capture_output=True, timeout=120)
        finally:
            staged_graph.unlink(missing_ok=True)
        return {"state": "ok", "path": str(target)} if not result.returncode else {"state": "failed"}
    dependencies = out / "mcp-deps"
    env = {"GRAPHIFY_QUERY_LOG_DISABLE": "1"}
    if dependencies.is_dir() and not dependencies.is_symlink():
        sys.path.insert(0, str(dependencies))
        env["PYTHONPATH"] = str(dependencies)
    from mcp import ClientSession, StdioServerParameters
    from mcp.client.stdio import stdio_client
    import asyncio

    args = ["-m", "graphify.serve", "--graph", str(graph_path)]
    params = StdioServerParameters(command=sys.executable, args=args, env=env)

    async def probe():
        async with stdio_client(params) as (read, write):
            async with ClientSession(read, write) as session:
                await session.initialize()
                tools = await session.list_tools()
                stats = await session.call_tool("graph_stats", {})
                if stats.is_error:
                    raise ValueError("MCP graph stats failed")
                return [tool.name for tool in tools.tools]

    tools = asyncio.run(asyncio.wait_for(probe(), timeout=30))
    return {"state": "ok", "tools": tools,
            "config": {"mcpServers": {"graphify": {"command": sys.executable, "args": args, "env": env}}}}


def ensure_index_ignored(out):
    path = out / ".gitignore"
    if path.is_symlink() or (path.exists() and not path.is_file()):
        raise ValueError("invalid index ignore file")
    existing = path.read_bytes() if path.is_file() else b""
    if existing.splitlines()[-1:] == [b"/*"]:
        return
    separator = b"\n" if existing and not existing.endswith(b"\n") else b""
    with tempfile.TemporaryDirectory(prefix=".ignore-stage-", dir=out) as directory:
        staged = Path(directory) / ".gitignore"
        staged.write_bytes(existing + separator + b"/*\n")
        if path.is_file():
            shutil.copymode(path, staged)
        os.replace(staged, path)


def index_settings(root, out, data):
    from agent_rules import install_skill, render, render_pointer, write_index_rules, write_rules

    scope_file = out / "scope.json"
    if scope_file.is_symlink():
        raise ValueError("invalid scope configuration")
    scope = json.loads(scope_file.read_text(encoding="utf-8")) if scope_file.is_file() else {}
    data = data or {}
    old_paths = scope_paths(root, scope.get("include_roots", ["."]), require_existing=False)
    old_patterns = scope.get("exclude", [])
    old_deep = scope.get("deep_roots", [])
    paths = scope_paths(root, data["include_roots"]) if "include_roots" in data else old_paths
    entries = data.get("deep_roots", old_deep)
    deep_roots = scope_paths(root, entries, require_existing="deep_roots" in data) if entries else []
    if not all(any((root / entry).is_relative_to(root / parent) for parent in paths) for entry in deep_roots):
        return {"state": "failed", "error": "deep-outside-scope"}
    deep_changed = deep_roots != old_deep
    patterns = data.get("exclude", old_patterns)
    if not isinstance(patterns, list) or not all(isinstance(pattern, str) and "\n" not in pattern and "\r" not in pattern
                                                  for pattern in patterns):
        raise ValueError("invalid exclusion list")
    failed_files = data.get("exclude_files", [])
    if not isinstance(failed_files, list) or not all(
        isinstance(file, str) and not Path(file).is_absolute() and ".." not in Path(file).parts
        and "\r" not in file and "\n" not in file for file in failed_files
    ):
        raise ValueError("invalid file exclusions")
    patterns = list(dict.fromkeys([*patterns, *(f"@file:{file}" for file in failed_files)]))
    if any("\n" in path or "\r" in path for path in paths):
        raise ValueError("invalid index path")
    block = render_pointer(root, out)
    guide = render(root, out, paths, patterns, sys.executable)
    changed = paths != old_paths or patterns != old_patterns
    skill = None
    if data.get("save") or data.get("write_rules") or data.get("prepare_rules"):
        from graphify.watch import _rebuild_lock

        if (out / ".rebuild.lock").is_symlink():
            raise ValueError("symlinked Graphify lock")
        with _rebuild_lock(out) as locked:
            if not locked:
                return {"state": "busy"}
            ensure_index_ignored(out)
            if data.get("save") and (changed or deep_changed or not scope_file.is_file()):
                scope.update(include_roots=paths, exclude=patterns, deep_roots=deep_roots)
                with tempfile.TemporaryDirectory(dir=out) as temp:
                    candidate = Path(temp) / "scope.json"
                    candidate.write_text(json.dumps(scope, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
                    if (out / "graph.json").is_file():
                        if changed:
                            (out / ".scope_changed").touch()
                        if deep_changed:
                            (out / "needs_update").touch()
                    os.replace(candidate, scope_file)
            else:
                if scope_file.is_file():
                    current_scope = json.loads(scope_file.read_text(encoding="utf-8"))
                    current_paths = scope_paths(root, current_scope["include_roots"], require_existing=False)
                    guide = render(root, out, current_paths, current_scope.get("exclude", []), sys.executable)
                else:
                    guide = render(root, out, ["."], [], sys.executable)
            write_index_rules(out, guide)
            skill = install_skill(root, out)
    written = False
    if data.get("write_rules"):
        try:
            written = write_rules(root, block)
        except (OSError, ValueError):
            return {"state": "failed", "error": "agents-write", "scope_saved": bool(data.get("save") and changed)}
    return {"state": "ok", "include_roots": paths, "exclude": patterns, "deep_roots": deep_roots, "rules": block,
            "rules_written": written, "skill": skill, "scope_changed": bool(data.get("save") and changed)}


def scope_preview(root, out, data):
    from graphify.detect import ignored_predicate

    scope = index_settings(root, out, data)
    if scope["state"] != "ok":
        return scope
    paths = scope["include_roots"]
    repo = repository_for_scope(root, paths)
    if repo is None:
        return {"state": "git-required"}
    try:
        head = git(repo, "rev-parse", "--verify", "HEAD").decode().strip()
    except subprocess.CalledProcessError:
        return {"state": "git-required"}
    tracked = tracked_files(repo, head)
    with tempfile.TemporaryDirectory(prefix="graphify-preview-") as directory:
        scans = scan(root, Path(directory), paths, scope)
    code = code_candidates(scans, tracked)
    documents = {file for file in document_candidates(scans, tracked, root) if document_size(file) != 0}
    deep = {file for file in documents if in_deep_scope(root, file, scope["deep_roots"])}
    patterns, exact, folders = scope_exclusions(scope)
    checks = [(root / entry, ignored_predicate(root / entry, extra_excludes=patterns))
              for entry in paths if (root / entry).is_dir()]
    excluded = set()
    for file in tracked - code - documents:
        relevant = [ignored for base, ignored in checks if file.is_relative_to(base)]
        if relevant and (explicitly_excluded(file.relative_to(root), exact, folders)
                         or all(ignored(file) for ignored in relevant)):
            excluded.add(file)
    groups = {"code": code, "documents": documents - deep, "deep": deep, "excluded": excluded}
    return {"state": "ok", "head": head, "groups": {
        name: {"count": len(files), "paths": sorted(document_paths(root, files))[:500]}
        for name, files in groups.items()
    }}


def finish_selected_attempt(out, attempt, previous, selected):
    # A selective retry must preserve the last error on untouched documents.
    if selected is not None:
        failures = {row["path"]: row for row in attempt.get("failed_files", [])}
        completed = set(attempt.pop("completed_selection", []))
        for row in previous:
            if row["path"] not in completed:
                failures.setdefault(row["path"], row)
        if failures:
            attempt["failed_files"] = list(failures.values())[:2000]
            attempt["failed_file_count"] = max(len(failures), attempt.get("failed_file_count", 0))
    attempt["finished"] = datetime.now(timezone.utc).isoformat()
    write_document_state(out, "documents-attempt.json", attempt)


def execute(root, out, operation, data, keep=5, progress=lambda stage: None):
    if operation == "check":
        return check(root, out)
    if operation == "index-settings":
        return index_settings(root, out, data)
    if operation == "scope-preview":
        draft = {key: value for key, value in (data or {}).items()
                 if key in {"include_roots", "exclude", "deep_roots"}}
        return scope_preview(root, out, draft)
    if operation == "setup-project":
        from skill_release import installed_release, release_operation

        data = data or {}
        progress("scope")
        settings = index_settings(root, out, {**data, "save": True, "write_rules": False})
        if settings["state"] != "ok":
            return settings
        progress("index")
        graph = execute(root, out, "initialize", None, keep)
        if graph["state"] not in ("updated", "partial", "current"):
            return graph
        progress("skill-check")
        release = release_operation(out, "skill-release", None)
        if release["state"] == "ok" and (release["available"] or not installed_release(out)):
            progress("skill-download")
            release = release_operation(out, "skill-update", {"release": release["release"]})
        progress("rules")
        rules = index_settings(root, out, {"prepare_rules": True, "write_rules": data.get("write_rules")})
        if rules["state"] != "ok":
            return rules
        return {**rules, "skill_release": release.get("release"), "skill_error": release.get("error"),
                "documents_pending": graph["state"] == "partial"}
    if operation in ("skill-release", "skill-update"):
        from skill_release import release_operation
        result = release_operation(out, operation, data)
        if operation == "skill-update" and result["state"] == "ok":
            prepared = index_settings(root, out, {"prepare_rules": True})
            if prepared["state"] != "ok":
                return prepared
        return result
    if not out.is_dir():
        if operation == "backups":
            return {"state": "ok", "backups": []}
        if operation in ("scope", "nodes", "navigate", "export", "mcp", "remove", "restore",
                         "document-queue", "update-code", "update-docs", "recluster", "label-report",
                         "report-preview", "report-review"):
            return {"state": "missing"}
    if operation in ("test-provider", "provider-models"):
        from provider import provider_operation
        return provider_operation(operation)
    if operation in ("initialize", "rebuild"):
        try:
            _, paths = read_scope(root, out)
            repo = repository_for_scope(root, paths)
            if repo is None:
                return {"state": "git-required"}
            git(repo, "rev-parse", "--verify", "HEAD")
        except subprocess.CalledProcessError:
            return {"state": "git-required"}
    from graphify.watch import _rebuild_lock
    for name in (*ARTIFACTS, "scope.json", ".rebuild.lock"):
        if (out / name).is_symlink():
            raise ValueError("symlinked Graphify artifact")
    with _rebuild_lock(out) as locked:
        if not locked:
            return {"state": "busy"}
        if operation in ("initialize", "rebuild", "update-code", "update-docs", "recluster", "restore", "save-scope"):
            ensure_index_ignored(out)
        if operation == "initialize":
            if (out / "graph.json").exists():
                return {"state": "current"}
            operation = "rebuild"
        if operation in ("nodes", "navigate", "export", "mcp", "report-preview", "report-review"):
            return graph_tools(root, out, operation, data)
        if operation == "backups":
            return {"state": "ok", "backups": backup_history(out)}
        if operation == "prune-backups":
            prune_backups(out, keep)
            return {"state": "ok"}
        if operation == "remove":
            if not (out / "graph.json").is_file():
                return {"state": "missing"}
            backup_index(out, remove=True)
            prune_backups(out, keep)
            return {"state": "removed"}
        if operation == "restore":
            restore_index(out, (data or {}).get("id"), root=root, keep=keep)
            return {"state": "restored"}
        if operation == "save-scope":
            scope_file = out / "scope.json"
            scope = json.loads(scope_file.read_text(encoding="utf-8")) if scope_file.is_file() else {}
            paths = scope_paths(root, data["include_roots"])
        else:
            scope, paths = read_scope(root, out, require_existing=operation != "scope")
        if operation in ("scope", "save-scope"):
            if operation == "save-scope":
                patterns = data["exclude"]
                if not isinstance(patterns, list) or not all(isinstance(item, str) for item in patterns):
                    raise ValueError("invalid scan exclusions")
                try:
                    previous_paths = scope_paths(root, scope.get("include_roots", ["."]), require_existing=False)
                except (ValueError, TypeError):
                    previous_paths = []
                if paths != previous_paths or patterns != scope.get("exclude", []):
                    scope.update(include_roots=paths, exclude=patterns)
                    with tempfile.TemporaryDirectory(dir=out) as temp:
                        candidate = Path(temp) / "scope.json"
                        candidate.write_text(json.dumps(scope, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
                        (out / ".scope_changed").touch()
                        os.replace(candidate, out / "scope.json")
            scans = scan(root, out, paths, scope)
            files = {f for item in scans for names in item["files"].values() for f in names}
            return {"state": "ok", "include_roots": paths, "exclude": scope.get("exclude", []),
                    "count": len(files), "preview": sorted(str(Path(f).relative_to(root)) for f in files)[:200]}
        if operation == "document-queue":
            if not (out / "graph.json").is_file():
                return {"state": "missing"}
            repo = repository_for_scope(root, paths)
            if repo is None:
                return {"state": "git-required"}
            head = git(repo, "rev-parse", "HEAD").decode().strip()
            tracked = tracked_files(repo, head)
            deep_roots = scope.get("deep_roots", [])
            documents, manifest = pending_documents(scan(root, out, paths, scope), tracked, root, out, deep_roots)
            queue = queue_without_checkpoints(root, out, documents, manifest, deep_roots)
            write_document_state(out, "documents-queue.json", queue)
            return {"state": "ok", "documents": queue["count"]}
        if operation == "update-docs":
            data = data or {}
            selection = data.get("selected_documents")
            if selection is not None and (not isinstance(selection, list) or len(selection) > 2000
                                          or not all(isinstance(file, str) for file in selection)):
                return {"state": "failed", "error": "invalid-document-selection"}
            selected = set(selection) if selection is not None else None
            previous = []
            if selected is not None:
                old_attempt = out / "documents-attempt.json"
                if old_attempt.is_file() and not old_attempt.is_symlink() and old_attempt.stat().st_size <= 8_000_000:
                    try:
                        entries = json.loads(old_attempt.read_text()).get("failed_files", [])
                        if isinstance(entries, list):
                            previous = [row for row in entries if isinstance(row, dict)
                                        and isinstance(row.get("path"), str) and isinstance(row.get("reasons"), list)]
                    except (OSError, ValueError, AttributeError):
                        pass
            attempt = {"started": datetime.now(timezone.utc).isoformat(), "state": "scanning"}
            try:
                if selected is None:
                    write_document_state(out, "documents-attempt.json", attempt)
                result = update_index(root, out, operation, scope, paths, keep, attempt, progress,
                                      deep_only=bool(data.get("deep_only")), selected_documents=selected)
                attempt["state"] = result["state"]
                return {**result, **{key: attempt[key] for key in ("reason", "indexed", "removed", "failed_chunks", "http_status", "missing_provider_fields", "processed", "reused")
                                     if key in attempt}}
            except Cancelled:
                attempt["state"] = "cancelled"
                raise
            except Exception:
                attempt.update(state="failed", reason="local-error")
                raise
            finally:
                if attempt["state"] != "selection-empty":
                    finish_selected_attempt(out, attempt, previous, selected)
        return update_index(root, out, "recluster" if operation == "label-report" else operation,
                            scope, paths, keep, progress=progress, label_report=operation == "label-report")


def cancel(*_):
    raise Cancelled()


def log_operation(out, operation, result, data=None):
    if not out.is_dir() or operation not in {
        "save-scope", "update-code", "update-docs", "test-provider",
        "initialize", "rebuild", "remove", "restore", "recluster", "label-report", "setup-project",
    }:
        return
    try:
        log = out / "ide-update.log"
        if log.is_symlink():
            return
        fd = os.open(log, os.O_WRONLY | os.O_CREAT | os.O_APPEND | getattr(os, "O_NOFOLLOW", 0), 0o600)
        with os.fdopen(fd, "a", encoding="utf-8") as handle:
            fields = {"time": datetime.now(timezone.utc).isoformat(), "operation": operation}
            fields.update({key: result[key] for key in ("state", "error", "documents", "layer_warnings", "reason", "indexed", "removed", "failed_chunks", "http_status", "failed_count", "failed_files",
                                                        "groups_named", "groups_total", "label_batches_failed")
                           if key in result})
            if operation == "update-code" and isinstance(data, dict):
                attempt_id = data.get("automatic_id")
                head = data.get("automatic_head")
                if isinstance(attempt_id, str) and re.fullmatch(r"[0-9a-f-]{36}", attempt_id):
                    fields["automatic_id"] = attempt_id
                    if isinstance(head, str) and re.fullmatch(r"[0-9a-f]{40}|[0-9a-f]{64}", head):
                        fields["commit"] = head
            handle.write(json.dumps(fields) + "\n")
    except OSError:
        pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=(*OPERATIONS, "capabilities"))
    parser.add_argument("--keep-backups", type=int, choices=range(1, 101), default=5)
    parser.add_argument("--progress-file", type=Path)
    parser.add_argument("--root", type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, cancel)
    out = None
    data = None

    def report_progress(stage):
        if args.progress_file is not None:
            staged = args.progress_file.with_suffix(".tmp")
            staged.write_text(stage, encoding="ascii")
            os.replace(staged, args.progress_file)

    try:
        if args.operation == "capabilities":
            from importlib.metadata import PackageNotFoundError
            from importlib.util import find_spec
            try:
                engine = version("graphifyy")
            except PackageNotFoundError:
                engine = None
            result = {"state": "ok", "operations": OPERATIONS, "engine": engine,
                      "supported": engine == "0.9.96", "required": "0.9.96",
                      "python": sys.executable, "python_version": sys.version.split()[0],
                      "mcp": find_spec("mcp") is not None,
                      "project_mcp": bool(args.root and args.out and
                          args.out.resolve().is_relative_to(args.root.resolve()) and
                          not (args.out / "mcp-deps").is_symlink() and
                          (args.out / "mcp-deps" / "mcp" / "__init__.py").is_file()),
                      "pip": find_spec("pip") is not None, "openai": find_spec("openai") is not None,
                      "svg": find_spec("matplotlib") is not None}
        else:
            root = args.root.resolve(strict=True)
            destination = args.out.resolve()
            relative = destination.relative_to(root)
            if destination == root or any(part.casefold() == ".git" for part in relative.parts):
                raise ValueError("index must use a dedicated directory")
            out = destination
            os.environ["GRAPHIFY_OUT"] = str(out)
            if args.operation == "update-docs":
                os.environ["GRAPHIFY_NO_INCREMENTAL_CACHE"] = "1"
            data = json.loads(sys.stdin.read() or "null") if args.operation in ("save-scope", "scope-preview", "index-settings", "setup-project", "skill-update", "nodes", "navigate", "export", "restore", "update-code", "update-docs") and not sys.stdin.isatty() else None
            if args.operation not in ("check", "test-provider", "provider-models", "index-settings", "skill-release", "skill-update") and version("graphifyy") != "0.9.96":
                raise ValueError("unsupported Graphify version")
            with open(os.devnull, "w") as sink, redirect_stdout(sink), redirect_stderr(sink):
                result = execute(root, out, args.operation, data, args.keep_backups, progress=report_progress)
    except (Cancelled, KeyboardInterrupt):
        result = {"state": "cancelled"}
    except Exception as error:
        result = {"state": "failed", "error": type(error).__name__}
    if out is not None:
        log_operation(out, args.operation, result, data)
    print(json.dumps({**result, "protocol": 1}, ensure_ascii=True), flush=True)
    return int(result["state"] == "failed")


if __name__ == "__main__":
    raise SystemExit(main())
