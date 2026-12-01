import tempfile
import unittest
from pathlib import Path

from agent_rules import START, END, install_skill, render, render_pointer, write_index_rules, write_rules


class AgentRulesTest(unittest.TestCase):
    def test_append_replace_keeps_project_rules_and_is_idempotent(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            file = root / "AGENTS.md"
            file.write_bytes(b"# Project\r\nExisting rules.\r\n")
            self.assertTrue(write_rules(root, render_pointer(root, root / ".agents/graphify")))
            first = file.read_bytes()
            self.assertTrue(first.startswith(b"# Project\r\nExisting rules.\r\n"))
            self.assertTrue(write_rules(root, render_pointer(root, root / "updated index")))
            updated = file.read_text()
            self.assertEqual(updated.count(START), 1)
            self.assertEqual(updated.count(END), 1)
            self.assertIn("updated%20index/AGENT_RULES.md", updated)
            self.assertIn("Existing rules.", updated)
            self.assertFalse(write_rules(root, render_pointer(root, root / "updated index")))

    def test_malformed_block_is_left_untouched(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            file = root / "AGENTS.md"
            file.write_text(START + "\n")
            with self.assertRaises(ValueError):
                write_rules(root, "new")
            self.assertEqual(file.read_text(), START + "\n")

    def test_creates_agents_file_in_empty_project(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            block = render_pointer(root, root / ".agents/graphify")
            self.assertTrue(write_rules(root, block))
            self.assertEqual((root / "AGENTS.md").read_text(), block + "\n")

    def test_details_stay_next_to_index(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            out = root / ".agents" / "graphify"
            out.mkdir(parents=True)
            write_index_rules(out, render(root, out, ["src", "docs"], ["*.png"]))
            write_rules(root, render_pointer(root, out))
            self.assertIn("Index roots: `src`, `docs`", (out / "AGENT_RULES.md").read_text())
            self.assertIn("AGENT_RULES.md", (root / "AGENTS.md").read_text())
            self.assertNotIn("*.png", (root / "AGENTS.md").read_text())

    def test_installs_project_skill_and_updates_managed_link(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            skill = root / ".agents/skills/graphify/SKILL.md"
            self.assertEqual(install_skill(root, root / ".agents/graphify"), "installed")
            self.assertIn("../../graphify/AGENT_RULES.md", skill.read_text())
            self.assertEqual(install_skill(root, root / "index with spaces"), "updated")
            self.assertIn("../../../index%20with%20spaces/AGENT_RULES.md", skill.read_text())
            self.assertEqual(install_skill(root, root / "index with spaces"), "current")

    def test_existing_custom_skill_is_preserved(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            skill = root / ".agents/skills/graphify/SKILL.md"
            skill.parent.mkdir(parents=True)
            skill.write_text("Existing skill")
            self.assertEqual(install_skill(root, root / ".agents/graphify"), "existing")
            self.assertEqual(skill.read_text(), "Existing skill")

    def test_regeneration_links_optional_project_rules(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            out = root / ".agents" / "graphify"
            out.mkdir(parents=True)
            rules = out / "PROJECT_RULES.md"
            rules.write_text("Keep soo-deep metadata.")
            guide = render(root, out, ["src"], [])
            self.assertIn("(PROJECT_RULES.md)", guide)
            write_index_rules(out, guide)
            self.assertEqual(rules.read_text(), "Keep soo-deep metadata.")
