#!/usr/bin/env python3
"""The two acceptance tiers (owner, 2026-12-18: strip acceptance; design in docs/harness/ACCEPTANCE.md, "Tiers").

`TIER=check` (the default) runs the stages and tests a change needs on the scored default path; `TIER=full` runs
every stage and every test. A change under a path listed in PATH_RULES adds that rule's stages, Java test classes and
Python test files to the check tier, and a change that moves a version stamp or the harness epoch makes it full.
eval/tests/test_acceptance_tiers.py fails when a stage, a Java test class or a slow Python file is in neither the
check tier nor a path rule, so nothing silently never runs.

  python3 eval/acceptance_tiers.py plan --tier check [--base REF]   # shell lines: TIER_STAGES=, JAVA_SLOW=, PY_SLOW=
"""

import argparse
import fnmatch
import re
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent

ALL_STAGES = ("preflight classpath compile javatests surfaces pytests canary commander gaming faketool faithful "
              "lookahead nativetool nativerefuse answertool cacheorder turnchat rules lines scoring jev gauntlet").split()
# The check tier: the build, the fast tests, both pinned zero-model canaries and the scored default path played once.
CHECK_STAGES = "preflight classpath compile javatests pytests canary answertool nativetool lookahead".split()

# Java test classes left out of the check tier (whole classes; a slow method carries TestNG groups = "slow").
# KeywordSurfaceSweepTest runs in the check tier as a smoke subset (SWEEP_SMOKE: one shard of SWEEP_SMOKE_OF).
JAVA_SLOW = ("KeywordSurfaceSweepTest StepRegretTest TwinCardsTest AiProfileSwitchTest HumanSeatTest DemoFeedTest ClaudeCliBridgeTest "
             "OpenRouterTimeoutTest ProposeActionsTest ReplayBridgeTest DecisionsBridgeTest DecisionsV4Test JevProbeTest").split()
# Python test files left out of the check tier: the RL and harness-building environments, the demo, the installer and
# the human-play launcher (none scores a model), and the puzzle generator's suite.
HARNESS_ENV_PY = ("test_harness_env_aicount.py test_harness_env_episode.py test_harness_env_generate.py "
                  "test_harness_env_grade.py test_harness_env_sandbox.py test_harness_env_spec.py "
                  "test_harness_env_task_grade.py test_harness_env_tasks.py").split()
RL_PY = "test_mtg_env.py test_rollout.py test_eval_only.py".split()
DEMO_PY = ("test_demo_cards.py test_demo_compare.py test_demo_eval.py test_demo_events.py test_demo_highlights.py "
           "test_demo_puzzle.py test_demo_server.py test_demo_state.py").split()
PUZZLE_SLOW_PY = "test_puzzle_gen.py test_puzzle_twin.py test_puzzle_watch.py test_pzl_probe.py test_rules_probe.py".split()
PY_SLOW = (HARNESS_ENV_PY + RL_PY + DEMO_PY + PUZZLE_SLOW_PY
           + "test_setup.py test_play_vs_llm.py test_script_suites.py test_tournament.py".split())
SWEEP_SMOKE_OF = 20   # the check tier sweeps every 20th card (shard 0/20): about 28 of 553, one stable rule

