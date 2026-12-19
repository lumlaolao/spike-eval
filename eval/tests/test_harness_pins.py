#!/usr/bin/env python3
"""eval/harness_acceptance.sh: how a canary's pins are looked up and labelled (issue #113), and the
environment the javatests JVM runs in.

The script's `want` and `pinset` functions are cut out of it and run in bash against a temporary
expectations file, so this checks the shipped functions, not a copy. It cannot see how the canary
stage uses the label; that is one `case` line beside the seed check. The javatests stage's `testng`
function is run the same way, with a stub in place of java that prints its environment.
"""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import benchmark_version  # noqa: E402

SCRIPT = os.path.join(str(evalpath.EVAL), "harness_acceptance.sh")


def functions():
    """The script text from `want() {` through the end of `pinset() {...}`."""
    with open(SCRIPT, encoding="utf-8") as f:
        lines = f.read().splitlines()
    start = next(i for i, l in enumerate(lines) if l.startswith("want() {"))
    begin = next(i for i, l in enumerate(lines) if l.startswith("pinset() {"))
    end = next(i for i in range(begin, len(lines)) if lines[i] == "}")
    return "\n".join(lines[start:end + 1])


def run(expected_text, call, platform="linux"):
    with tempfile.NamedTemporaryFile("w", suffix=".expected", delete=False) as f:
        f.write(expected_text)
    try:
        script = 'PLATFORM=%s\nEXPECTED="$1"\n%s\n%s\n' % (platform, functions(), call)
        return subprocess.run(["bash", "-c", script, "x", f.name], check=True, stdout=subprocess.PIPE,
                              universal_newlines=True).stdout.strip()
    finally:
        os.unlink(f.name)


PLAIN = "random.seed=42\nrandom.winner=B\nrandom.turns=70\nrandom.decisions=438\n"


class PinsetTest(unittest.TestCase):
    def test_a_full_os_pin_set_is_labelled_with_the_os(self):
        full = PLAIN + "linux.random.winner=A\nlinux.random.turns=45\nlinux.random.decisions=368\n"
        self.assertEqual(run(full, "pinset random"), "linux pins")
        self.assertEqual(run(full, "want random.turns"), "45")

    def test_no_os_pins_is_labelled_plain(self):
        self.assertEqual(run(PLAIN, "pinset random"), "plain (Mac) pins")
        self.assertEqual(run(PLAIN, "want random.turns"), "70")

    def test_a_partial_os_pin_set_is_not_labelled_as_the_os(self):
        # linux.random.turns missing: turns would be checked against the plain (Mac) 70 while the
        # message said "linux pins".
        partial = PLAIN + "linux.random.winner=A\nlinux.random.decisions=368\n"
        label = run(partial, "pinset random")
        self.assertTrue(label.startswith("PARTIAL"), label)
        self.assertIn("turns", label.split("missing:")[1], label)

    def test_another_arms_os_pins_do_not_count(self):
        other = PLAIN + "linux.floor.winner=A\nlinux.floor.turns=108\nlinux.floor.decisions=1081\n"
        self.assertEqual(run(other, "pinset random"), "plain (Mac) pins")


def testng_function():
    """The javatests stage's `testng() {...}` function, as the script defines it."""
    with open(SCRIPT, encoding="utf-8") as f:
        lines = f.read().splitlines()
    start = next(i for i, l in enumerate(lines) if l.strip().startswith("testng() {"))
    indent = lines[start][:len(lines[start]) - len(lines[start].lstrip())]
    end = next(i for i in range(start + 1, len(lines)) if lines[i] == indent + "}")
    return "\n".join(lines[start:end + 1])


class JavatestsEnvironmentTest(unittest.TestCase):
    def test_the_javatests_jvm_runs_without_eval_out(self):
        # LlmSpikePuzzleTest asserts EVAL_OUT is unset (else it appends to a real puzzle-results.jsonl),
        # so a shell that exports EVAL_OUT must not reach the JVM and fail acceptance.
        with tempfile.TemporaryDirectory() as d:
            os.makedirs(os.path.join(d, "forge-gui-desktop"))
            java = os.path.join(d, "java")
            with open(java, "w") as f:
                f.write("#!/bin/sh\necho \"EVAL_OUT=${EVAL_OUT-unset} MEMORY_TOOLS=${MEMORY_TOOLS-unset} KEEP_ME=${KEEP_ME-unset}\"\n")
            os.chmod(java, 0o755)
            cp = os.path.join(d, "cp.txt")
            with open(cp, "w") as f:
                f.write("x.jar")
            script = ('FORGE="$1"; OUT="$1"; JAVA="$1/java"; CP_FILE="$1/cp.txt"; CLASSES=c; LEDGER=l; REPO=r\n'
                      '%s\ntestng main SomeTest\ncat "$OUT/javatests-main.log"\n' % testng_function())
            env = dict(os.environ, EVAL_OUT=os.path.join(d, "real-run"), KEEP_ME="1")
            out = subprocess.run(["bash", "-c", script, "x", d], check=True, stdout=subprocess.PIPE, env=env,
                                 universal_newlines=True).stdout
        self.assertIn("MEMORY_TOOLS=1", out, "the stub ran")
        self.assertIn("EVAL_OUT=unset", out)
        self.assertIn("KEEP_ME=1", out, "every other variable still reaches the JVM")


