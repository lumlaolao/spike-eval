#!/usr/bin/env python3
"""Tests for eval/rl/demos.py: demos read back from a script-arm run's files, the demo policy, the curriculum, and the
rollout command's demo options. No JVM: the run's files are written here, the games are test_mtg_env.py's stub.

    python3 eval/tests/test_demos.py
"""
import contextlib
import io
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eval"))
import evalpath  # noqa: E402,F401
import demos  # noqa: E402
import eval_only  # noqa: E402
import mtg_env  # noqa: E402
import rollout  # noqa: E402
from test_mtg_env import Base, stub_launcher  # noqa: E402

ASK = "Decision %d\n  1) PASS\n  2) Cast Bolt\n  3) Attack\ncall `answer` with `option`. "


def call(i, args):
    return {"t": "context_call", "prompt": ASK % i, "raw_reply": "TOOL CALL answer " + json.dumps(args)}


class ReadTest(Base):
    def run_dir(self, rows, **row):
        out = Path(self.root) / "run"
        out.mkdir(exist_ok=True)
        (out / "game-1-5.jsonl").write_text("".join(json.dumps(r) + "\n" for r in rows))
        row = dict({"status": "solved", "script_played": True, "model_calls": len(rows), "harness_epoch": "e"}, **row)
        (out / "puzzle-results.jsonl").write_text(json.dumps(row) + "\n")
        return out

    def test_a_solved_line_reads_back_as_its_answers_with_the_option_texts(self):
        rows = [call(1, {"option": 2}), {"t": "decision"}, call(2, {"option": 1})]
        d = demos.read_demo("x/p.pzl", self.run_dir(rows, model_calls=2))
        self.assertEqual(d["steps"], [{"args": {"option": 2}, "field": "option", "picked": ["Cast Bolt"]},
                                      {"args": {"option": 1}, "field": "option", "picked": ["PASS"]}])
        self.assertEqual((d["puzzle_id"], d["stamps"]), ("p", {"harness_epoch": "e"}))

    def test_a_line_that_did_not_solve_as_written_is_no_demo(self):
        rows = [call(1, {"option": 2})]
        for bad in ({"status": "failed"}, {"script_played": False}, {"tainted_by_deckout": True}, {"model_calls": 2}):
            with self.assertRaises(demos.DemoError, msg=str(bad)):
                demos.read_demo("p.pzl", self.run_dir(rows, **bad))

    def test_a_request_answered_by_anything_else_is_no_demo(self):
        with self.assertRaisesRegex(demos.DemoError, "one answer call"):
            demos.steps_of([{"t": "context_call", "prompt": ASK % 1, "raw_reply": "CHOICE: 2"}])


class CurriculumTest(unittest.TestCase):
    def test_a_start_moves_back_when_solved_and_closer_when_never(self):
        c = demos.Curriculum(start=2, step=2)
        self.assertEqual(c.from_end("p"), 2)
        self.assertEqual(c.update("p", [1, 0], 5), 4)
        self.assertEqual(c.update("p", [1, 1], 5), 5)      # the whole puzzle: it goes no further back
        self.assertEqual(c.update("p", [0, 1, 0, 0], 5), 5)
        self.assertEqual(c.update("p", [0, 0], 5), 3)
        self.assertEqual(c.update("p", [], 5), 3)          # every episode was invalid: nothing was learned
        self.assertEqual([c.update("p", [0], 5) for _ in range(2)], [1, 1])
        self.assertEqual(c.from_end("q"), 2)


