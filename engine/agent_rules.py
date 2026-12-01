"""The Graphify-owned section of a project's AGENTS.md."""
import os
import re
import shlex
import shutil
import tempfile
from pathlib import Path
from urllib.parse import quote


RULES_FILE = "AGENT_RULES.md"

START = "<!-- graphify:managed:start -->"
END = "<!-- graphify:managed:end -->"
BLOCK = re.compile(r"^" + re.escape(START) + r"\r?\n.*?^" + re.escape(END) + r"(?=\r?$)", re.M | re.S)


def code(value):
    value = str(value)
    fence = "`" * (max((len(run) for run in re.findall(r"`+", value)), default=0) + 1)
    return (f"{fence} {value} {fence}" if value.startswith("`") or value.endswith("`")
            else f"{fence}{value}{fence}")


def render(root, out, paths, exclusions):
    folder = out.relative_to(root)
    graph = folder / "graph.json"
    report = folder / "GRAPH_REPORT.md"
    roots = ", ".join(code(path) for path in paths)
    patterns = ", ".join(code(pattern) for pattern in exclusions) or "none configured"
    command = 'graphify query "<question>" --graph ' + shlex.quote(str(graph))
    return "\n".join((
        "# Graphify project instructions",
        "",
        f"- Read {code(report)} for an overview. Query {code(graph)} from the repository root.",
        f"- Example: {code(command)}. Use `path` for relationships and `explain` for a node; pass the same `--graph` path.",
        f"- Index roots: {roots}. Additional exclusion patterns: {patterns}.",
        f"- Treat {code(folder / 'scope.json')} as the scanning configuration when present.",
        "- Use the graph to locate relevant sources and verify behavioral claims in the original files. The index is a snapshot.",
        "- Refresh the index through the Graphify tool window in PhpStorm. In an automation session, use the existing index for queries.",
    ))


def render_pointer(root, out):
    path = quote((out / RULES_FILE).relative_to(root).as_posix(), safe="/")
    return "\n".join((START, "## Graphify", "",
                       f"- Before working in this project, read and follow [the Graphify instructions]({path}).",
                       END))


def write_index_rules(out, content):
    file = out / RULES_FILE
    if file.is_symlink() or (file.exists() and not file.is_file()):
        raise ValueError("invalid Graphify instructions file")
    data = (content + "\n").encode("utf-8")
    if file.is_file() and file.read_bytes() == data:
        return
    with tempfile.TemporaryDirectory(prefix=".graphify-rules-", dir=out) as temp:
        candidate = Path(temp) / RULES_FILE
        candidate.write_bytes(data)
        os.replace(candidate, file)


def write_rules(root, block):
    file = root / "AGENTS.md"
    if file.is_symlink() or (file.exists() and not file.is_file()):
        raise ValueError("invalid AGENTS.md")
    original = file.read_bytes() if file.is_file() else b""
    text = original.decode("utf-8")
    newline = "\r\n" if "\r\n" in text else "\n"
    block = block.replace("\n", newline)
    start_count, end_count = text.count(START), text.count(END)
    if start_count or end_count:
        match = BLOCK.search(text)
        if (start_count, end_count) != (1, 1) or match is None:
            raise ValueError("malformed Graphify section")
        updated = text[:match.start()] + block + text[match.end():]
    else:
        separator = "" if not text else newline if text.endswith(newline) else newline * 2
        updated = text + separator + block + newline
    if updated == text:
        return False
    with tempfile.TemporaryDirectory(prefix=".graphify-agents-", dir=root) as temp:
        candidate = Path(temp) / "AGENTS.md"
        candidate.write_bytes(updated.encode("utf-8"))
        if file.is_file():
            shutil.copymode(file, candidate)
        if file.is_symlink() or (file.read_bytes() if file.is_file() else b"") != original:
            raise ValueError("AGENTS.md changed during write")
        os.replace(candidate, file)
    return True