def join_function():
    """The script's `join_rc` function, cut out of it."""
    with open(SCRIPT, encoding="utf-8") as f:
        lines = f.read().splitlines()
    start = next(i for i, l in enumerate(lines) if l.startswith("join_rc() {"))
    end = next(i for i in range(start, len(lines)) if lines[i] == "}")
    return "\n".join(lines[start:end + 1])


class PoolJoinTest(unittest.TestCase):
    """A pool child's status is the one it wrote: a `wait` that lost a finished child's status (127, its PID reused)
    must not fail a child whose log says PASS, and a child that wrote nothing keeps wait's status."""

    def join(self, rc_text, wait_status):
        d = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, d, True)
        part = os.path.join(d, "part-commander")
        if rc_text is not None:
            with open(part + ".rc", "w") as f:
                f.write(rc_text)
        script = "wait() { return %d; }\n%s\njoin_rc 4242 %s; echo \"$JOIN_RC\"\n" % (wait_status, join_function(), part)
        return subprocess.run(["bash", "-c", script], check=True, stdout=subprocess.PIPE,
                              universal_newlines=True).stdout.strip()

    def test_a_wait_that_lost_the_status_reads_the_childs_own_file(self):
        self.assertEqual(self.join("0\n", 127), "0")
        self.assertEqual(self.join("1\n", 127), "1")

    def test_a_child_that_wrote_no_file_keeps_waits_status(self):
        self.assertEqual(self.join(None, 137), "137")
        self.assertEqual(self.join("", 3), "3")

    def test_the_join_waits_for_a_child_still_running(self):
        # In $( ) the wait ran in a subshell, returned at once, and the parts were read before they finished: an
        # acceptance run failed "answertool wrote no line" for children that then passed.
        d = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, d, True)
        part = os.path.join(d, "part-slow")
        script = ("%s\n( sleep 1; echo 5 > %s.rc ) &\njoin_rc $! %s; echo \"$JOIN_RC\"\n" % (join_function(), part, part))
        out = subprocess.run(["bash", "-c", script], check=True, stdout=subprocess.PIPE, universal_newlines=True).stdout.strip()
        self.assertEqual(out, "5")

    def test_every_pool_child_and_the_early_pytests_child_write_their_status(self):
        with open(SCRIPT, encoding="utf-8") as f:
            text = f.read()
        self.assertIn('echo $? >"$part.rc" ) &', text)
        self.assertIn('echo $? >"$OUT/part-pytests.rc" ) &', text)
        self.assertIn('join_rc "$pid" "$part"; rc="$JOIN_RC"', text)
        self.assertNotIn('wait "$pid"; rc=$?', text)
        self.assertNotIn("$(join_rc", text)   # in a subshell the wait returns at once


def stage_text(name):
    """The script's `name` stage, `if has_stage <name>; then` through its closing `fi`."""
    with open(SCRIPT, encoding="utf-8") as f:
        lines = f.read().splitlines()
    start = next(i for i, l in enumerate(lines) if l.startswith("if has_stage %s; then" % name))
    end = next(i for i in range(start + 1, len(lines)) if lines[i] == "fi")
    return "\n".join(lines[start:end + 1])


