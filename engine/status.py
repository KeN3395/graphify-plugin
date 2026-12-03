"""Read the state of a Git-backed Graphify index without changing it."""
import argparse
import json
import os
from pathlib import Path
import subprocess


def git(root, *args):
    return subprocess.run(
        ["git", "-c", "core.fsmonitor=false", "--no-optional-locks", *args], cwd=root, capture_output=True,
        check=True, timeout=15, env={**{k: v for k, v in os.environ.items() if not k.startswith("OPENAI_")},
                                "GIT_NO_LAZY_FETCH": "1"},
    ).stdout


def scope_exclusions(scope):
    entries = scope.get("exclude", [])
    patterns = [entry for entry in entries if not entry.startswith(("@file:", "@dir:"))]
    files = {Path(entry.removeprefix("@file:")) for entry in entries if entry.startswith("@file:")}
    directories = {Path(entry.removeprefix("@dir:")) for entry in entries if entry.startswith("@dir:")}
    return patterns, files, directories


def explicitly_excluded(path, files, directories):
    return path in files or any(path.is_relative_to(directory) for directory in directories)


def visible_changes(root, paths, scope, raw):
    patterns, files, directories = scope_exclusions(scope)
    names = [root / path for name in raw.split(b"\0") if name and name != b"AGENTS.md"
             if not explicitly_excluded(path := Path(os.fsdecode(name)), files, directories)]
    if not names:
        return False
    try:
        from graphify.detect import ignored_predicate
    except ImportError:
        return bool(names)
    for entry in paths:
        scan_root = root / entry
        relevant = [path for path in names if path.is_relative_to(scan_root)]
        if relevant:
            ignored = ignored_predicate(scan_root, extra_excludes=patterns)
            if any(not ignored(path) for path in relevant):
                return True
    return False


def repository_for_scope(root, paths):
    def top(directory):
        try:
            result = Path(os.fsdecode(git(directory, "rev-parse", "--show-toplevel")).rstrip("\r\n")).resolve()
            return result if result.is_relative_to(root) else None
        except subprocess.CalledProcessError:
            return None

    if top(root) == root:
        return root
    repositories = {top(root / path) for path in paths}
    return next(iter(repositories)) if len(repositories) == 1 and None not in repositories else None


def scoped_diff(root, repo, paths, *revisions):
    pathspec = [":(literal)" + (root / path).relative_to(repo).as_posix() for path in paths]
    raw = git(repo, "diff", "--no-renames", "--name-only", "-z", *revisions, "--", *pathspec)
    if repo == root:
        return raw
    prefix = os.fsencode(repo.relative_to(root).as_posix()) + b"/"
    return b"\0".join(prefix + name for name in raw.split(b"\0") if name)


def working_changes(root, paths, scope, repo=None):
    repo = repo or repository_for_scope(root, paths)
    return any(visible_changes(root, paths, scope, scoped_diff(root, repo, paths, *extra))
               for extra in ((), ("--cached",)))


def check(root, out):
    root = root.resolve(strict=True)
    out = out.resolve()
    out.relative_to(root)
    artifact = out / "graph.json"
    state = {"protocol": 1, "state": "missing", "documents_pending": False,
             "scoped_commit_changes": False}
    if artifact.is_symlink():
        raise ValueError("symlinked graph")
    if not artifact.is_file():
        return state

    scope_path = out / "scope.json"
    if scope_path.is_symlink():
        raise ValueError("invalid scope file")
    scope = json.loads(scope_path.read_text(encoding="utf-8")) if scope_path.is_file() else {"include_roots": ["."]}
    paths = [
        str((root / entry).resolve().relative_to(root))
        for entry in scope["include_roots"]
    ]
    if not paths:
        raise ValueError("empty scan scope")
    graph = json.loads(artifact.read_text(encoding="utf-8"))
    if not isinstance(graph["nodes"], list) or not isinstance(graph["links"], list):
        raise ValueError("invalid graph")
    indexed = graph["built_at_commit"]
    repo = repository_for_scope(root, paths)
    if repo is None:
        return {**state, "state": "git-required"}
    head = git(repo, "rev-parse", "--verify", "HEAD").decode().strip()
    if not isinstance(indexed, str) or len(indexed) not in (40, 64) or any(
        digit not in "0123456789abcdef" for digit in indexed
    ):
        raise ValueError("invalid index commit")
    dirty = working_changes(root, paths, scope, repo)
    try:
        git(repo, "cat-file", "-e", indexed + "^{commit}")
    except subprocess.CalledProcessError:
        return {**state, "state": "reindex", "reason": "missing-commit", "indexed_commit": indexed, "head": head,
                "nodes": len(graph["nodes"]), "links": len(graph["links"])}
    changed = indexed != head and visible_changes(root, paths, scope, scoped_diff(root, repo, paths, indexed, head))
    pending = (out / "needs_update").is_file()
    scope_changed = (out / ".scope_changed").exists()
    if scope_changed and not dirty:
        state["reason"] = "scope-changed"
    state.update(
        state="dirty" if dirty else "reindex" if scope_changed
        else "stale" if changed or pending else "current",
        indexed_commit=indexed, head=head, documents_pending=pending,
        scoped_commit_changes=changed, nodes=len(graph["nodes"]), links=len(graph["links"]),
    )
    return state


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=("capabilities", "check"))
    parser.add_argument("--root", type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    if args.operation == "capabilities":
        print(json.dumps({"protocol": 1, "operations": ["check"]}))
        return 0
    if args.root is None or args.out is None:
        parser.error("check requires --root and --out")
    try:
        state = check(args.root, args.out)
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        state = {"protocol": 1, "state": "failed", "error": type(error).__name__}
    print(json.dumps(state))
    return int(state["state"] == "failed")


if __name__ == "__main__":
    raise SystemExit(main())
