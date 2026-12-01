"""Read public Graphify releases and install the optional upstream skill reference."""
import json
import os
import re
import tempfile
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

RELEASES = "https://api.github.com/repos/Graphify-Labs/graphify/releases/latest"
RAW = "https://raw.githubusercontent.com/Graphify-Labs/graphify"
REFERENCES = ("add-watch", "exports", "extraction-spec", "github-and-merge",
              "hooks", "query", "transcribe", "update")
BUNDLED_BASELINE = "v0.9.96"
TAG = re.compile(r"v(\d+)\.(\d+)\.(\d+)")


def version(tag):
    match = TAG.fullmatch(tag)
    if not match:
        raise ValueError("unsupported release tag")
    return tuple(map(int, match.groups()))


def fetch(url, limit=500_000):
    request = Request(url, headers={"User-Agent": "Graphify-PhpStorm"})
    with urlopen(request, timeout=15) as response:
        data = response.read(limit + 1)
    if len(data) > limit:
        raise ValueError("release response too large")
    return data


def installed_release(out):
    marker = out / "upstream-skill" / "release.txt"
    if not marker.is_file() or marker.is_symlink() or marker.parent.is_symlink():
        return None
    tag = marker.read_text(encoding="utf-8").strip()
    if TAG.fullmatch(tag) and (marker.parent / tag / "SKILL.md").is_file():
        return tag
    return None


def check_release(out):
    if not (out / "AGENT_RULES.md").is_file():
        return {"state": "unconfigured"}
    response = json.loads(fetch(RELEASES))
    tag = response["tag_name"]
    installed = installed_release(out) or BUNDLED_BASELINE
    return {"state": "ok", "available": version(tag) > version(installed),
            "release": tag, "installed": installed}


def download_release(out, tag):
    version(tag)
    upstream = out / "upstream-skill"
    if upstream.is_symlink() or (upstream.exists() and not upstream.is_dir()):
        raise ValueError("invalid upstream skill directory")
    upstream.mkdir(exist_ok=True)
    marker = upstream / "release.txt"
    target = upstream / tag
    if marker.is_symlink() or target.is_symlink():
        raise ValueError("invalid upstream skill path")
    if target.exists() and installed_release(out) != tag:
        raise ValueError("release directory already exists")
    if installed_release(out) != tag:
        with tempfile.TemporaryDirectory(prefix=".download-", dir=upstream) as directory:
            stage = Path(directory)
            skill = fetch(f"{RAW}/{tag}/graphify/skill-agents.md").decode("utf-8")
            if not skill.startswith("---\n") or "name: graphify" not in skill.splitlines()[:5]:
                raise ValueError("invalid upstream skill format")
            (stage / "SKILL.md").write_text(skill, encoding="utf-8")
            references = stage / "references"
            references.mkdir()
            for name in REFERENCES:
                url = f"{RAW}/{tag}/graphify/skills/agents/references/{name}.md"
                (references / f"{name}.md").write_bytes(fetch(url))
            os.replace(stage, target)
            with tempfile.NamedTemporaryFile(mode="w", dir=upstream, delete=False, encoding="utf-8") as stream:
                stream.write(tag + "\n")
                path = Path(stream.name)
            try:
                os.replace(path, marker)
            finally:
                path.unlink(missing_ok=True)
    return {"state": "ok", "release": tag}


def release_operation(out, operation, data):
    try:
        if operation == "skill-release":
            return check_release(out)
        return download_release(out, data["release"])
    except HTTPError as error:
        error.close()
        return {"state": "failed", "error": "github-http", "http_status": error.code}
    except (URLError, TimeoutError):
        return {"state": "failed", "error": "github-network"}
    except (OSError, TypeError, ValueError, KeyError):
        return {"state": "failed", "error": "skill-release"}