class RolloutTest(Base):
    """`rollout.py --demos`: the stub asks STUB_N questions and solves when every answer is option 2."""
    STEP = {"args": {"option": 2}, "field": "option", "picked": ["Cast Bolt"]}

    def setUp(self):
        super().setUp()
        self.no_guard()
        self.boards = Path(self.root) / "boards"
        self.boards.mkdir()
        self.demos = Path(self.root) / "demos.jsonl"
        with open(self.demos, "w") as f:
            for name in ("a", "b", "c"):
                p = self.boards / (name + ".pzl")
                p.write_text(name)
                f.write(json.dumps({"type": "demo", "puzzle_id": name, "puzzle_sha256": eval_only.puzzle_sha(p),
                                    "steps": [self.STEP] * 4}) + "\n")
        real = mtg_env.MtgEnv
        self.made = []

        def launch(env, out_dir):   # the row names the puzzle's own hash, as the engine's does
            row = {"harness_epoch": self.epoch, "pzl_sha256": eval_only.puzzle_sha(env["PUZZLE"])}
            return stub_launcher(STUB_N=4, STUB_EXTRA=json.dumps(row))(env, out_dir)
        self.epoch = "e1"

        def make(**kw):
            self.made.append(kw)
            return real(launcher=launch, out_root=self.root, step_timeout_s=20, first_timeout_s=20)
        mtg_env.MtgEnv = make
        self.addCleanup(setattr, mtg_env, "MtgEnv", real)

    def rollout(self, *argv):
        out = Path(self.root) / "t.jsonl"
        self.assertEqual(rollout.main(["--puzzle", str(self.boards), "--out", str(out)] + list(argv)), 0)
        return rollout.load_episodes(out)

    def test_demos_play_as_solved_episodes_on_several_environments(self):
        eps = self.rollout("--demos", str(self.demos), "--policy", "demo", "--jobs", "3")
        self.assertEqual(sorted(e["group"] for e in eps), ["a", "b", "c"])
        self.assertEqual([(e["reward"], e["n_steps"]) for e in eps], [(1.0, 4)] * 3)
        self.assertLessEqual(len(self.made), 3)

    def test_one_file_holds_many_puzzles_and_one_build(self):
        """Every puzzle's hash is among its stamps: the second puzzle of a run was refused as another build."""
        self.assertEqual(len(self.rollout("--policy", "first")), 3)
        self.epoch = "e2"
        with contextlib.redirect_stderr(io.StringIO()) as err:
            rc = rollout.main(["--puzzle", str(self.boards), "--out", str(Path(self.root) / "t.jsonl"), "--append"])
        self.assertEqual(rc, 2)
        self.assertIn("refusing to mix builds", err.getvalue())

    def test_a_start_from_the_end_is_its_own_group_and_records_its_prefix(self):
        eps = self.rollout("--demos", str(self.demos), "--policy", "first", "--from-end", "1", "--limit", "1")
        self.assertEqual([(e["group"], e["n_steps"], e["prefix_steps"]) for e in eps], [("a@-1", 1, 3)])

    def test_a_start_further_back_than_the_demo_is_the_whole_puzzle(self):
        eps = self.rollout("--demos", str(self.demos), "--policy", "first", "--from-end", "9", "--limit", "1")
        self.assertEqual([(e["n_steps"], e.get("prefix_steps")) for e in eps], [(4, None)])

    def test_demo_options_without_a_demo_are_refused(self):
        (self.boards / "d.pzl").write_text("d")
        for argv in (["--policy", "demo"], ["--from-end", "2"], ["--from-end", "0", "--demos", str(self.demos)],
                     ["--policy", "demo", "--demos", str(self.demos)]):
            with self.assertRaises(SystemExit, msg=str(argv)):
                rollout.main(["--puzzle", str(self.boards), "--out", str(Path(self.root) / "u.jsonl")] + argv)

    def test_the_demo_policy_refuses_a_question_it_was_not_recorded_on(self):
        play = demos.policy([self.STEP])
        obs = {"legal": {"field": "option", "options": [{"n": 1, "text": "PASS"}, {"n": 2, "text": "Cast Shock"}]}}
        with self.assertRaisesRegex(demos.DemoError, "Cast Shock"):
            play(obs)


if __name__ == "__main__":
    unittest.main()