# (globs, stages, Java classes, Python files, why). "full" as a stage means every stage and test.
SPIKE = "forge-overlay/forge-gui-desktop/src/*/java/forge/spike/"
PATH_RULES = [
    (["eval/keyword_gauntlet.sh", "eval/gauntlet_scan.py", "eval/gauntlet/*"], ["gauntlet"], [], [],
     "the keyword gauntlet"),
    ([SPIKE + "MultiSeat*.java"], ["commander"], [], [], "the four-seat Commander game"),
    ([SPIKE + "Jev*.java", SPIKE + "Decisions*.java", SPIKE + "Hybrid*.java", "eval/jev_*.py"], ["jev"],
     ["DecisionsBridgeTest", "DecisionsV4Test", "JevProbeTest"], [],
     "the jev: decision-model seat"),
    (["eval/puzzles/*", SPIKE + "LlmSpikePuzzle*.java", SPIKE + "Puzzle*.java", SPIKE + "StepRegret*.java",
      SPIKE + "ReplayBridge*.java", SPIKE + "ScriptBridge*.java"],
     ["lines", "scoring"], ["StepRegretTest", "TwinCardsTest", "ReplayBridgeTest"], PUZZLE_SLOW_PY,
     "the puzzle runner and scorer"),
    ([SPIKE + "HttpDeadline*.java", SPIKE + "Transcript*.java", SPIKE + "OpenRouter*.java", "eval/fake_model_server.py"],
     ["faketool", "gaming", "nativerefuse"], ["OpenRouterTimeoutTest"], [], "the OpenRouter transport"),
    ([SPIKE + "ContextMemory*.java", SPIKE + "ChatSession*.java", "eval/prefix_stability.py"],
     ["cacheorder", "turnchat"], [], [], "the evidence lookups, the cache order and the turn chat"),
    ([SPIKE + "SeatObservation*.java", SPIKE + "GameHistory*.java"], ["faithful"], [], [],
     "the faithful renderer under the text-grammar lane"),
    ([SPIKE + "RulesTool*.java", "data/rules/*"], ["rules"], [], [], "the rules lookup"),
    (["docs/harness/controller-ownership.tsv", "eval/surface_gaps.txt", "eval/play_gaps.txt",
      SPIKE + "KeywordSurfaceSweepTest.java", SPIKE + "LlmCostDecision*.java"],
     ["surfaces"], ["KeywordSurfaceSweepTest"], [], "the decision hooks and the ways to play a card (full sweep)"),
    ([SPIKE + "NativeTools*.java", "eval/tooluse/*"], ["nativerefuse", "faketool"], [], [],
     "the seat's native lookups and the text-grammar fallback beside them"),
    (["eval/panel_score.py", "eval/run_batch.py", "eval/aggregate.py", "eval/rating.py", "eval/suites/*",
      "eval/archive_run.py", "eval/benchmark_version.py", "eval/decks/*", SPIKE + "LlmSpikeHeadless*.java"],
     ["scoring", "lines"], [], [],
     "the panel launcher, the game line's writer, the scorers, the frozen suites and their decks"),
    ([SPIKE + "AiProfile*.java", SPIKE + "HumanSeat*.java", SPIKE + "DemoFeed*.java", SPIKE + "ClaudeCli*.java",
      "eval/demo/*", "eval/play_commentary.py", "play-vs-llm.sh", "setup.sh", "eval/tournament.py"],
     [], ["AiProfileSwitchTest", "HumanSeatTest", "DemoFeedTest", "ClaudeCliBridgeTest"],
     DEMO_PY + ["test_setup.py", "test_play_vs_llm.py", "test_tournament.py"],
     "the seats outside the benchmark, the demo, the tournament and the installer"),
    ([SPIKE + "*Propose*.java", SPIKE + "AnswerTool*.java"], [], ["ProposeActionsTest"], [],
     "the PROPOSE_ACTIONS measurement arm"),
    (["eval/rl/*", "eval/harness_env/*"], [], [], RL_PY + HARNESS_ENV_PY,
     "the RL and harness-building environments"),
    (["eval/tests/test_*.py"], [], [], ["test_script_suites.py"], "the script-style test files"),
    (["eval/harness_acceptance.sh", "eval/harness_acceptance.expected", "eval/acceptance_tiers.py",
      "scripts/pr_format.py", "scripts/pr_merge.sh", "install.sh", "engine-patches/*", "FORGE_COMMIT",
      "forge-overlay/run-llm-*.sh"],
     ["full"], [], [], "the gate, the build, a game launcher or the engine pin"),
    # PlayerControllerLLM.java holds every decision hook, the prompts and the menu builder; LlmSpikeGui.java the
    # game line and the launch; the others were split out of LlmSpikeGui.java and reach every seat or the window it
    # reads (the bridge interface and factory, the model config, the context profile, the recorder, the decision
    # log, the match memory, the logging Forge-AI seat). No rule can say which stage a change to them needs, so they
    # run them all (and the slow-group methods, which only full runs). OpenRouterBridge.java builds every request a
    # model seat sends (the cache order, the turn chat, reasoning effort, the context-limit resend), which the
    # transport rule's three stages do not all play, so it needs the full tier as it did inside LlmSpikeGui.java.
    # docs/harness/VERSIONS.md is generated from the stamps: it changes when one moves, and the merge gate, which
    # sees the PR's paths and no diff, then asks for the full tier as STAMP_LINE does here.
    ([SPIKE + "PlayerControllerLLM.java", SPIKE + "LobbyPlayerLLM.java", SPIKE + "LlmSpikeGui.java",
      SPIKE + "LLMBridge.java", SPIKE + "LLMBridgeFactory.java", SPIKE + "ModelCfg.java", SPIKE + "ContextProfile.java",
      SPIKE + "WindowRecorder.java", SPIKE + "EvalLog.java", SPIKE + "MatchMemory.java",
      SPIKE + "PlayerControllerAiLogging.java", SPIKE + "LobbyPlayerAiLogging.java",
      SPIKE + "OpenRouterBridge.java", "docs/harness/VERSIONS.md"],
     ["full"], [], [],
     "the seat's controller, or a version stamp"),
]
# A moved version stamp or harness epoch (docs/harness/VERSIONS.md) needs the full tier.
STAMP_LINE = re.compile(r'^[+-]\s*static final String (?:HARNESS_EPOCH|[A-Z_]*VERSION) = "')


