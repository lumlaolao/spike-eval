"""jsonl_rows.read_rows: a game log's parsed rows with their line numbers, and the count of rows it could not read."""
import os
import tempfile
import unittest

import sys
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import jsonl_rows

CUT = '{"t":"decision","turn":3,"cho'      # a game killed mid-write ends in a half row


class JsonlRowsTest(unittest.TestCase):
    def read(self, text):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            with open(p, "w") as f:
                f.write(text)
            return jsonl_rows.read_rows(p)

    def test_a_cut_last_row_is_counted_and_the_rest_kept_in_order(self):
        rows, bad = self.read('{"t":"game"}\n\n[1, 2]\n{"t":"decision"}\n' + CUT)
        self.assertEqual(rows, [(1, {"t": "game"}), (3, [1, 2]), (4, {"t": "decision"})])
        self.assertEqual(bad, 1)

    def test_a_clean_log_with_blank_lines_has_no_unreadable_row(self):
        rows, bad = self.read('{"t":"game"}\n\n   \n{"t":"decision"}\n')
        self.assertEqual([n for n, _ in rows], [1, 4])
        self.assertEqual(bad, 0)


if __name__ == "__main__":
    unittest.main()
