"""docs/harness/MODEL-LIMITS.md states the limits the code has: the memory_read page in its table is
ContextMemory.PAGE_CHARS (the review of the landing found the page still documented at 20000 after the code
went to 4000)."""
import os
import re
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402  (every eval script folder on sys.path)

REPO = evalpath.REPO
DOC = REPO / "docs/harness/MODEL-LIMITS.md"
MEMORY = REPO / "forge-overlay/forge-gui-desktop/src/main/java/forge/spike/ContextMemory.java"


class ModelLimitsDocTest(unittest.TestCase):
    def test_the_documented_read_page_is_the_code_constant(self):
        code = int(re.search(r"static final int PAGE_CHARS = (\d+);", MEMORY.read_text(encoding="utf-8")).group(1))
        rows = [l for l in DOC.read_text(encoding="utf-8").splitlines() if l.startswith("| `memory_read` page")]
        self.assertEqual(len(rows), 1, rows)
        value = rows[0].rstrip(" |").rsplit("|", 1)[1].strip()
        self.assertEqual(value, str(code), "the memory_read row's value column says %r; the code has %d" % (value, code))


if __name__ == "__main__":
    unittest.main()