def changed_paths(base):
    """Paths changed since the merge base with `base`, plus uncommitted ones; None when git cannot say."""
    try:
        mb = subprocess.run(["git", "merge-base", base, "HEAD"], cwd=REPO, capture_output=True, text=True,
                            check=True).stdout.strip()
        out = subprocess.run(["git", "diff", "--name-only", mb], cwd=REPO, capture_output=True, text=True,
                             check=True).stdout
        diff = subprocess.run(["git", "diff", "-U0", mb, "--", "forge-overlay"], cwd=REPO, capture_output=True,
                              text=True, check=True).stdout
    except (OSError, subprocess.CalledProcessError):
        return None, None
    return [p for p in out.splitlines() if p], diff


def plan(tier, paths, diff):
    """(stages, java_slow, py_slow, reasons) the tier runs for these changed paths."""
    if tier == "full":
        return list(ALL_STAGES), [], [], ["TIER=full"]
    if paths is None:
        return list(ALL_STAGES), [], [], ["git could not name the changed paths: full"]
    stages, java, py, reasons = set(CHECK_STAGES), set(JAVA_SLOW), set(PY_SLOW), []
    if diff and any(STAMP_LINE.match(l) for l in diff.splitlines()):
        return list(ALL_STAGES), [], [], ["a version stamp or the harness epoch moved: full"]
    for globs, add_stages, add_java, add_py, why in PATH_RULES:
        hit = next((p for p in paths for g in globs if fnmatch.fnmatch(p, g)), None)
        if hit is None:
            continue
        if "full" in add_stages:
            return list(ALL_STAGES), [], [], ["%s changed (%s): full" % (hit, why)]
        stages |= set(add_stages)
        java -= set(add_java)
        py -= set(add_py)
        reasons.append("%s changed (%s): + %s" % (hit, why, " ".join(add_stages + add_java + add_py)))
    return [s for s in ALL_STAGES if s in stages], sorted(java), sorted(py), reasons


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("plan")
    p.add_argument("--tier", choices=("check", "full"), default="check")
    p.add_argument("--base", default="origin/main")
    a = ap.parse_args(argv)
    paths, diff = changed_paths(a.base) if a.tier == "check" else (None, None)
    stages, java, py, reasons = plan(a.tier, paths, diff)
    for r in reasons:
        print("tier: " + r, file=sys.stderr)
    print("TIER_STAGES='%s'" % " ".join(stages))
    print("JAVA_SLOW='%s'" % " ".join(java))
    print("PY_SLOW='%s'" % " ".join(py))
    # The sweep is never left out: while it is "slow" it runs as the smoke subset, else whole.
    print("SWEEP_SMOKE_OF=%d" % (SWEEP_SMOKE_OF if "KeywordSurfaceSweepTest" in java else 0))
    return 0


if __name__ == "__main__":
    sys.exit(main())
