"""The Graphify-owned section of a project's AGENTS.md."""
import os
import re
import shlex
import shutil
import tempfile
from pathlib import Path
from urllib.parse import quote


RULES_FILE = "AGENT_RULES.md"
PROJECT_RULES_FILE = "PROJECT_RULES.md"
SKILL_MARKER = "<!-- graphify-plugin:project-skill -->"

START = "<!-- graphify:managed:start -->"
END = "<!-- graphify:managed:end -->"
BLOCK = re.compile(r"^" + re.escape(START) + r"\r?\n.*?^" + re.escape(END) + r"(?=\r?$)", re.M | re.S)


def code(value):
    value = str(value)
    fence = "`" * (max((len(run) for run in re.findall(r"`+", value)), default=0) + 1)
    return (f"{fence} {value} {fence}" if value.startswith("`") or value.endswith("`")
            else f"{fence}{value}{fence}")


def render(root, out, paths, exclusions, python=None):
    folder = out.relative_to(root)
    graph = folder / "graph.json"
    report = folder / "GRAPH_REPORT.md"
    roots = ", ".join(code(path) for path in paths)
    patterns = ", ".join(code(pattern) for pattern in exclusions) or "none configured"
    cli = shlex.quote(python) + " -m graphify" if python else "graphify"
    command = cli + ' query "<question>" --graph ' + shlex.quote(str(graph))
    from skill_release import installed_release
    release = installed_release(out)
    upstream = (f"- Optional upstream reference: [Graphify {release}](upstream-skill/{release}/SKILL.md). "
                "Use its query guidance with the paths above and check command availability in the installed engine."
                if release else None)
    local_rules = out / PROJECT_RULES_FILE
    local_reference = ("- Follow [the project-specific Graphify rules](PROJECT_RULES.md) before applying "
                       "upstream workflows." if local_rules.is_file() and not local_rules.is_symlink() else None)
    return "\n".join(line for line in (
        "# Graphify project instructions",
        "",
        f"- Read {code(report)} for an overview. Query {code(graph)} from the repository root.",
        f"- Example: {code(command)}. Use `path` for relationships and `explain` for a node; pass the same `--graph` path.",
        f"- Index roots: {roots}. Additional exclusion patterns: {patterns}.",
        f"- Treat {code(folder / 'scope.json')} as the scanning configuration when present.",
        "- Use the graph to locate relevant sources and verify behavioral claims in the original files. The index is a snapshot.",
        "- Refresh the index through the Graphify tool window in PhpStorm. In an automation session, use the existing index for queries.",
        local_reference,
        upstream,
    ) if line is not None)


def render_pointer(root, out):
    path = quote((out / RULES_FILE).relative_to(root).as_posix(), safe="/")
    return "\n".join((START, "## Graphify", "",
                       f"- Before working in this project, read and follow [the Graphify instructions]({path}).",
                       END))


def install_skill(root, out):
    folder = root / ".agents" / "skills" / "graphify"
    if any(path.is_symlink() for path in (root / ".agents", folder.parent, folder)):
        return "existing"
    file = folder / "SKILL.md"
    if file.is_symlink() or (file.exists() and not file.is_file()):
        return "existing"
    current = file.read_text(encoding="utf-8") if file.is_file() else ""
    if file.exists() and SKILL_MARKER not in current.splitlines():
        return "existing"
    from skill_release import installed_release

    relative = quote(Path(os.path.relpath(out / RULES_FILE, folder)).as_posix(), safe="/")
    release = installed_release(out)
    template = Path(__file__).with_name("graphify_skill.md").read_text(encoding="utf-8")
    content = template.replace("@RULES_LINK@", relative)
    folder.mkdir(parents=True, exist_ok=True)
    if release:
        source = out / "upstream-skill" / release
        upstream = (source / "SKILL.md").read_text(encoding="utf-8")
        frontmatter_end = upstream.index("\n---\n", len("---\n")) + len("\n---\n")
        reference_dir = f"upstream-{release}"
        target_refs = folder / reference_dir
        if target_refs.is_symlink():
            raise ValueError("invalid project skill references")
        if not target_refs.exists():
            with tempfile.TemporaryDirectory(prefix=".graphify-reference-", dir=folder) as temp:
                package = Path(temp) / reference_dir
                shutil.copytree(source / "references", package / "references")
                os.replace(package, target_refs)
        project_workflow = content.split(SKILL_MARKER, 1)[1].strip()
        content = upstream[:frontmatter_end] + "\n" + SKILL_MARKER + "\n\n"
        content += f"Upstream release: {release}. The project workflow below takes precedence.\n\n"
        content += project_workflow + "\n\n# Upstream reference\n\n"
        content += upstream[frontmatter_end:].replace("references/", f"{reference_dir}/references/")
    if content == current:
        return "current"
    with tempfile.TemporaryDirectory(prefix=".graphify-skill-", dir=folder) as temp:
        target = Path(temp) / "SKILL.md"
        target.write_text(content, encoding="utf-8")
        os.replace(target, file)
    return "updated" if current else "installed"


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
