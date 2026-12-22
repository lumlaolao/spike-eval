#!/usr/bin/env python3
"""Tests for eval/rl/export.py.

    python3 eval/tests/test_export.py
"""
import contextlib
import io
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eval"))
import evalpath  # noqa: E402,F401
import eval_only  # noqa: E402
import export  # noqa: E402


TOOLS = [{"type": "function", "function": {"name": n, "parameters": {"type": "object"}}} for n in ("answer", "set_plan")]


class ExportTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="test-export-"))
        self.addCleanup(shutil.rmtree, self.root, True)
        patch = mock.patch.object(eval_only, "episode_reasons", side_effect=lambda e: ["held"] if e["puzzle_id"] == "held" else [])
        patch.start()
        self.addCleanup(patch.stop)
        self.src = self.root / "r.jsonl"
        lines = []
        for puzzle, i, reward, valid in (("p", 0, 1.0, True), ("p", 1, 0.0, True), ("p", 2, 1.0, False), ("held", 0, 1.0, True),
                                         ("q", 0, 1.0, True)):
            eid = "%s#%d" % (puzzle, i)
            for step in (1, 2):
                lines.append({"type": "step", "episode_id": eid, "step": step, "accepted": step == 1,
                              "messages": [{"role": "user", "content": eid}], "args": {"option": step}})
            lines.append({"type": "episode", "episode_id": eid, "group": puzzle, "puzzle_id": puzzle, "reward": reward,
                          "valid": valid, "n_steps": 2, "guard": 3, "info": {}, "tools": TOOLS})
        self.src.write_text("".join(json.dumps(x) + "\n" for x in lines))

    def export(self, *argv):
        out = self.root / "o.jsonl"
        with contextlib.redirect_stdout(io.StringIO()):
            rc = export.main([argv[0], str(self.src), "--out", str(out)] + list(argv[1:]))
        return rc, [json.loads(x) for x in out.read_text().splitlines()]

    def test_sft_holds_the_accepted_decisions_of_solved_trainable_episodes_with_their_tool(self):
        rc, rows = self.export("sft")
        self.assertEqual((rc, [r["messages"][0]["content"] for r in rows]), (0, ["p#0", "q#0"]))
        self.assertEqual(sorted(rows[0]), ["messages", "tools"])
        self.assertEqual(rows[0]["tools"], TOOLS)
        self.assertEqual(rows[0]["messages"][-1]["tool_calls"][0]["function"]["arguments"], {"option": 1})
        self.assertNotIn("content", rows[0]["messages"][-1])
        _, rows = self.export("sft", "--string-arguments")
        self.assertEqual(rows[0]["messages"][-1]["tool_calls"][0]["function"]["arguments"], '{"option": 1}')

    def test_rl_holds_the_failed_episodes_too_with_their_own_reward(self):
        _, rows = self.export("rl")
        self.assertEqual([(r["episode_id"], r["reward"], round(r["advantage"])) for r in rows],
                         [("p#0", 1.0, 1), ("p#1", 0.0, -1), ("q#0", 1.0, 0)])

    def test_validation_takes_whole_puzzles(self):
        with mock.patch.object(export, "in_val", side_effect=lambda n, f: n == "q"):
            _, rows = self.export("sft", "--val", "0.5")
        self.assertEqual([r["messages"][0]["content"] for r in rows], ["p#0"])
        self.assertEqual(len((self.root / "o.val.jsonl").read_text().splitlines()), 1)
        self.assertEqual(sum(export.in_val(i, 0.1) for i in range(2000)) // 100, 2)


if __name__ == "__main__":
    unittest.main()
