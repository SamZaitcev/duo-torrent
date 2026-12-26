import subprocess
import unittest
from unittest.mock import patch

from release_version import plan, version


def gradle(name, code):
    return f"versionName '{name}'\nversionCode {code}\n"


class ReleaseTest(unittest.TestCase):
    def check_plan(self, tag="v0.4.1", code=9, ref="refs/heads/main", event="push", older=True):
        def fake_git(command, *args):
            if command == "rev-parse":
                return "new" if args == ("HEAD",) else "old"
            if command == "merge-base":
                return ""
            if command == "tag":
                return "v0.4.0" if older else ""
            if command == "rev-list":
                return "old"
            if command == "show":
                return gradle("0.4.0", 8)
            self.fail(command)

        with patch("release_version.git", fake_git), patch("release_version.Path.read_text",
                                                           return_value=gradle(tag[1:], code)):
            return plan(ref, event)

    def test_initial_and_increasing(self):
        self.assertEqual(self.check_plan("v0.4.0", 8, older=False)["publish"], "true")
        self.assertEqual(self.check_plan()["tag"], "v0.4.1")
        self.assertEqual(self.check_plan(ref="refs/tags/v0.4.1")["code"], "9")
        self.assertGreater(version("v0.10.0"), version("v0.9.9"))

    def test_do_not_republish(self):
        self.assertEqual(self.check_plan("v0.4.0", 8), {"publish": "false"})
        retry = self.check_plan("v0.4.0", 8, event="workflow_dispatch")
        self.assertEqual(retry["commit"], "old")
        with self.assertRaises(ValueError):
            self.check_plan("v0.4.0", 9, event="workflow_dispatch")

    def test_mismatch_and_regression(self):
        for kwargs in ({"ref": "refs/tags/v0.5.0"}, {"ref": "refs/heads/dev"},
                       {"code": 8}, {"tag": "v0.3.9"}, {"tag": "v0.4.01"}, {"tag": "v0.4.1-rc1"}):
            with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                self.check_plan(**kwargs)

    def test_unrelated_history(self):
        with patch("release_version.git", side_effect=["other", subprocess.CalledProcessError(1, "git")]), \
                patch("release_version.Path.read_text", return_value=gradle("0.4.0", 8)), \
                self.assertRaises(subprocess.CalledProcessError):
            plan("refs/tags/v0.4.0", "push")


if __name__ == "__main__":
    unittest.main()
