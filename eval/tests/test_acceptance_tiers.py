"""eval/acceptance_tiers.py: nothing is in neither the check tier nor a path rule, so nothing silently never runs
outside a full run; the stage list is the acceptance script's; a path rule adds what it names."""
import fnmatch
import os
import re
import subprocess
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402
import acceptance_tiers as at  # noqa: E402

REPO = evalpath.REPO
TESTS = REPO / "forge-overlay/forge-gui-desktop/src/test/java/forge/spike"


def ruled(kind):
    return {x for rule in at.PATH_RULES for x in rule[kind]}


class AcceptanceTiersTest(unittest.TestCase):
    def test_every_stage_test_class_and_slow_file_runs_in_the_check_tier_or_under_a_path_rule(self):
        script = (REPO / "eval/harness_acceptance.sh").read_text(encoding="utf-8")
        stages = re.search(r'^ALL_STAGES="([^"]+)"', script, re.M).group(1).split()
        self.assertEqual(stages, list(at.ALL_STAGES), "acceptance_tiers.ALL_STAGES is the script's")
        rule_stages = ruled(1)
        self.assertEqual([s for s in stages if s not in at.CHECK_STAGES and s not in rule_stages], [],
                         "a stage outside the check tier that no path rule adds runs only under TIER=full")
        classes = sorted(p.stem for p in TESTS.glob("*Test.java"))
        self.assertEqual([c for c in at.JAVA_SLOW if c not in classes], [], "a slow class that no longer exists")
        self.assertEqual([c for c in at.JAVA_SLOW if c not in ruled(2)], [],
                         "a slow Java class that no path rule adds runs only under TIER=full")
        py = {p.name for p in (REPO / "eval/tests").glob("test_*.py")}
        self.assertEqual([f for f in at.PY_SLOW if f not in py], [], "a slow Python file that no longer exists")
        self.assertEqual([f for f in at.PY_SLOW if f not in ruled(3)], [],
                         "a slow Python file that no path rule adds runs only under TIER=full")

    def test_the_check_tier_with_no_change_leaves_out_exactly_the_slow_lists(self):
        stages, java, py, _ = at.plan("check", [], "")
        self.assertEqual(stages, [s for s in at.ALL_STAGES if s in at.CHECK_STAGES])
        self.assertEqual(sorted(java), sorted(at.JAVA_SLOW))
        self.assertEqual(sorted(py), sorted(at.PY_SLOW))

    def test_a_path_rule_adds_its_stages_and_tests(self):
        stages, java, py, why = at.plan("check", ["forge-overlay/forge-gui-desktop/src/main/java/forge/spike/MultiSeat.java"], "")
        self.assertIn("commander", stages)
        stages, java, py, why = at.plan("check", ["eval/puzzles/puzzle_gen.py"], "")
        self.assertTrue({"lines", "scoring"} <= set(stages))
        self.assertNotIn("StepRegretTest", java)
        self.assertNotIn("test_puzzle_gen.py", py)
        self.assertTrue(why and "eval/puzzles/puzzle_gen.py" in why[0], why)

    def test_the_gate_a_stamp_or_an_unknown_diff_needs_the_full_tier(self):
        self.assertEqual(at.plan("check", ["eval/harness_acceptance.sh"], "")[0], list(at.ALL_STAGES))
        stamp = '+    static final String VERSION = "answer-tool-v24";\n'
        self.assertEqual(at.plan("check", ["x.java"], stamp)[0], list(at.ALL_STAGES))
        self.assertEqual(at.plan("check", None, None)[0], list(at.ALL_STAGES))
        self.assertEqual(at.plan("full", [], "")[1:3], ([], []))


    def test_every_path_rule_names_a_file_that_exists(self):
        # A glob that matches nothing is a rule that never fires: `PlayerControllerLLM*.java` matched no file (the
        # class is inside LlmSpikeGui.java), so a changed decision hook merged on a check-tier pass with no surfaces
        # stage (review of 2026-12-18).
        git = subprocess.run(["git", "ls-files"], cwd=REPO, capture_output=True, text=True)
        if git.returncode != 0 or not git.stdout.strip():
            self.skipTest("not a git checkout: no list of tracked files")
        tracked = git.stdout.splitlines()
        dead = [g for globs, *_ in at.PATH_RULES for g in globs if not any(fnmatch.fnmatch(p, g) for p in tracked)]
        self.assertEqual(dead, [], "path-rule globs that match no tracked file")

    def test_the_controller_the_scorers_and_a_moved_stamp_need_more_than_the_check_tier(self):
        full = set(at.ALL_STAGES)
        for path in ("forge-overlay/forge-gui-desktop/src/main/java/forge/spike/LlmSpikeGui.java",
                     "forge-overlay/forge-gui-desktop/src/main/java/forge/spike/PlayerControllerLLM.java",
                     "docs/harness/VERSIONS.md", "forge-overlay/run-llm-headless.sh", "engine-patches/x.diff"):
            self.assertEqual(set(at.plan("check", [path], None)[0]), full, path)
        for path, stage in (("eval/panel_score.py", "scoring"), ("eval/run_batch.py", "scoring"),
                            ("eval/suites/panels-v1.json", "scoring"), ("eval/aggregate.py", "scoring"),
                            ("eval/rating.py", "scoring"), ("eval/puzzles/puzzle_score.py", "scoring"),
                            ("eval/archive_run.py", "scoring"), ("eval/benchmark_version.py", "scoring"),
                            ("eval/decks/burn.txt", "scoring"),
                            ("forge-overlay/forge-gui-desktop/src/main/java/forge/spike/LlmSpikeHeadless.java", "scoring"),
                            ("forge-overlay/forge-gui-desktop/src/main/java/forge/spike/NativeTools.java", "nativerefuse")):
            self.assertIn(stage, at.plan("check", [path], None)[0], path)


if __name__ == "__main__":
    unittest.main()
