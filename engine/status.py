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
    head = git(root, "rev-parse", "--verify", "HEAD").decode().strip()
    if not isinstance(indexed, str) or len(indexed) not in (40, 64) or any(
        digit not in "0123456789abcdef" for digit in indexed
    ):
        raise ValueError("invalid index commit")
    pathspec = ["--", *[":(literal)" + path for path in paths]]
    dirty = bool(git(root, "status", "--porcelain=v1", "-z", "--untracked-files=no", *pathspec))
    try:
        git(root, "cat-file", "-e", indexed + "^{commit}")
    except subprocess.CalledProcessError:
        return {**state, "state": "reindex", "indexed_commit": indexed, "head": head,
                "nodes": len(graph["nodes"]), "links": len(graph["links"])}
    changed = indexed != head and bool(git(root, "diff", "--name-only", "-z", indexed, head, *pathspec))
    pending = (out / "needs_update").is_file()
    state.update(
        state="dirty" if dirty else "reindex" if (out / ".scope_changed").exists()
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
