import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import skill_release


class SkillReleaseTest(unittest.TestCase):
    def test_checks_version_and_downloads_only_when_requested(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            (out / "AGENT_RULES.md").touch()

            def response(url):
                if url == skill_release.RELEASES:
                    return json.dumps({"tag_name": "v0.9.124"}).encode()
                return b"---\nname: graphify\n---\n# Skill\n" if url.endswith("skill-agents.md") else b"# Reference"

            with patch.object(skill_release, "fetch", side_effect=response) as fetch:
                self.assertTrue(skill_release.check_release(out)["available"])
                self.assertEqual(fetch.call_count, 1)
                self.assertIsNone(skill_release.installed_release(out))
                skill_release.download_release(out, "v0.9.124")
                self.assertEqual(skill_release.installed_release(out), "v0.9.124")
                self.assertFalse(skill_release.check_release(out)["available"])

    def test_invalid_tag_never_reaches_network(self):
        with tempfile.TemporaryDirectory() as directory:
            with patch.object(skill_release, "fetch") as fetch, self.assertRaises(ValueError):
                skill_release.download_release(Path(directory), "../other")
            fetch.assert_not_called()