class ClasspathStageReadsMavensStatusTest(unittest.TestCase):
    """The classpath stage fails, naming Maven's log, when `mvn dependency:build-classpath` fails: with a reused OUT
    an earlier run's deps.txt passed the stage after Maven had failed (audit D10). The stage runs as the script has
    it, with the script's own `digest`, on a stub `mvn` and a Forge directory that is not a checkout."""

    def stage(self, mvn_rc, d=None, git_forge=False, jars=("/m2/testng-7.jar", "/m2/y.jar"), mvn_writes=None,
              forge_commit="e" * 40, unbuilt=(), ceiling=True):
        """The stage's output. In `d` (a fresh directory when None) with `git_forge`, the Forge directory is a git
        work tree with one pom, so the classpath cache (`d`/cache) applies; the stub Maven counts its runs in
        `d`/mvn-runs."""
        if d is None:
            with tempfile.TemporaryDirectory() as d:
                return self.stage(mvn_rc, d, git_forge, jars, mvn_writes, forge_commit, unbuilt, ceiling)
        with open(SCRIPT, encoding="utf-8") as f:
            lines = f.read().splitlines()
        start = next(i for i, l in enumerate(lines) if l.startswith("digest() {"))
        digest = "\n".join(lines[start:next(i for i in range(start, len(lines)) if lines[i] == "}") + 1])
        out, forge, bin_ = (os.path.join(d, n) for n in ("out", "forge", "bin"))
        for p in (out, forge, bin_):
            os.makedirs(p, exist_ok=True)
        with open(os.path.join(out, "deps.txt"), "w") as f:   # an earlier run's, with TestNG on it
            f.write("/old/testng-7.jar:/old/x.jar")
        for m in ("forge-gui-desktop", "forge-core", "forge-game", "forge-ai", "forge-gui"):  # built module classes
            if m in unbuilt:
                continue
            c = os.path.join(forge, m, "target", "classes", "forge")
            os.makedirs(c, exist_ok=True)
            open(os.path.join(c, m + ".class"), "w").close()
            os.utime(os.path.join(c, m + ".class"), (1, 1))     # older than the stage's marker
        if git_forge and not os.path.isdir(os.path.join(forge, ".git")):
            with open(os.path.join(forge, "pom.xml"), "w") as f:
                f.write("<project>1</project>\n")
            for cmd in (["init", "-q"], ["add", "pom.xml"],
                        ["-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "pin"]):
                subprocess.run(["git", "-C", forge] + cmd, check=True)
        with open(os.path.join(bin_, "mvn"), "w") as f:
            f.write('#!/bin/sh\necho run >> "%s"\n' % os.path.join(d, "mvn-runs")
                    + 'for a in "$@"; do case "$a" in -Dmdep.outputFile=*) o="${a#*=}";; esac; done\n'
                    + 'printf "%s" > "$o"\n' % ":".join(jars)          # a failing Maven may still write its file
                    + ('mkdir -p "%s" && touch "%s/x.class"\n' % (os.path.dirname(mvn_writes), os.path.dirname(mvn_writes))
                       if mvn_writes else "")
                    + ('echo "[ERROR] Cannot access central in offline mode"\nexit %d\n' % mvn_rc if mvn_rc
                       else 'exit 0\n'))
        os.chmod(os.path.join(bin_, "mvn"), 0o755)
        script = ('OUT="$1"; FORGE="$2"; CP_FILE="$1/classpath.txt"; HARNESS_DEPS_FILE=""; REPO="$3"\n'
                  'has_stage() { true; }; pass() { echo "PASS $*"; }; fail() { echo "FAIL $*"; }\n%s\n%s\n'
                  % (digest, stage_text("classpath")))
        with open(os.path.join(d, "FORGE_COMMIT"), "w") as f:
            f.write(forge_commit + "\n")
        # GIT_CEILING_DIRECTORIES: a stub Forge that is no checkout must not find the repository around the test's
        # temporary directory (under the default acceptance OUT it is inside this worktree: review H1).
        env = dict(os.environ, PATH=bin_ + os.pathsep + os.environ["PATH"],
                   HARNESS_CLASSPATH_CACHE=os.path.join(d, "cache"))
        if ceiling:
            env["GIT_CEILING_DIRECTORIES"] = d
        return subprocess.run(["bash", "-c", script, "x", out, forge, d], check=True, stdout=subprocess.PIPE,
                              universal_newlines=True, env=env).stdout

    def runs(self, d):
        with open(os.path.join(d, "mvn-runs")) as f:
            return len(f.read().split())

    def test_a_failed_maven_fails_the_stage_and_names_its_log_even_with_an_old_classpath_in_out(self):
        res = self.stage(1)
        self.assertEqual(res.count("FAIL classpath"), 1, res)
        self.assertIn("mvn dependency:build-classpath exited 1", res)
        self.assertIn("mvn-classpath.log): [ERROR] Cannot access central in offline mode", res)
        self.assertNotIn("PASS classpath", res)

    def test_a_maven_that_succeeds_passes(self):
        res = self.stage(0)
        self.assertIn("PASS classpath 6 entries (module classes first, copied: ", res)
        out = res.split("PASS classpath", 1)[1]
        self.assertNotIn("/forge/forge-", out.split("TestNG")[0].split("copied")[0])
        self.assertNotIn("FAIL", res)

    def test_a_passing_classpath_is_reused_until_a_pom_changes_or_an_entry_is_gone(self):
        with tempfile.TemporaryDirectory() as d:
            jars = [os.path.join(d, n) for n in ("testng-7.jar", "y.jar")]
            for j in jars:
                open(j, "w").close()
            first = self.stage(0, d, git_forge=True, jars=jars)
            self.assertIn("PASS classpath", first)
            self.assertNotIn("reused", first)
            again = self.stage(0, d, git_forge=True, jars=jars)
            self.assertIn("TestNG present (reused: ", again)
            self.assertEqual(self.runs(d), 1)
            with open(os.path.join(d, "out", "deps.txt")) as f:
                self.assertEqual(f.read(), ":".join(jars))
            with open(os.path.join(d, "forge", "pom.xml"), "a") as f:     # a pom edited: another key
                f.write("<!-- a dependency -->\n")
            self.assertNotIn("reused", self.stage(0, d, git_forge=True, jars=jars))
            self.assertEqual(self.runs(d), 2)
            os.remove(jars[1])                                             # an entry gone: Maven again
            self.assertNotIn("reused", self.stage(0, d, git_forge=True, jars=jars))
            self.assertEqual(self.runs(d), 3)

    def test_the_classpath_names_copies_of_the_module_classes_never_the_checkouts(self):
        with tempfile.TemporaryDirectory() as d:
            res = self.stage(0, d)
            with open(os.path.join(d, "out", "classpath.txt")) as f:
                cp = f.read().split(":")
            self.assertEqual(cp[:5], [os.path.join(d, "out", "engine-classes", m) for m in
                                      ("forge-gui-desktop", "forge-core", "forge-game", "forge-ai", "forge-gui")])
            self.assertTrue(os.path.isfile(os.path.join(d, "out", "engine-classes", "forge-game", "forge",
                                                        "forge-game.class")))
            self.assertFalse([e for e in cp if e.startswith(os.path.join(d, "forge"))], res)
            with open(os.path.join(d, "out", "forge-home.txt")) as f:
                self.assertEqual(f.readline().strip(), os.path.realpath(os.path.join(d, "forge")))
        with tempfile.TemporaryDirectory() as d:                                  # a module never built
            self.assertIn("FAIL classpath no built classes for forge-ai", self.stage(0, d, unbuilt=("forge-ai",)))

    def test_the_cache_key_moves_with_the_checkouts_head_and_the_pin(self):
        with tempfile.TemporaryDirectory() as d:
            jars = [os.path.join(d, n) for n in ("testng-7.jar", "y.jar")]
            for j in jars:
                open(j, "w").close()
            self.stage(0, d, git_forge=True, jars=jars)
            self.assertIn("reused", self.stage(0, d, git_forge=True, jars=jars))
            subprocess.run(["git", "-C", os.path.join(d, "forge"), "-c", "user.name=t", "-c", "user.email=t@t",
                            "commit", "-q", "--allow-empty", "-m", "moved"], check=True)
            self.assertNotIn("reused", self.stage(0, d, git_forge=True, jars=jars))      # HEAD moved
            self.assertIn("reused", self.stage(0, d, git_forge=True, jars=jars))
            self.assertNotIn("reused", self.stage(0, d, git_forge=True, jars=jars, forge_commit="f" * 40))
            self.assertEqual(self.runs(d), 3)

    def test_maven_writing_into_the_engines_target_fails_the_stage_and_is_not_cached(self):
        with tempfile.TemporaryDirectory() as d:
            res = self.stage(0, d, git_forge=True, mvn_writes=os.path.join(d, "forge", "forge-x", "target", "y"))
            self.assertIn("FAIL classpath Maven wrote into the engine's target/ trees", res)
            self.assertFalse(os.path.isdir(os.path.join(d, "cache")) and os.listdir(os.path.join(d, "cache")))

    def test_a_forge_directory_inside_another_repository_is_never_cached(self):
        with tempfile.TemporaryDirectory() as d:
            subprocess.run(["git", "-C", d, "init", "-q"], check=True)
            with open(os.path.join(d, "x"), "w") as f:
                f.write("x")
            subprocess.run(["git", "-C", d, "add", "x"], check=True)
            subprocess.run(["git", "-C", d, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "outer"],
                           check=True)
            inner = os.path.join(d, "inner")
            os.makedirs(inner)
            self.stage(0, inner, ceiling=False)                    # git finds the outer repository
            self.stage(0, inner, ceiling=False)
            self.assertEqual(self.runs(inner), 2)
            self.assertFalse(os.path.isdir(os.path.join(inner, "cache")))

    def test_a_failed_maven_is_never_cached_and_a_forge_that_is_not_a_checkout_is_never_cached(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertIn("FAIL classpath", self.stage(1, d, git_forge=True))
            self.assertFalse(os.listdir(os.path.join(d, "cache")) if os.path.isdir(os.path.join(d, "cache")) else [])
        with tempfile.TemporaryDirectory() as d:
            self.stage(0, d)
            self.stage(0, d)
            self.assertEqual(self.runs(d), 2)
            self.assertFalse(os.path.isdir(os.path.join(d, "cache")))


class CompileRecordsItsSourcesTest(unittest.TestCase):
    """The compile stage writes overlay-sha.txt beside classes/, the hash run_batch.py stamps as overlay_sha, so
    puzzle_baselines.Build can refuse a build that is not this checkout's (puzzle-build-staleness). A failed
    compile leaves none, and an old one does not survive a recompile. javac is a stub and the repository a
    temporary one-file overlay (so a source can change mid-compile); the hash and the import check are the real
    scripts."""

    def compile(self, javac_rc, edit_during_compile=False, broken_patch=False):
        """(stage output, the recorded hash or None, the overlay's hash before the compile)."""
        with tempfile.TemporaryDirectory() as d:
            repo = os.path.join(d, "repo")
            os.makedirs(os.path.join(repo, "eval"))
            if broken_patch:  # an engine patch whose original is not in the (missing) Forge checkout
                os.makedirs(os.path.join(repo, "engine-patches/forge-game"))
                with open(os.path.join(repo, "engine-patches/forge-game/G.java.patch"), "w") as f:
                    f.write("--- a/forge-game/G.java\n+++ b/forge-game/G.java\n@@ -1 +1 @@\n-a\n+b\n")
                with open(os.path.join(repo, "FORGE_COMMIT"), "w") as f:
                    f.write("e" * 40 + "\n")
            for name in ("benchmark_version.py", "java_imports.py", "engine_patches.py"):
                shutil.copy(os.path.join(os.path.dirname(SCRIPT), name), os.path.join(repo, "eval"))
            src = os.path.join(repo, "forge-overlay/forge-gui-desktop/src/main/java/forge/spike/A.java")
            os.makedirs(os.path.dirname(src))
            with open(src, "w") as f:
                f.write("package forge.spike;\nclass A {}\n")
            before = benchmark_version.overlay_sha_of_checkout(repo, forge=os.path.join(d, "no-forge"))
            javac = os.path.join(d, "javac")
            with open(javac, "w") as f:
                f.write('#!/bin/sh\n%swhile [ "$1" != -d ]; do shift; done\nmkdir -p "$2/forge/spike"\n'
                        'touch "$2/forge/spike/LlmSpikeGui.class"\nexit %d\n'
                        % ('echo "// edited" >> "%s"\n' % src if edit_during_compile else "", javac_rc))
            os.chmod(javac, 0o755)
            out = os.path.join(d, "out")
            os.makedirs(out)
            with open(os.path.join(out, "cp.txt"), "w") as f:
                f.write("x.jar")
            with open(os.path.join(out, "overlay-sha.txt"), "w") as f:
                f.write("0ld0ld0ld0ld\n")
            script = ('REPO="$1"; OUT="$2"; JAVAC="$3"; FORGE="$4"; CP_FILE="$2/cp.txt"; CLASSES="$2/classes"\n'
                      'OVERLAY="$REPO/forge-overlay/forge-gui-desktop/src"\n'
                      'has_stage() { true; }; pass() { echo "PASS $*"; }; fail() { echo "FAIL $*"; }\n%s\n'
                      % stage_text("compile"))
            res = subprocess.run(["bash", "-c", script, "x", repo, out, javac, os.path.join(d, "no-forge")], check=True,
                                 stdout=subprocess.PIPE, universal_newlines=True).stdout
            sha = os.path.join(out, "overlay-sha.txt")
            return res, (open(sha).read().strip() if os.path.exists(sha) else None), before

    def test_a_compile_records_the_overlay_it_compiled(self):
        res, sha, before = self.compile(0)
        self.assertIn("PASS compile", res)
        self.assertEqual(sha, before)
        self.assertNotEqual(sha, "unknown")

    def test_a_failed_compile_records_nothing(self):
        res, sha, _ = self.compile(1)
        self.assertIn("FAIL compile", res)
        self.assertIsNone(sha)

    def test_an_engine_patch_that_does_not_apply_fails_the_stage_naming_it_and_records_nothing(self):
        res, sha, _ = self.compile(0, broken_patch=True)
        self.assertIn("FAIL compile engine patches do not apply", res)
        self.assertIn("forge-game/G.java", res)
        self.assertIsNone(sha)

    def test_an_overlay_edited_during_the_compile_fails_the_stage_and_records_nothing(self):
        # pr-review of #319: the classes may hold either version, so neither hash names them.
        res, sha, _ = self.compile(0, edit_during_compile=True)
        self.assertIn("FAIL compile", res)
        self.assertIn("changed during the compile", res)
        self.assertIsNone(sha)


class PytestsSkipAllowanceTest(unittest.TestCase):
    """The pytests stage counts skips like javatests: a test that lost its prerequisite under acceptance (a broken
    resolver, a moved rules file) fails the stage once the skips exceed pytests.skipped_max. The stage runs, as the
    script has it, on a temporary eval/tests holding two skipping tests and one that passes; `want` is the script's
    own. PYTEST_SHARDS names the shards here, as the stage allows."""

    SUITE = ("import unittest\nclass T(unittest.TestCase):\n"
             "    def test_a(self):\n        self.skipTest('no rules text')\n"
             "    def test_b(self):\n        self.skipTest('no rules text')\n"
             "    def test_c(self):\n        pass\n")

    def stage(self, expected_text, suite=SUITE, env=None, files=None, shards="test_one.py|REST"):
        with tempfile.TemporaryDirectory() as d:
            os.makedirs(os.path.join(d, "eval", "tests"))
            for name, text in (files or {"test_one.py": suite}).items():
                with open(os.path.join(d, "eval", "tests", name), "w") as f:
                    f.write(text)
            expected = os.path.join(d, "x.expected")
            with open(expected, "w") as f:
                f.write(expected_text)
            script = ('REPO="$1"; OUT="$1"; FORGE="$1"; EXPECTED="$2"; PLATFORM=linux\n'
                      'has_stage() { true; }; pass() { echo "PASS $*"; }; fail() { echo "FAIL $*"; }\n%s\n%s\n'
                      % (functions(), stage_text("pytests")))
            env = dict(env if env is not None else os.environ, PYTEST_SHARDS=shards)
            return subprocess.run(["bash", "-c", script, "x", d, expected], check=True, stdout=subprocess.PIPE,
                                  universal_newlines=True, env=env).stdout

    def test_skips_over_the_allowance_fail_the_stage_and_name_the_reason(self):
        out = self.stage("pytests.skipped_max=1\n")
        self.assertIn("FAIL pytests", out)
        self.assertIn("2 skipped, more than the 1 allowed", out)
        self.assertIn("no rules text", out)

    def test_skips_within_the_allowance_pass_and_are_counted_in_the_line(self):
        out = self.stage("pytests.skipped_max=2\n")
        self.assertIn("PASS pytests", out)
        self.assertIn("Ran 3 tests OK, 2 skipped (at most 2 allowed", out)

    def test_a_tests_own_ok_line_flushed_after_the_verdict_does_not_hide_the_skips(self):
        # Text written after unittest's summary (here at exit) makes the last line starting "OK" a test's own.
        suite = self.SUITE + ("    def test_d(self):\n        import atexit\n"
                              "        atexit.register(print, 'OK 3 rows read')\n")
        out = self.stage("pytests.skipped_max=1\n", suite=suite)
        self.assertIn("FAIL pytests", out)
        self.assertIn("2 skipped, more than the 1 allowed", out)

    def test_a_tests_stdout_that_mimics_unittest_does_not_replace_its_count(self):
        # Buffered, a test's own "Ran 1 tests in" / "OK" lands after unittest's summary and was read as the verdict.
        suite = self.SUITE + "    def test_d(self):\n        print('Ran 1 tests in 0.1s\\n\\nOK')\n"
        env = {k: v for k, v in os.environ.items() if k != "PYTHONUNBUFFERED"}
        out = self.stage("pytests.skipped_max=1\n", suite=suite, env=env)
        self.assertIn("FAIL pytests", out)
        self.assertIn("Ran 4 tests, 2 skipped, more than the 1 allowed", out)

    def test_summary_shaped_text_written_after_the_summary_fails_the_shard(self):
        suite = self.SUITE + ("    def test_d(self):\n        import atexit\n"
                              "        atexit.register(print, 'Ran 1 tests in 0.1s\\n\\nOK')\n")
        out = self.stage("pytests.skipped_max=1\n", suite=suite)
        self.assertIn("FAIL pytests", out)
        self.assertIn("2 summary lines", out)

    def test_a_shard_that_exits_before_unittest_reports_fails_the_stage(self):
        files = {"test_one.py": self.SUITE,
                 "test_two.py": "import os, unittest\nclass X(unittest.TestCase):\n"
                                "    def test_x(self):\n        os._exit(0)\n"}
        out = self.stage("pytests.skipped_max=5\n", files=files, shards="test_one.py|REST")
        self.assertIn("FAIL pytests", out)
        self.assertIn("shard 2 (rc=0, no tests", out)

    def test_a_suite_that_runs_nothing_fails(self):
        empty = "import unittest\nclass E(unittest.TestCase):\n    pass\n"
        out = self.stage("pytests.skipped_max=5\n", files={"test_one.py": empty}, shards="test_one.py|REST")
        self.assertIn("FAIL pytests", out)
        self.assertIn("no tests ran", out)
        out = self.stage("pytests.skipped_max=5\n", files={"helper.py": empty}, shards="REST")
        self.assertIn("FAIL pytests", out)
        self.assertIn("no tests ran", out)

    def test_a_skip_reason_in_double_quotes_is_named_too(self):
        suite = self.SUITE.replace("'no rules text'", "\"the rules text isn't here\"")
        out = self.stage("pytests.skipped_max=1\n", suite=suite)
        self.assertIn("the rules text isn't here", out)

    ONE_SKIP = "import unittest\nclass U(unittest.TestCase):\n    def test_x(self):\n        self.skipTest('no jar')\n"
    PASSES = "import unittest\nclass V(unittest.TestCase):\n    def test_y(self):\n        pass\n"
    FAILS = "import unittest\nclass W(unittest.TestCase):\n    def test_z(self):\n        self.fail('broken')\n"

    def test_the_shards_tests_and_skips_are_summed_into_one_line(self):
        files = {"test_one.py": self.SUITE, "test_two.py": self.ONE_SKIP, "test_three.py": self.PASSES}
        out = self.stage("pytests.skipped_max=3\n", files=files, shards="test_one.py|test_two.py|REST")
        self.assertIn("PASS pytests Ran 5 tests OK, 3 skipped (at most 3 allowed; 3 shards;", out)
        out = self.stage("pytests.skipped_max=2\n", files=files, shards="test_one.py|test_two.py|REST")
        self.assertIn("3 skipped, more than the 2 allowed", out)

    def test_a_failing_shard_fails_the_stage(self):
        files = {"test_one.py": self.SUITE, "test_two.py": self.FAILS}
        out = self.stage("pytests.skipped_max=5\n", files=files, shards="test_one.py|REST")
        self.assertIn("FAIL pytests", out)
        self.assertIn("shard 2 (rc=1", out)

    def test_a_test_file_in_no_shard_or_a_named_file_that_is_gone_fails_the_stage(self):
        files = {"test_one.py": self.SUITE, "test_two.py": self.PASSES}
        out = self.stage("pytests.skipped_max=5\n", files=files, shards="test_one.py")
        self.assertIn("FAIL pytests", out)
        self.assertIn("> test_two.py", out)
        out = self.stage("pytests.skipped_max=5\n", files=files, shards="test_one.py|test_gone.py|REST")
        self.assertIn("test_gone.py(no such test file)", out)
        out = self.stage("pytests.skipped_max=5\n", files=files, shards="test_one.py|test_one.py test_two.py")
        self.assertIn("< test_one.py", out, "a file in two shards")

    def test_a_missing_allowance_fails_rather_than_allowing_any_number(self):
        self.assertIn("FAIL pytests", self.stage("floor.seed=42\n"))

    def test_a_temp_file_a_test_leaves_behind_fails_the_stage_by_name(self):
        # The disk filled with the tests' leftovers (2026-11-14): the stage's TMPDIR is its own, and must end empty.
        leaky = ("import tempfile, unittest\nclass L(unittest.TestCase):\n"
                 "    def test_l(self):\n        tempfile.mkdtemp(prefix='left-behind-')\n")
        out = self.stage("pytests.skipped_max=5\n", files={"test_one.py": self.PASSES, "test_two.py": leaky})
        self.assertIn("FAIL pytests", out)
        self.assertIn("left 1 entries in their TMPDIR", out)
        self.assertIn("left-behind-", out)
        tidy = leaky.replace("tempfile.mkdtemp(prefix='left-behind-')",
                             "import shutil; shutil.rmtree(tempfile.mkdtemp(prefix='left-behind-'))")
        out = self.stage("pytests.skipped_max=5\n", files={"test_one.py": self.PASSES, "test_two.py": tidy})
        self.assertIn("PASS pytests", out)


class JavatestsTmpGuardTest(unittest.TestCase):
    """The javatests stage gives its JVMs a java.io.tmpdir of the run's own and fails, naming them, on the entries
    left in it. The stage runs as the script has it, on a stub `java` that writes TestNG's results and the log lines
    the stage pins, and leaves a file in its java.io.tmpdir when asked to."""

    JAVA = r"""#!/bin/bash
tmp=""; out=""; prev=""
for a in "$@"; do
  case "$a" in -Djava.io.tmpdir=*) tmp="${a#-Djava.io.tmpdir=}";; esac
  [ "$prev" = "-d" ] && out="$a"; prev="$a"
done
mkdir -p "$out"
echo '<testng-results ignored="0" total="1" passed="1" failed="0" skipped="0">' > "$out/testng-results.xml"
echo '[OWNERSHIP] silent Forge-AI hooks: 0'
echo '[JEV] decisions-bridge-v4 ONE -> answer'
echo '[CLAUDE-CLI] claude-cli-bridge-v2 -> TOOL CALL answer'
echo '[TRANSCRIPT] transcript-v1 byte-equal'
[ -n "$LEAK" ] && touch "$tmp/left-behind-$RANDOM"
exit 0
"""

    def stage(self, leak):
        with tempfile.TemporaryDirectory() as d:
            spike = os.path.join(d, "overlay", "test", "java", "forge", "spike")
            os.makedirs(spike)
            for name in ("ATest", "KeywordSurfaceSweepTest"):
                with open(os.path.join(spike, name + ".java"), "w") as f:
                    f.write("class %s {\n    @Test\n    public void t() { }\n}\n" % name)
            os.makedirs(os.path.join(d, "classes", "forge", "spike"))
            open(os.path.join(d, "classes", "forge", "spike", "LlmSpikeGui.class"), "w").close()
            os.makedirs(os.path.join(d, "forge", "forge-gui-desktop"))
            java = os.path.join(d, "java")
            with open(java, "w") as f:
                f.write(self.JAVA)
            os.chmod(java, 0o755)
            with open(os.path.join(d, "x.expected"), "w") as f:
                f.write("ownership.silent_ai_strategic_max=0\n")
            open(os.path.join(d, "cp.txt"), "w").close()
            os.makedirs(os.path.join(d, "eval"))   # the stage deals its classes into shards with the real script
            for name in ("javatests_shards.py", "javatests_seconds.tsv"):
                shutil.copy(os.path.join(str(evalpath.EVAL), name), os.path.join(d, "eval"))
            out = os.path.join(d, "out")
            os.makedirs(out)
            script = ('D="$1"; REPO="$D"; OUT="$D/out"; FORGE="$D/forge"; OVERLAY="$D/overlay"; CLASSES="$D/classes"\n'
                      'JAVA="$D/java"; CP_FILE="$D/cp.txt"; EXPECTED="$D/x.expected"; LEDGER=x; ACC_JVM=""\n'
                      'ACCEPTANCE_JOBS=1; SWEEP_SHARDS=1\n'
                      'has_stage() { true; }; pass() { echo "PASS $*"; }; fail() { echo "FAIL $*"; }\n%s\n'
                      % stage_text("javatests"))
            env = dict(os.environ, LEAK="1" if leak else "")
            return subprocess.run(["bash", "-c", script, "x", d], check=True, stdout=subprocess.PIPE,
                                  universal_newlines=True, env=env).stdout

    def test_a_file_a_test_jvm_leaves_in_its_tmpdir_fails_the_stage_by_name(self):
        out = self.stage(leak=True)
        self.assertEqual(out.count("FAIL"), 1, out)
        self.assertIn("entries in their java.io.tmpdir", out)
        self.assertIn("left-behind-", out)

    def test_a_clean_run_passes(self):
        out = self.stage(leak=False)
        self.assertIn("PASS javatests 2/2 declared tests passed", out)
        self.assertNotIn("FAIL", out)


def cut(start_text, end_text, after=None):
    """The script's lines from the first starting with start_text (after the line holding `after`, if given) through
    the next line holding end_text."""
    with open(SCRIPT, encoding="utf-8") as f:
        lines = f.read().splitlines()
    first = next(i for i, l in enumerate(lines) if after in l) if after else 0
    start = next(i for i in range(first, len(lines)) if lines[i].strip().startswith(start_text))
    end = next(i for i in range(start, len(lines)) if end_text in lines[i])
    return "\n".join(lines[start:end + 1])


class GateBranchTest(unittest.TestCase):
    """Two gates added to stages that need a JVM: each branch is cut out of the script and run on a stub."""

    def run_cut(self, body, d, *args):
        script = 'pass() { echo "PASS $*"; }; fail() { echo "FAIL $*"; }\n%s\n' % body
        return subprocess.run(["bash", "-c", script, "x", d, *args], check=True, stdout=subprocess.PIPE,
                              universal_newlines=True).stdout

    def test_a_missing_ownership_pin_fails_javatests_instead_of_turning_the_check_off(self):
        body = cut('OWN="$(grep', "else pass javatests")
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, "javatests.log"), "w") as f:
                f.write("[OWNERSHIP] silent strategic: 0\n] decisions-bridge-v4 ONE -> answer\n"
                        "] claude-cli-bridge-v2 -> TOOL CALL answer\n[TRANSCRIPT] transcript-v1 byte-equal\n")
            pre = 'OUT="$1"; EXPECTED="$2"; T=5; F=0; S=0; DECLARED=5; RES=r\n'
            outs = {}
            for name, text in (("absent", "floor.seed=42\n"), ("pinned", "ownership.silent_ai_strategic_max=0\n")):
                exp = os.path.join(d, name + ".expected")
                with open(exp, "w") as f:
                    f.write(text)
                outs[name] = self.run_cut(pre + body, d, exp)
        self.assertIn("FAIL javatests", outs["absent"])
        self.assertIn("no ownership.silent_ai_strategic_max pin", outs["absent"])
        self.assertIn("PASS javatests", outs["pinned"])

    def test_turnchat_fails_when_the_defect_analyzer_fails(self):
        body = cut('VERDICT="$(python3 -', "pass turnchat", after="if has_stage turnchat")
        with tempfile.TemporaryDirectory() as d:
            sdir = os.path.join(d, "server")
            os.makedirs(sdir)
            rows = [{"t": "decision", "tier": "smart", "answer_via": "tool"}] * 10 + [
                {"t": "game", "turn_chat": True, "turn_chat_version": "turn-chat-v2", "one_chat_version": "one-chat-v4"}]
            with open(os.path.join(d, "game-42-1.jsonl"), "w") as f:
                f.write("".join(json.dumps(r) + "\n" for r in rows))
            with open(os.path.join(sdir, "fake_requests.jsonl"), "w") as f:
                f.write(json.dumps({"earlier_turn_note": True, "assistant_messages": 2}) + "\n")
            with open(os.path.join(d, "game.log"), "w") as f:
                f.write("a clean game\n")
            pre = 'dir="$1"; sdir="$2"; ARC="$3"\n'
            clean = self.run_cut(pre + body, d, sdir, "0")
            failed = self.run_cut(pre + body, d, sdir, "1")
        self.assertIn("PASS turnchat", clean)
        self.assertIn("FAIL turnchat", failed)
        self.assertIn("defect_analyzer rc=1", failed)

class ParallelPoolTest(unittest.TestCase):
    """A full run feeds the stages after compile to a pool (POOL_UNITS), and starts pytests beside the build: every
    stage in ALL_STAGES must be run by exactly one of them, the build stages, or nothing would say it was left out."""

    def test_every_stage_is_in_exactly_one_unit(self):
        import re
        text = open(SCRIPT, encoding="utf-8").read()
        stages = re.search(r'^ALL_STAGES="([^"]+)"', text, re.M).group(1).split()
        units = re.search(r'POOL_UNITS="(javatests[^"]+)"', text).group(1).split()
        pooled = [s for u in units for s in u.split("+")]
        ran = ["preflight", "classpath", "compile", "pytests"] + pooled
        self.assertEqual(sorted(ran), sorted(stages), "a stage in no unit, or in two")
        self.assertEqual(units[0], "javatests+surfaces", "surfaces reads javatests' output: one unit, javatests first")


if __name__ == "__main__":
    unittest.main()
