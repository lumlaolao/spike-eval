"""puzzle_sessions.py: zero-model puzzle runs that share JVMs keep Build.run's contract. The JVM here is a stand-in that
speaks PuzzleJobs' protocol; the Java side is PuzzleJobsTest, and `eval/puzzles/puzzle_baselines.py verify` on a frozen
suite is the end-to-end check (PUZZLES.md)."""
import json
import os
import re
import stat
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import module_tmp  # noqa: E402
import puzzle_baselines as pb  # noqa: E402
import puzzle_sessions as ps  # noqa: E402


def setUpModule():
    module_tmp.isolate(__name__)


REPO = Path(__file__).resolve().parents[2]

# PUZZLE says what the stand-in does with the job; plays.txt beside it counts what was played, by which process.
FAKE_JVM = """#!%s
import json, os, sys, time
def play(env, log):
    with open(os.path.join(env["EVAL_OUT"], "plays.txt"), "a") as f:
        f.write("%%d %%s\\n" %% (os.getpid(), os.environ.get("LOOKAHEAD", "")))
    what = env["PUZZLE"]
    if what == "die":
        sys.stderr.write("# A fatal error has been detected\\n"); sys.stderr.flush(); os._exit(134)
    if what == "quit":
        os._exit(0)
    if what == "hang":
        time.sleep(60)
    open(log, "a").write("played " + what + "\\n")
    return 3 if what == "fail" else 0
if os.environ.get("PUZZLE_JOBS") != "1":
    sys.exit(play(os.environ, os.path.join(os.environ["EVAL_OUT"], "jvm.log")))
sys.stderr.write("loading cards\\n"); sys.stderr.flush()
print("[JOB] " + json.dumps({"ready": True}), flush=True)
for line in sys.stdin:
    j = json.loads(line)
    r = {"id": j["id"], "exit": play(j["env"], j["log"])}
    if j["env"]["PUZZLE"] == "last":
        r["closing"] = "a game thread outlived the job"
    print("a stray line\\n[JOB] " + json.dumps(r), flush=True)
""" % sys.executable


class SessionTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.java = self.tmp / "java"
        self.java.write_text(FAKE_JVM)
        self.java.chmod(self.java.stat().st_mode | stat.S_IXUSR)
        d = self.tmp / "build"
        (d / "classes/forge/spike").mkdir(parents=True)
        (d / "classes/forge/spike/LlmSpikePuzzle.class").write_bytes(b"")
        (d / "classpath.txt").write_text("/x.jar\n")
        (self.tmp / "forge/forge-gui-desktop").mkdir(parents=True)
        self.build = pb.Build(d, self.tmp / "forge", java=str(self.java), allow_stale=True)
        self.addCleanup(self.build.sessions.close)
        self.n = 0

    def run_job(self, puzzle, timeout_s=30, **env):
        """(exit code, the process that played it, its directory)."""
        self.n += 1
        out = self.tmp / ("out%d" % self.n)
        kept = env.pop("keep_model_env", False)
        rc = self.build.run(dict({"PUZZLE": puzzle}, **env), out, timeout_s=timeout_s, keep_model_env=kept)
        plays = (out / "plays.txt").read_text().splitlines()
        self.assertEqual(len(plays), 1, "a run is played once, whatever became of it")
        return rc, plays[0].split()[0], out

    def test_the_job_names_are_the_java_sides(self):
        # Red when a name is added to one side only: Java would refuse it, or it would silently hold for a session.
        java = (REPO / "forge-overlay/forge-gui-desktop/src/main/java/forge/spike/PuzzleJobs.java").read_text()
        names = re.search(r"NAMES = List\.of\((.*?)\);", java, re.S).group(1)
        self.assertEqual(tuple(re.findall(r'"([A-Z_0-9]+)"', names)), ps.JOB_NAMES)

    def test_runs_share_a_jvm_and_keep_their_own_exit_code_log_and_files(self):
        # Red when Build.run starts a JVM per run, or when a failing run's exit code is lost or reaches the next one.
        a, b, c = self.run_job("one"), self.run_job("fail"), self.run_job("two", CONTROLLER_A="search")
        self.assertEqual([x[0] for x in (a, b, c)], [0, 3, 0])
        self.assertEqual(len({x[1] for x in (a, b, c)}), 1)
        for (_, _, out), name in ((a, "one"), (b, "fail"), (c, "two")):
            self.assertEqual((out / "jvm.log").read_text(), "played %s\n" % name)
            self.assertTrue((out / "java.args").is_file() and (out / "build.json").is_file())

    def test_a_setting_outside_the_job_names_gets_another_jvm(self):
        # Red when the session's key leaves out part of the environment: the second run would play without LOOKAHEAD.
        a, b, c = self.run_job("one"), self.run_job("two", LOOKAHEAD="1"), self.run_job("three")
        self.assertNotEqual(a[1], b[1])
        self.assertEqual(a[1], c[1], "an idle JVM is kept beside the running one")
        self.assertEqual((b[2] / "plays.txt").read_text().split()[1:], ["1"])

    def test_a_dead_jvm_loses_its_run_and_no_other(self):
        # Red when a lost run is played again, passes for finished, or takes the next run with it.
        self.run_job("one")
        rc, pid, out = self.run_job("die")
        self.assertEqual(rc, 134)
        self.assertIn("A fatal error has been detected", (out / "jvm.log").read_text())
        after = self.run_job("two")
        self.assertEqual(after[0], 0)
        self.assertNotEqual(after[1], pid)
        self.assertNotEqual(self.run_job("quit")[0], 0, "an exit 0 with no reply is no finished run")

    def test_a_run_over_its_time_costs_its_jvm_and_only_its_own_result(self):
        # Red when the timeout is not kept in a session (this test hangs for a minute), or its JVM is used again.
        t0 = time.time()
        rc, pid, _ = self.run_job("hang", timeout_s=2)
        self.assertEqual(rc, -9)
        self.assertLess(time.time() - t0, 30)
        with self.assertRaises(ProcessLookupError):
            os.kill(int(pid), 0)
        self.assertEqual(self.run_job("one")[0], 0)

    def test_a_jvm_that_says_it_closes_is_not_used_again(self):
        # Red when "closing" is not read: a game thread left behind would draw from the next run's random source.
        rc, pid, _ = self.run_job("last")
        self.assertEqual(rc, 0)
        self.assertNotEqual(self.run_job("one")[1], pid)

    def test_a_model_run_a_probe_and_a_step_search_keep_a_jvm_each(self):
        # Red when keep_model_env reaches a session: a paid run's key and settings would outlive it.
        with mock.patch.object(ps.Pool, "run", side_effect=AssertionError("a session")):
            for env in ({"keep_model_env": True}, {"PZL_PROBE": "Solver:2:0"}, {"REPLAY_HANDOVER": "0"}):
                self.assertEqual(self.run_job("one", **env)[0], 0, env)
            self.build.sessions = None      # --fresh-jvm
            self.assertEqual(self.run_job("one")[0], 0)

    def test_a_shells_job_switch_never_reaches_a_jvm_of_one_run(self):
        # Red when PUZZLE_JOBS is not scrubbed: a model run would wait for jobs on stdin.
        with mock.patch.dict(os.environ, {"PUZZLE_JOBS": "1"}):
            self.assertEqual(self.run_job("one", keep_model_env=True)[0], 0)

    def test_idle_jvms_are_bounded_and_none_outlives_the_pool(self):
        # Red when a session of another setting is never closed: a run over many settings would fill the memory.
        for k in range(5):
            self.run_job("one", LOOKAHEAD=str(k))
        live = list(self.build.sessions.live)
        self.assertEqual(len(live), 3)
        self.build.sessions.close()
        self.assertEqual([s.proc.poll() is None for s in live], [False] * 3)


if __name__ == "__main__":
    unittest.main()
