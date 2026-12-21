#!/usr/bin/env python3
"""A pool of JVMs that each play many zero-model puzzle runs (PuzzleJobs.java, PUZZLE_JOBS=1), so the card database is
loaded once a JVM and not once a run. puzzle_baselines.Build.run is the one caller; it cannot carry a model run.

A run in a session has a run of its own JVM's results: the same exit code, the same files in its directory, the same
timeout (startup included). A JVM plays the runs whose environment is equal but for JOB_NAMES. When one dies or runs out
of time, the run it was playing is lost, reported as a dead JVM is and never played again here; the next run starts
another JVM.
"""
import atexit
import json
import os
import select
import shutil
import subprocess
import tempfile
import threading
import time
from pathlib import Path

# PuzzleJobs.NAMES (test_puzzle_sessions compares the two).
JOB_NAMES = ("PUZZLE", "PZL_SEEDS", "PZL_TAPE", "EVAL_OUT", "CONTROLLER_A", "CONTROLLER_B", "SMART_MODEL_A", "FAST_MODEL_A",
             "GAME_CAP_MS", "PZL_SEARCH_BUDGET", "PZL_UNIQUE_BUDGET")
REPLY = b"[JOB] "
TIMED_OUT = -9     # what Build.run returns for a JVM killed at its timeout
# A heap that later runs would share is not one to go on with: the JVM ends, and the run it was playing is lost.
# Otherwise the JVM's defaults: the quick compiler alone (-XX:TieredStopAtLevel=1 -XX:+UseSerialGC) took 192 s for the
# 68 lines of hard-gen3 where the full one took 133 s, side by side on a loaded machine (137 s of CPU against 164 s).
SESSION_FLAGS = ("-XX:+ExitOnOutOfMemoryError",)


class Session:
    """One JVM, one run at a time."""

    def __init__(self, argv, cwd, env):
        self.dir = Path(tempfile.mkdtemp(prefix="pzl-session-"))
        self.err = self.dir / "stderr.log"     # what the JVM prints outside any run: its startup, a crash
        self.told = 0                          # how much of it a lost run was already shown
        self.ready = False
        self.jobs = 0
        self.buf = b""
        with open(self.err, "wb") as err:
            self.proc = subprocess.Popen(argv, cwd=cwd, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=err)

    def alive(self):
        return self.proc.poll() is None

    def _reply(self, deadline):
        """The next reply, None when the JVM closed its stdout; TimeoutError at the deadline."""
        fd = self.proc.stdout.fileno()
        while True:
            line, nl, rest = self.buf.partition(b"\n")
            if nl:
                self.buf = rest
                if line.startswith(REPLY):
                    return json.loads(line[len(REPLY):])
                continue                       # nothing else is written there; a stray line is no reply
            left = deadline - time.monotonic()
            if left <= 0 or not select.select([fd], [], [], left)[0]:
                raise TimeoutError
            data = os.read(fd, 65536)
            if not data:
                return None
            self.buf += data

    def play(self, values, log, timeout_s):
        """(exit code, whether the JVM can play another run)."""
        deadline = time.monotonic() + timeout_s
        self.jobs += 1
        job = {"id": self.jobs, "log": str(log), "env": values}
        try:
            if not self.ready:
                self.ready = self._reply(deadline) is not None
            reply = None
            if self.ready:
                self.proc.stdin.write(json.dumps(job).encode() + b"\n")
                self.proc.stdin.flush()
                reply = self._reply(deadline)
        except TimeoutError:
            self.close(kill=True)
            return TIMED_OUT, False
        except OSError:                        # its stdin is gone: it died before it read the run
            reply = None
        if reply is None:
            rc = self._died()
            self._tell(log, "[JOBS] the JVM ended (exit %s) while it played this run, number %d of its session" % (rc, self.jobs))
            return rc or 1, False              # an exit 0 with no reply is no finished run
        if reply.get("id") != self.jobs:
            raise RuntimeError("the session answered run %s when run %s was asked" % (reply.get("id"), self.jobs))
        if reply.get("refused"):
            raise RuntimeError("the session refused a run: %s" % reply["refused"])
        return reply["exit"], "closing" not in reply

    def _died(self):
        try:
            return self.proc.wait(30)
        except subprocess.TimeoutExpired:      # stdout closed, process still there
            self.proc.kill()
            return self.proc.wait()

    def _tell(self, log, why):
        """Append to a lost run's log what its JVM printed outside the runs, as that run's own JVM would have."""
        data = self.err.read_bytes()[self.told:] if self.err.is_file() else b""
        self.told += len(data)
        with open(log, "ab") as f:
            f.write(data + why.encode() + b"\n")

    def close(self, kill=False):
        """End the JVM: at once with `kill`, else by ending its stdin (it is between runs)."""
        if self.alive() and not kill:
            try:
                self.proc.stdin.close()
                self.proc.wait(10)
            except (OSError, subprocess.TimeoutExpired):
                pass
        if self.alive():
            self.proc.kill()
        self.proc.wait()
        for f in (self.proc.stdin, self.proc.stdout):
            try:
                f.close()
            except OSError:
                pass
        shutil.rmtree(self.dir, ignore_errors=True)


class Pool:
    """The live sessions of one Build: at most KEPT more than the most runs that were ever played at once. `run` plays
    a hard puzzle under three settings (the plain arms, greedy, the written line), and `-j 1` keeps a JVM for each."""
    KEPT = 2

    def __init__(self):
        self.lock = threading.Lock()
        self.idle = []         # (key, session), oldest use first
        self.live = set()
        self.running = self.peak = 0
        atexit.register(self.close)

    def run(self, argv, cwd, env, log, timeout_s):
        """One run with `env`; its exit code. The run's own values are env's JOB_NAMES, the rest keys the session."""
        values = {k: env[k] for k in JOB_NAMES if k in env}
        shared = {k: v for k, v in env.items() if k not in values}
        shared["PUZZLE_JOBS"] = "1"
        key = (tuple(argv), str(cwd), frozenset(shared.items()))
        session = self._take(key, lambda: Session(argv, cwd, shared))
        usable = False
        try:
            rc, usable = session.play(values, log, timeout_s)
            return rc
        finally:
            self._give(key, session, usable)

    def _take(self, key, start):
        with self.lock:
            self.running += 1
            self.peak = max(self.peak, self.running)
            gone = [s for _, s in self.idle if not s.alive()]
            self.idle = [(k, s) for k, s in self.idle if s not in gone]
            found = next((i for i in reversed(range(len(self.idle))) if self.idle[i][0] == key), None)
            session = self.idle.pop(found)[1] if found is not None else None
            while session is None and self.idle and len(self.idle) + self.running > self.peak + self.KEPT:
                gone.append(self.idle.pop(0)[1])
            self.live -= set(gone)
        for s in gone:
            s.close()
        if session is None:
            try:
                session = start()
            except BaseException:
                with self.lock:
                    self.running -= 1
                raise
            with self.lock:
                self.live.add(session)
        return session

    def _give(self, key, session, usable):
        with self.lock:
            self.running -= 1
            if usable:
                self.idle.append((key, session))
            else:
                self.live.discard(session)
        if not usable:
            session.close(kill=True)

    def close(self):
        """End every JVM; one still playing is killed."""
        with self.lock:
            idle, live = [s for _, s in self.idle], self.live
            self.idle, self.live = [], set()
        for s in live:
            s.close(kill=s not in idle)
