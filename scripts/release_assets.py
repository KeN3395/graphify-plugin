"""Generate PhpStorm's update feed and checksum from the built plugin."""
import argparse
import hashlib
from io import BytesIO
from pathlib import Path
from xml.etree import ElementTree as ET
from zipfile import ZipFile


def read_descriptor(archive_path):
    descriptors = []
    with ZipFile(archive_path) as archive:
        for name in archive.namelist():
            if not name.endswith(".jar"):
                continue
            with ZipFile(BytesIO(archive.read(name))) as jar:
                if "META-INF/plugin.xml" in jar.namelist():
                    descriptors.append(ET.fromstring(jar.read("META-INF/plugin.xml")))
    if len(descriptors) != 1:
        raise ValueError(f"Expected one plugin descriptor, found {len(descriptors)}")
    return descriptors[0]


def write_assets(archive, tag, repository_url):
    descriptor = read_descriptor(archive)
    plugin_id = descriptor.findtext("id")
    version = descriptor.findtext("version")
    compatibility = descriptor.find("idea-version")
    if not plugin_id or not version or compatibility is None:
        raise ValueError("Plugin descriptor is missing ID, version or IDE compatibility")
    if tag != f"v{version}" or archive.name != f"graphify-plugin-{version}.zip":
        raise ValueError(f"Archive and tag must match plugin descriptor version {version}")

    description = (descriptor.findtext("description") or "").strip()
    notes = (descriptor.findtext("change-notes") or "").strip()
    heading = f"<h3>{version}</h3>"
    if not description or not notes.startswith(heading) or not notes[len(heading):].strip():
        raise ValueError(f"Add a description and change notes headed by {heading} to plugin.xml")

    root = ET.Element("plugins")
    plugin = ET.SubElement(root, "plugin", {
        "id": plugin_id,
        "url": f"{repository_url.rstrip('/')}/releases/download/{tag}/{archive.name}",
        "version": version,
    })
    ET.SubElement(plugin, "idea-version", compatibility.attrib)
    ET.SubElement(plugin, "name").text = descriptor.findtext("name")
    ET.SubElement(plugin, "description").text = description
    ET.SubElement(plugin, "change-notes").text = notes
    ET.indent(root)
    ET.ElementTree(root).write(archive.with_name("updatePlugins.xml"), encoding="utf-8", xml_declaration=True)
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    archive.with_name("SHA256SUMS").write_text(f"{digest}  {archive.name}\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("tag")
    parser.add_argument("repository_url")
    args = parser.parse_args()
    write_assets(args.archive, args.tag, args.repository_url)
