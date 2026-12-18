"""docs/harness/INDEX.md lists every document under docs/harness/, so none is read as current by mistake."""
import os
import re
import unittest
import sys
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)

DOCS = os.path.join(str(evalpath.REPO), "docs", "harness")


class DocsIndexTest(unittest.TestCase):
    def test_every_document_is_listed(self):
        index = open(os.path.join(DOCS, "INDEX.md"), encoding="utf-8").read()
        listed = set(re.findall(r"[\w/.-]+\.(?:md|tsv)", index))
        here = {f for f in os.listdir(DOCS) if f.endswith((".md", ".tsv"))}
        here |= {"history/" + f for f in os.listdir(os.path.join(DOCS, "history")) if f.endswith(".md")}
        self.assertEqual(sorted(here - listed), [], "add these to docs/harness/INDEX.md (current or historical)")

    def test_every_listed_document_exists(self):
        index = open(os.path.join(DOCS, "INDEX.md"), encoding="utf-8").read()
        listed = set(re.findall(r"[\w/.-]+\.(?:md|tsv)", index))
        gone = sorted(f for f in listed if not os.path.isfile(os.path.join(DOCS, f)))
        self.assertEqual(gone, [], "INDEX.md names documents that are not there (moved to history/?)")

    def test_the_agent_entry_points_exist(self):
        root = os.path.dirname(os.path.dirname(DOCS))
        for path in ("CLAUDE.md", ".claude/rules/forge-overlay.md", ".claude/rules/eval.md", ".claude/rules/seat-prompts.md"):
            self.assertTrue(os.path.isfile(os.path.join(root, path)), path)
            if path.startswith(".claude/rules/"):   # read into the context of every task that touches its paths
                self.assertLessEqual(sum(1 for _ in open(os.path.join(root, path), encoding="utf-8")), 40, path)
        self.assertLessEqual(sum(1 for _ in open(os.path.join(root, "CLAUDE.md"), encoding="utf-8")), 60,
                             "CLAUDE.md is loaded into every session: keep it under 60 lines (owner, 2026-12-18)")


if __name__ == "__main__":
    unittest.main()
