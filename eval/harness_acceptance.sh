#!/bin/bash
# Reproducible harness acceptance suite (docs/harness/ACCEPTANCE.md; completion gate G10).
#
#   bash eval/harness_acceptance.sh                 # every stage
#   STAGES="compile javatests" bash eval/harness_acceptance.sh
#   OUT=/path bash eval/harness_acceptance.sh        # where evidence goes (default runs/harness-acceptance/<utc>)
#   ACCEPTANCE_JOBS=1 bash eval/harness_acceptance.sh   # every stage in one process, one after another
#
# A full run starts the Python suite beside the build, compiles once, then feeds the later stages to a pool of child
# runs, longest first (OUT/part-<unit>, merged into OUT/summary.txt); the Java tests run as SWEEP_SHARDS + MAIN_SHARDS
# JVMs (docs/harness/ACCEPTANCE.md).
#
# Stages, cheapest first (each writes its evidence under $OUT and a PASS/FAIL line to $OUT/summary.txt):
#   preflight  no live game JVMs, JDK 17, Forge checkout at the FORGE_COMMIT pin, decks present
#   classpath  offline Maven dependency classpath (module target/classes FIRST, then jars); Forge tree untouched; a failed mvn fails it
#   compile    overlay main+test sources and the engine patches applied to the pinned originals
#              (eval/engine_patches.py; one that does not apply fails) -> $OUT/classes with javac --release 17
#              (the checkout is never rebuilt), and $OUT/overlay-sha.txt, the overlay hash compiled
#              (puzzle_baselines.Build refuses another)
#   javatests  every *Test.java in the overlay via TestNG, MEMORY_TOOLS=1 and EVAL_OUT unset; fails on any
#              failure OR skip, and when the number of tests RUN differs from the number DECLARED (a runner that
#              matches no tests reports a green nothing -- that happened once with `make jtest`), and when anything
#              is left in the JVMs' java.io.tmpdir ($OUT/javatests-tmp) at the end (forge/spike/TestTmp.java)
#   surfaces   every engine hook the seat answers (ledger kind strategic/payment) was reached by a test that asked
#              the model (the javatests JVM records each decision row's hooks), and every way the engine lists to
#              play a card (AlternativeCost, OptionalCost) was played by a test; eval/surface_gaps.txt and
#              eval/play_gaps.txt may only shrink
#   pytests    every eval/tests/test_*.py through python3 -m unittest, in shards run side by side (PYTEST_SHARDS:
#              each file in exactly one, or the stage fails); eval/tests/test_script_suites.py runs the script-style
#              files (module-level test_ functions, no TestCase: test_aggregate, test_seed_policy, ...) in it; fails
#              on any failing shard, on no unittest verdict line, on more skips (summed) than pytests.skipped_max,
#              and when anything is left in the tests' TMPDIR ($OUT/pytests-tmp) at the end (eval/tests/module_tmp.py)
#   canary     seed-42 floor/floor and random/random games on the freshly compiled classes; asserts the JVM
#              actually loaded THIS build (class-load log), the pinned winner/turns/decision counts, and every
#              eval/defect_analyzer.py hard invariant (docs/STANDARDS.md section 4)
#   commander  two four-seat Commander games on Forge precons (GAME_FORMAT=commander PLAYERS=4, MultiSeat.java), four
#              Forge AI seats, then a random seat among three: the pinned winner, turns, decision count and each
#              seat's place, and every eval/defect_analyzer.py hard invariant
#   gaming     empty-reply and garbage-reply LLM seats vs Forge AI must not beat the floor seat (seed 42); so must
#              one whose provider answers 402 to every call, and its game line counts the decisions lost to the
#              dead bridge, aggregate.py scores it invalid and defect_analyzer.py fails it on that invariant alone
#              (issue #369); the empty and garbage seats, whose model answered, count none
#   faketool   one MEMORY_TOOLS=1 game with the LLM seat on a loopback fake model (eval/fake_model_server.py):
#              real OpenRouter transport + parsing, memory tool round trips, one forced request timeout, no
#              Authorization header on the wire, analyzer gates, provenance stamped as loopback
#   faithful   the same loopback game under CONTEXT_PROFILE=v4-faithful: viewer-aware renderer in a real game,
#              no per-message legend (v24), menu options and state sharing seat handles, no legacy engine-id leak
#   nativetool a loopback game on the STANDARD tool protocol (native function calling, on by default):
#              tools sent as function definitions, real tool-call turns served through the same executor
#              and budget, the text grammar never sent. faketool/faithful/rules pin NATIVE_TOOLS=0: they
#              are the regression tests of the text-grammar fallback.
#   nativerefuse a loopback game whose provider answers 404 "no endpoints support tool use" to any request
#              carrying tools: each bridge drops to the text grammar after ONE refusal, the game line says
#              so, the seat keeps its lookups through the text loop, and nothing falls back to the Forge AI
#   answertool a loopback game on the default DECISION protocol (AnswerTool): every decision is answered
#              by calling `answer` (schema built from its legal values), lookups and `set_plan` share the
#              conversation, one out-of-range answer is corrected in the same conversation; no decision
#              read from text, none lost, tool_choice always auto, the game line stamps answer_tool
#   cacheorder the answertool game under CONTEXT_PROFILE=v5-cache: each first-round message opens with an append-only
#              record that is a byte prefix of the seat's next message (eval/prefix_stability.py), the archive lines
#              after it, no REVEALS TO YOU block, the cache order's observation version stamped and announced
#   lookahead  a loopback game with LOOKAHEAD=1 and the fake server in --policy simulate: the real
#              PlayerLookahead.previewCast path runs (preview + re-ask), at least one targeting preview is
#              produced, and no AI fallback occurs
#   rules      a loopback game with RULES_TOOL=1 + MEMORY_TOOLS=1: the real RulesTool lookup runs end to
#              end (fake server asks `RULES SEARCH`), the game stamps rules_tool provenance, every prompt
#              carries the RULES grammar, and no single result exceeds the page cap (context-bound)
#   turnchat   a loopback game with TURN_CHAT=1: every request a valid tool-call sequence, the turn's earlier
#              decisions carried as their calls, results and reasoning, never as text
#   lines      a written solution (eval/puzzles/hard/h_1.pzl, its [solution] section) played by the model seat
#              (ScriptBridge) through puzzle_baselines.py line must solve with every line played; the same line
#              with one pick misspelt must drift and exit 1, never be guessed into a solve
#   scoring    end to end: one open puzzle on the loopback model through puzzle_solve.py, scored as a pilot by
#              puzzle_score.py; one mirror panel cell (random pilot) through run_batch.py --panel, scored by
#              panel_score.py with no version, condition, deck-pin or gate problem
#   jev        a jev: seat (DecisionsBridge) on the loopback Decisions server (eval/fake_decisions_server.py,
#              seeded random answers): one open puzzle through puzzle_solve.py and one short game against the
#              floor seat; every request reached the stub whole (state and typed questions, no key), every
#              asked decision came back as an `answer` call, the bridge version is stamped on both rows, and
#              every decision the bridge did not ask is counted with its reason
#   gauntlet   the keyword gauntlet (eval/keyword_gauntlet.sh, default `first` policy) on this run's own build,
#              a fixed third of its decks (kw00, kw03, ..., kw27: 10 fake-model games); passes when eval/gauntlet_scan.py finds no defect (the
#              full tier only: the acceptance games had missed the untested plays' 1,740 failed tries)
#
# SCRIPTING RULES (a broken gate reports PASS, which is worse than no gate): absolute paths; no `declare -A`
# (macOS bash 3.2); never `grep -c X f || echo 0`; assert the build under test is the build that ran.
# ALSO: the verdict heredocs live inside `$( ... )`, and bash 3.2 scans for the closing paren BEFORE it
# parses the heredoc, so an unbalanced quote — including one apostrophe in a body comment — breaks the
# WHOLE file. Keep heredoc bodies free of `'` and backticks (a pattern backtick escapes as \x60,
# per issue #219). (Cost me a debugging session; do not "fix" it by quoting.)
set -u

REPO="$(cd "$(dirname "$0")/.." && pwd)"
FORGE="${FORGE_HOME:-$HOME/code/forge}"
JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
# Off the Mac the Homebrew default does not exist: take the JDK that javac on PATH belongs to.
if [ ! -x "$JAVA_HOME/bin/javac" ] && command -v javac >/dev/null 2>&1; then
  JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
fi
JAVA="$JAVA_HOME/bin/java"; JAVAC="$JAVA_HOME/bin/javac"
# Exported: python children (eval/puzzles/puzzle_baselines.py launches the JVM via os.environ["JAVA"]; #221).
export JAVA_HOME JAVA
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT="${OUT:-$REPO/runs/harness-acceptance/$STAMP}"
ALL_STAGES="preflight classpath compile javatests surfaces pytests canary commander gaming faketool faithful lookahead nativetool nativerefuse answertool cacheorder turnchat rules lines scoring jev gauntlet"
# The tier (eval/acceptance_tiers.py; docs/harness/ACCEPTANCE.md, "Tiers"): TIER=check, the default, runs the build,
# the fast tests, both canaries and the scored default path, plus what the changed paths need (against ACC_BASE, default
# origin/main); TIER=full runs every stage and test. An explicit STAGES runs those stages with every test (TIER=custom).
# A child run of the pool inherits the parent's choice through the exported variables.
if [ -z "${ACC_CHILD:-}" ]; then
  if [ -z "${STAGES:-}" ]; then
    TIER="${TIER:-check}"
    case "$TIER" in check|full) ;; *) echo "TIER='$TIER' is check or full" >&2; exit 2;; esac
    TIER_PLAN="$(cd "$REPO" && python3 eval/acceptance_tiers.py plan --tier "$TIER" --base "${ACC_BASE:-origin/main}")" || exit 2
    eval "$TIER_PLAN"
    STAGES="$TIER_STAGES"
    [ -z "$JAVA_SLOW$PY_SLOW" ] && [ "$STAGES" = "$ALL_STAGES" ] && TIER=full
  else
    TIER=custom; JAVA_SLOW=""; PY_SLOW=""; SWEEP_SMOKE_OF=0
  fi
  export TIER JAVA_SLOW PY_SLOW SWEEP_SMOKE_OF
fi
JAVA_SLOW="${JAVA_SLOW:-}"; PY_SLOW="${PY_SLOW:-}"; SWEEP_SMOKE_OF="${SWEEP_SMOKE_OF:-0}"; TIER="${TIER:-custom}"
STAGES="${STAGES:-$ALL_STAGES}"
EXPECTED="$REPO/eval/harness_acceptance.expected"
# The harness epoch every played stage's game line must carry: one pin, moved WITH LlmSpikeGui.HARNESS_EPOCH (the
# stages read it from the environment).
export HARNESS_EPOCH_PIN="harness-epoch-122"
OVERLAY="$REPO/forge-overlay/forge-gui-desktop/src"
LEDGER="$REPO/docs/harness/controller-ownership.tsv"
DECK_A_FILE="$REPO/eval/decks/grixis-reanimator.txt"
DECK_B_FILE="$REPO/eval/decks/mardu-energy.txt"
GAME_CAP_MS="${GAME_CAP_MS:-900000}"
mkdir -p "$OUT"
# The JVM resolves symlinks (notably macOS /tmp -> /private/tmp) in class-load
# sources. Compare physical paths so a valid isolated build is recognized.
OUT="$(cd "$OUT" && pwd -P)"
SUMMARY="$OUT/summary.txt"
: > "$SUMMARY"
# Which commit this run tested, and how many files differed from it (scripts/pr_format.py record-acceptance reads it).
# Outside a git repository it says "unknown", which record-acceptance refuses.
if [ -z "${ACC_CHILD:-}" ]; then
  ACC_HEAD="$(git -C "$REPO" rev-parse HEAD 2>/dev/null || echo unknown)"
  ACC_DIRTY="$(git -C "$REPO" status --porcelain 2>/dev/null | wc -l | tr -d ' ')"
  [ "$ACC_HEAD" = unknown ] && ACC_DIRTY=unknown
  printf '%s\n%s\n' "$ACC_HEAD" "$ACC_DIRTY" > "$OUT/head.txt"
  # The tier and the stages it ran (scripts/pr_format.py record-acceptance records them; pr_merge.sh reads them), and
  # the worktree compiled, so a run's evidence names what it built.
  # java_slow / py_slow: the test classes and files this run left out, which the gate compares with what the PR's
  # paths allow to be left out (scripts/pr_format.py record-acceptance).
  printf 'tier=%s\nstages=%s\nrepo=%s\njava_slow=%s\npy_slow=%s\n' "$TIER" "$STAGES" "$REPO" "$JAVA_SLOW" "$PY_SLOW" > "$OUT/tier.txt"
  echo "tier $TIER: $STAGES (worktree $REPO)"
  case "$ACC_DIRTY" in 0) ;; *) echo "$ACC_DIRTY uncommitted changes: this run cannot be recorded" ;; esac
fi
FAILED=0

say()  { echo "[$(date -u +%H:%M:%S)] $*"; }
pass() { echo "PASS $1: $2" | tee -a "$SUMMARY"; }
fail() { echo "FAIL $1: $2" | tee -a "$SUMMARY"; FAILED=1; }
# Canary pins can differ by OS: the same commit plays seed 42 to a different count on Linux than on
# the reference Mac (see the expectations file). A "<os>.<key>" line wins over the plain "<key>".
PLATFORM="$(uname -s | tr '[:upper:]' '[:lower:]')"
want() { # $1 key -> value from the expectations file
  # A key written twice prints DUPLICATE, which matches no outcome: a re-pin appended under the old
  # line must fail the run, not be silently ignored.
  awk -F= -v k="$1" -v pk="$PLATFORM.$1" '$1==pk {p=$2; np++} $1==k {v=$2; n++}
    END {if (np) print (np>1 ? "DUPLICATE" : p); else print (n>1 ? "DUPLICATE" : v)}' "$EXPECTED"
}
pinset() { # $1 arm -> which pins the canary is checked against
  # want() looks each key up on its own, so an OS pin set missing one outcome key would be checked
  # against a mix of OS and plain values while the label said "<os> pins" (#113): that is PARTIAL.
  local k have="" miss=""
  for k in winner turns decisions; do
    if grep -q "^$PLATFORM\.$1\.$k=" "$EXPECTED"; then have="$have $k"; else miss="$miss $k"; fi
  done
  if [ -z "$have" ]; then echo "plain (Mac) pins"
  elif [ -z "$miss" ]; then echo "$PLATFORM pins"
  else echo "PARTIAL $PLATFORM pins (has:$have; missing:$miss)"; fi
}
# md5 is macOS, md5sum is Linux. With neither, both sides of a comparison would hash to "" and the
# gate would pass on anything; an exit inside $( ) does not stop this script, so the caller checks.
digest() {
  if command -v md5 >/dev/null 2>&1; then md5
  elif command -v md5sum >/dev/null 2>&1; then md5sum | cut -d" " -f1; fi
}
has_stage() { case " $STAGES " in *" $1 "*) return 0;; *) return 1;; esac; }
# A stage list that names no real stage ran nothing and still printed PASS (`STAGES=compile,javatests`
# is one unknown name). Every name must be a stage this script runs.
for _s in $STAGES; do
  case " $ALL_STAGES " in
    *" $_s "*) ;;
    *) echo "unknown stage '$_s' (STAGES is space-separated: STAGES=\"compile javatests\")" >&2; exit 2;;
  esac
done

ADDOPENS="--add-opens java.desktop/java.beans=ALL-UNNAMED --add-opens java.desktop/javax.swing.border=ALL-UNNAMED \
--add-opens java.desktop/javax.swing.event=ALL-UNNAMED --add-opens java.desktop/sun.swing=ALL-UNNAMED \
--add-opens java.desktop/java.awt.image=ALL-UNNAMED --add-opens java.desktop/java.awt.color=ALL-UNNAMED \
--add-opens java.desktop/sun.awt.image=ALL-UNNAMED --add-opens java.desktop/javax.swing=ALL-UNNAMED \
--add-opens java.desktop/java.awt=ALL-UNNAMED --add-opens java.desktop/java.awt.font=ALL-UNNAMED \
--add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED \
--add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.text=ALL-UNNAMED \
--add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED \
--add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/java.math=ALL-UNNAMED \
--add-opens java.base/java.util.concurrent=ALL-UNNAMED --add-opens java.base/java.net=ALL-UNNAMED"

# ---------------------------------------------------------------- preflight
if has_stage preflight; then
  ok=1
  # Match only the HARNESS's own game JVMs (forge.spike.LlmSpike*), not every Java process on the
  # machine: the old `pgrep -x java` also flagged the user's IDE, Gradle daemon or Minecraft and
  # failed a perfectly idle machine.
  if pgrep -f 'forge\.spike\.LlmSpike' >/dev/null 2>&1; then fail preflight "harness game JVMs are live; never build or measure while games run"; ok=0; fi
  [ -x "$JAVA" ] && [ -x "$JAVAC" ] || { fail preflight "JDK 17 not found at $JAVA_HOME"; ok=0; }
  [ -d "$FORGE/forge-gui-desktop/target/classes" ] || { fail preflight "engine classes missing: $FORGE/forge-gui-desktop/target/classes (build the pinned checkout once)"; ok=0; }
  PIN="$(cat "$REPO/FORGE_COMMIT" 2>/dev/null)"; CUR="$(git -C "$FORGE" rev-parse HEAD 2>/dev/null || echo unknown)"
  if [ "$PIN" != "$CUR" ]; then fail preflight "Forge checkout $CUR is not the pinned engine $PIN (results would not be comparable)"; ok=0; fi
  for f in "$DECK_A_FILE" "$DECK_B_FILE" "$EXPECTED" "$LEDGER"; do [ -f "$f" ] || { fail preflight "missing $f"; ok=0; }; done
  command -v python3 >/dev/null || { fail preflight "python3 missing"; ok=0; }
  # The rules text is Wizards' and not in the repository; the rules stage and the Java tests read it.
  python3 "$REPO/eval/fetch_comp_rules.py" >/dev/null || { fail preflight "no Comprehensive Rules text (eval/fetch_comp_rules.py)"; ok=0; }
  if [ "$ok" = 1 ]; then
    JV="$("$JAVA" -version 2>&1 | head -1)"
    pass preflight "engine $CUR, $JV, decks + ledger + expectations present, no live JVMs"
  fi
fi

# ---------------------------------------------------------------- early pytests
# The Python suite reads no compiled class: in a run side by side it starts here, beside the classpath and compile
# stages, as the first child (OUT/part-pytests/); the parallel section below collects it with the others.
ACCEPTANCE_JOBS="${ACCEPTANCE_JOBS:-4}"
case "$ACCEPTANCE_JOBS" in ''|*[!0-9]*|0) echo "ACCEPTANCE_JOBS='$ACCEPTANCE_JOBS' must be a number >= 1" >&2; exit 2;; esac
# Run side by side, each JVM is held to one core's worth of GC and compiler threads: four games then take 69 s,
# not 78, and the games replay identically (seed 42 floor mirror: A in 108 either way).
ACC_JVM=""; [ "$ACCEPTANCE_JOBS" -gt 1 ] && ACC_JVM="-XX:ActiveProcessorCount=1"; export ACC_JVM
# A run side by side is bound by the CPU all its JVMs use, and a JVM that runs briefly spends much of it compiling
# with C2 (a 20-decision loopback game: 19 s of CPU, 12 s with C1 only, the same outcome). ACC_C1 holds such a JVM
# to C1: the Java tests' main shards and the short loopback games (play()). The long games (the canaries, faketool,
# faithful, rules, nativerefuse) and the keyword sweep keep C2, which costs them less CPU (docs/harness/ACCEPTANCE.md,
# "Timing"). A JIT flag changes no outcome; the --add-opens and -D flags stay the launchers' own.
ACC_C1=""; [ "$ACCEPTANCE_JOBS" -gt 1 ] && ACC_C1="-XX:TieredStopAtLevel=1"; export ACC_C1
EARLY_JOBS=""; EARLY_PIDS=""
# A pool child's exit status, as the child itself wrote it to <part>.rc. `wait` alone is not enough: when bash has
# already dropped a finished child's status (its PID reused among the many short processes a run starts), `wait`
# returns 127 for a child that passed (an acceptance run failed "part-commander exited 127" on a PASS log). Wait's
# own status counts only when the child wrote no file (it was killed before its last line).
# It sets JOIN_RC instead of printing: called inside $( ), `wait` would run in a subshell whose children these are not,
# return at once, and the join would read the parts before they finish.
join_rc() { # $1 pid  $2 part dir -> JOIN_RC
  wait "$1"; JOIN_RC=$?
  if [ -s "$2.rc" ]; then JOIN_RC="$(cat "$2.rc")"; fi
}
if [ -z "${ACC_CHILD:-}" ] && [ "$ACCEPTANCE_JOBS" -gt 1 ]; then
  rm -rf "$OUT"/part-* "$OUT"/part[0-9]*
  if has_stage pytests; then
    say "parallel: part-pytests runs pytests (beside the build)"
    ( ACC_CHILD=1 STAGES=pytests OUT="$OUT/part-pytests" bash "$0" >"$OUT/part-pytests.log" 2>&1; echo $? >"$OUT/part-pytests.rc" ) &
    EARLY_PIDS="$!"; EARLY_JOBS="$!:$OUT/part-pytests:pytests"
  fi
fi

# ---------------------------------------------------------------- classpath
CP_FILE="$OUT/classpath.txt"
if has_stage classpath; then
  DEPS="$OUT/deps.txt"
  # The dependency classpath depends only on the checkout's commit and its poms (Maven runs offline), so a passing
  # Maven run is kept under that key (HARNESS_CLASSPATH_CACHE, "" for none) and reused while every entry it names
  # still exists: about 6 s a run. A checkout that is not a git work tree is never cached.
  CP_CACHE_DIR="${HARNESS_CLASSPATH_CACHE-${XDG_CACHE_HOME:-$HOME/.cache}/spike-eval}"
  CP_KEY=""
  # Only a checkout that is its own git work tree: a directory inside another repository would read that one's HEAD.
  if [ -n "$CP_CACHE_DIR" ] && FORGE_HEAD="$(git -C "$FORGE" rev-parse HEAD 2>/dev/null)" \
     && [ "$(cd "$(git -C "$FORGE" rev-parse --show-toplevel 2>/dev/null)" 2>/dev/null && pwd -P)" = "$(cd "$FORGE" && pwd -P)" ]; then
    CP_KEY="$( { echo "$FORGE_HEAD"; cat "$REPO/FORGE_COMMIT" 2>/dev/null
                 (cd "$FORGE" && find . -maxdepth 2 -name pom.xml | LC_ALL=C sort) | while read -r p; do
                   echo "== $p"; cat "$FORGE/$p"; done; } | digest)"
  fi
  CP_CACHED="${CP_KEY:+$CP_CACHE_DIR/deps-$CP_KEY.txt}"
  if [ -n "${HARNESS_DEPS_FILE:-}" ] && [ -f "$HARNESS_DEPS_FILE" ]; then
    cp "$HARNESS_DEPS_FILE" "$DEPS"
  elif [ -n "$CP_CACHED" ] && [ -s "$CP_CACHED" ] && tr ':' '\n' < "$CP_CACHED" | while IFS= read -r e || [ -n "$e" ]; do
         [ -z "$e" ] || [ -e "$e" ] || exit 1; done; then
    cp "$CP_CACHED" "$DEPS"
    CP_REUSED=" (reused: $CP_CACHED)"
  else
    # Two guards, because target/ is gitignored in the checkout: git status catches source edits,
    # and a mtime marker catches ANY file Maven writes under the engine's target/ trees (a rebuild
    # of the pinned classes would be invisible to git and must fail this stage). The marker is dated two
    # seconds back, so a file Maven writes in the marker's own second is newer than it on any clock.
    BEFORE="$(git -C "$FORGE" status --porcelain 2>/dev/null | digest)"
    MARK="$OUT/.mvn-marker"; touch "$MARK"
    python3 -c 'import os, sys, time; t = time.time() - 2; os.utime(sys.argv[1], (t, t))' "$MARK"
    # A reused OUT keeps an earlier run's deps.txt: Maven failing now must not pass on that one.
    rm -f "$DEPS"
    ( cd "$FORGE" && mvn -o -q -pl forge-gui-desktop -am dependency:build-classpath -Dmdep.outputFile="$DEPS" -Dmdep.includeScope=test ) >"$OUT/mvn-classpath.log" 2>&1
    MVN_RC=$?
    # A fresh machine's ~/.m2 holds what the Forge build fetched, which does not include the dependency plugin: the
    # offline run then fails with NoPluginFoundForPrefix on every first acceptance (cloud container of 2026-12-19).
    # That one case is run again online, once; it fetches the plugin and builds nothing.
    if [ "$MVN_RC" != 0 ] && grep -q 'NoPluginFoundForPrefix' "$OUT/mvn-classpath.log"; then
      say "classpath: the dependency plugin is not in ~/.m2; fetching it once (online)"
      ( cd "$FORGE" && mvn -q -nsu -pl forge-gui-desktop -am dependency:build-classpath -Dmdep.outputFile="$DEPS" -Dmdep.includeScope=test ) >"$OUT/mvn-classpath.log" 2>&1
      MVN_RC=$?
    fi
    [ "$MVN_RC" = 0 ] || fail classpath "mvn dependency:build-classpath exited $MVN_RC (see $OUT/mvn-classpath.log): $(tail -1 "$OUT/mvn-classpath.log" | cut -c1-200)"
    AFTER="$(git -C "$FORGE" status --porcelain 2>/dev/null | digest)"
    CP_OK=1
    if [ -z "$BEFORE" ]; then fail classpath "no md5 or md5sum on PATH: cannot check the Forge working tree"; CP_OK=0
    elif [ "$BEFORE" != "$AFTER" ]; then fail classpath "mvn dependency:build-classpath changed the Forge working tree"; CP_OK=0; fi
    TOUCHED="$(find "$FORGE"/forge-*/target -type f -newer "$MARK" 2>/dev/null | head -3)"
    [ -z "$TOUCHED" ] || { fail classpath "Maven wrote into the engine's target/ trees (pinned classes may have been rebuilt): $TOUCHED"; CP_OK=0; }
    # Kept only from a run that passed every guard; written whole, then renamed, so a reader never sees half a file.
    if [ "$MVN_RC" = 0 ] && [ "$CP_OK" = 1 ] && [ -n "$CP_CACHED" ] && [ -s "$DEPS" ] && mkdir -p "$CP_CACHE_DIR" 2>/dev/null; then
      cp "$DEPS" "$CP_CACHED.$$" && mv -f "$CP_CACHED.$$" "$CP_CACHED"
    fi
  fi
  if [ "${MVN_RC:-0}" != 0 ]; then :   # named above
  elif [ -s "$DEPS" ]; then
    # A build carries every class it plays: the five module class trees are copied into OUT and the classpath names
    # the copies, so a game or test from this OUT loads no class from the checkout, whose target/ another agent's
    # mvn may rewrite (run_batch.GameBuild checks the class-load log). forge-home.txt names the checkout (its res/,
    # card scripts included, is still read from it at run time) and its HEAD.
    ENG="$OUT/engine-classes"; rm -rf "$ENG"; mkdir -p "$ENG"; MODS=""; MISSING=""; T0="$(date +%s)"
    for m in forge-gui-desktop forge-core forge-game forge-ai forge-gui; do
      if [ -d "$FORGE/$m/target/classes" ] && cp -R "$FORGE/$m/target/classes" "$ENG/$m"; then MODS="$MODS$ENG/$m:"
      else MISSING="$MISSING $m"; fi
    done
    # The checkout's own forge/spike classes are whatever overlay `install.sh` + `mvn` last built there, perhaps
    # another worktree's. This run compiles its overlay itself, so they are dropped: a class this overlay no longer
    # has then fails the compile instead of resolving to the stale copy, and no run needs an install first.
    rm -rf "$ENG"/*/forge/spike
    COPY="$(du -sm "$ENG" | cut -f1) MB of module classes copied in $(( $(date +%s) - T0 )) s"
    printf '%s\n%s\n' "$(cd "$FORGE" && pwd -P)" "$(git -C "$FORGE" rev-parse HEAD 2>/dev/null)" > "$OUT/forge-home.txt"
    printf '%s%s' "$MODS" "$(cat "$DEPS")" > "$CP_FILE"
    N="$(tr ':' '\n' < "$CP_FILE" | wc -l | tr -d ' ')"
    if [ -n "$MISSING" ]; then fail classpath "no built classes for$MISSING in $FORGE (build the checkout once)"
    elif tr ':' '\n' < "$CP_FILE" | grep -q 'testng'; then pass classpath "$N entries (module classes first, copied: $COPY), TestNG present${CP_REUSED:-}"
    else fail classpath "TestNG not on the dependency classpath"; fi
  else
    fail classpath "could not build the offline dependency classpath (see $OUT/mvn-classpath.log)"
  fi
fi
[ -f "$CP_FILE" ] || CP_FILE="${HARNESS_CLASSPATH_FILE:-$CP_FILE}"

# ---------------------------------------------------------------- compile
CLASSES="${ACC_BUILD:-$OUT}/classes"   # a child run (below) shares the parent's compiled classes
if has_stage compile; then
  if [ ! -f "$CP_FILE" ]; then fail compile "no classpath file ($CP_FILE)"; else
    # overlay-sha.txt: the overlay these classes were compiled from (run_batch.py's overlay_sha), hashed before and
    # after javac (a source edited meanwhile leaves classes of either version, so the stage fails); puzzle_baselines.
    # Build runs only a build whose hash is the checkout's. Written on a pass only.
    overlay_sha() { python3 "$REPO/eval/benchmark_version.py" --overlay-sha --forge "$FORGE"; }
    SRC_SHA_FILE="$(dirname "$CLASSES")/overlay-sha.txt"; rm -f "$SRC_SHA_FILE"
    SRC_SHA="$(overlay_sha)"
    rm -rf "$CLASSES"; mkdir -p "$CLASSES"
    # The engine patches (engine-patches/) applied to the pinned originals, compiled with the overlay so the patched
    # classes come first, as the checkout build would have them. A patch that does not apply fails the stage.
    ENGINE_SRC="$OUT/patched-engine"; rm -rf "$ENGINE_SRC"
    python3 "$REPO/eval/engine_patches.py" apply --forge "$FORGE" --out "$ENGINE_SRC" >"$OUT/engine_patches.log" 2>&1; PRC=$?
    "$JAVAC" --release 17 -encoding UTF-8 -proc:none -nowarn -cp "$(cat "$CP_FILE")" -d "$CLASSES" \
      "$OVERLAY"/main/java/forge/spike/*.java "$OVERLAY"/test/java/forge/spike/*.java \
      $(find "$REPO/forge-overlay" -path '*/src/main/java/*' -name '*.java' -not -path '*/forge/spike/*') \
      $(find "$ENGINE_SRC" -name '*.java' 2>/dev/null) \
      $(find "$OVERLAY/test/java/forge/harnessenv" -name '*.java' 2>/dev/null) \
      >"$OUT/javac.log" 2>&1
    RC=$?
    NC="$(find "$CLASSES" -name '*.class' | wc -l | tr -d ' ')"
    # The checkout build (checkstyle) rejects unused and duplicate imports; this javac does not.
    python3 "$REPO/eval/java_imports.py" "$OVERLAY" >"$OUT/java_imports.log" 2>&1; IRC=$?
    if [ $PRC -ne 0 ]; then fail compile "engine patches do not apply: $(tail -3 "$OUT/engine_patches.log" | tr '\n' ' ')"
      rm -rf "$CLASSES"   # as below: no later stage runs on an engine without its patches
    elif [ $RC -ne 0 ] || [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail compile "javac rc=$RC (see $OUT/javac.log)"
      # javac still writes the classes of the files that compiled. Left there, every later stage ran on that partial
      # build for minutes and failed for reasons that hid this one: with no classes each fails at once, on the build.
      rm -rf "$CLASSES"
    elif [ -z "$SRC_SHA" ] || [ "$(overlay_sha)" != "$SRC_SHA" ]; then fail compile "no overlay hash, or overlay sources changed during the compile (was ${SRC_SHA:-none}): compile again"
    elif [ $IRC -ne 0 ]; then fail compile "imports the Forge checkout build rejects: $(head -3 "$OUT/java_imports.log" | tr '\n' ' ')"
    else echo "$SRC_SHA" > "$SRC_SHA_FILE"
      pass compile "$NC classes from overlay sources $SRC_SHA, $(grep -c '^patched ' "$OUT/engine_patches.log") engine patches (isolated dir; checkout untouched); imports clean"; fi
  fi
fi

# ---------------------------------------------------------------- parallel
# Every stage after compile is independent: each writes only under its own directory, and each fake model server
# takes a free port. So a full run spreads them over child runs of this script (OUT/part-<unit>/) that share the
# compiled classes and the classpath. A unit is one stage, or javatests with the surfaces stage that reads its output;
# the Python suite, which needs no compiled class, started after preflight. The units are fed to a pool of
# ACCEPTANCE_POOL children, longest first (timing: docs/harness/ACCEPTANCE.md), so the last to finish are short and no
# core idles while one long stage runs alone. ACCEPTANCE_JOBS=1 runs every stage in this process, one after another.
if [ -z "${ACC_CHILD:-}" ] && [ "$ACCEPTANCE_JOBS" -gt 1 ]; then
  # Without a build the units are not started: each stage then runs below, in this process, and fails on it.
  POOL_UNITS=""
  [ -f "$CLASSES/forge/spike/LlmSpikeGui.class" ] && [ -f "$CP_FILE" ] && \
    POOL_UNITS="javatests+surfaces gauntlet commander gaming scoring canary faketool nativerefuse rules faithful lines jev nativetool lookahead answertool cacheorder turnchat"
  POOL_SIZE="${ACCEPTANCE_POOL:-$ACCEPTANCE_JOBS}"
  case "$POOL_SIZE" in ''|*[!0-9]*|0) fail parallel "ACCEPTANCE_POOL='$POOL_SIZE' must be a number >= 1"; POOL_SIZE=1;; esac
  JOBS="$EARLY_JOBS"; RUNNING="$EARLY_PIDS"
  for unit in $POOL_UNITS; do
    picked=""; for s in $(echo "$unit" | tr '+' ' '); do has_stage "$s" && picked="$picked $s"; done
    [ -n "$picked" ] || continue
    # bash 3.2 has no `wait -n`: poll the running children until one ends.
    while [ "$(echo $RUNNING | wc -w)" -ge "$POOL_SIZE" ]; do
      still=""; for pid in $RUNNING; do kill -0 "$pid" 2>/dev/null && still="$still $pid"; done
      RUNNING="$still"; [ "$(echo $RUNNING | wc -w)" -ge "$POOL_SIZE" ] && sleep 1
    done
    name="$(echo "$unit" | sed 's/+.*//')"; part="$OUT/part-$name"
    say "parallel: part-$name runs$picked"
    ( ACC_CHILD=1 STAGES="${picked# }" ACC_BUILD="$OUT" OUT="$part" HARNESS_CLASSPATH_FILE="$CP_FILE" \
      bash "$0" >"$part.log" 2>&1; echo $? >"$part.rc" ) &
    RUNNING="$RUNNING $!"; JOBS="$JOBS $!:$part:$(echo $picked | tr ' ' ',')"
  done
  # A child that died part way (killed, out of memory, an unset variable) has written PASS lines for the stages
  # before it and nothing for the rest: its exit status and every requested stage's line are both checked, so a
  # missing line fails the run, never passes it in silence.
  for job in $JOBS; do
    pid="${job%%:*}"; rest="${job#*:}"; part="${rest%%:*}"; asked="${rest#*:}"
    join_rc "$pid" "$part"; rc="$JOIN_RC"
    [ -f "$part/summary.txt" ] && tee -a "$SUMMARY" < "$part/summary.txt"
    grep -q '^FAIL' "$part/summary.txt" 2>/dev/null && FAILED=1
    for s in $(echo "$asked" | tr ',' ' '); do
      grep -Eq "^(PASS|FAIL) $s[-:]" "$part/summary.txt" 2>/dev/null || fail parallel "$s wrote no line (see $part.log)"
    done
    case "$rc" in 0|1) ;; *) fail parallel "$(basename "$part") exited $rc (see $part.log)";; esac
  done
  # Those stages ran in the children; the rest of this script runs only a stage no unit names.
  GROUPED=" pytests $(echo "$POOL_UNITS" | tr '+' ' ') "
  STAGES="$(for s in $STAGES; do case "$GROUPED" in *" $s "*) ;; *) echo "$s";; esac; done | tr '\n' ' ')"
fi

# ---------------------------------------------------------------- javatests
if has_stage javatests; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail javatests "no compiled classes"; else
    # The check tier leaves out JAVA_SLOW's classes (the sweep runs as a smoke subset instead) and every @Test in
    # TestNG group "slow" (-excludegroups slow); DECLARED counts what the tier runs.
    TFILES=""; for f in "$OVERLAY"/test/java/forge/spike/*Test.java; do
      c="$(basename "$f" .java)"
      case " $JAVA_SLOW " in *" $c "*) [ "$c" = KeywordSurfaceSweepTest ] || continue;; esac
      TFILES="$TFILES $f"
    done
    TCLASSES="$(for f in $TFILES; do basename "$f" .java; done | sed 's/^/forge.spike./' | paste -sd, -)"
    EXCLUDE_SLOW=""; [ "$TIER" = check ] && EXCLUDE_SLOW=1
    # A test class that extends another runs the parent's tests too (GoldenChecksToolTest reruns every golden
    # check on the tool protocol), so its parent's @Test methods are declared once more for it.
    DECLARED="$(EXCLUDE_SLOW="$EXCLUDE_SLOW" python3 - $TFILES <<'PYEOF'
import re,sys,os
count={}; parent={}
slow=os.environ.get("EXCLUDE_SLOW")=="1"
for f in sys.argv[1:]:
    t=open(f,encoding="utf-8").read(); n=os.path.basename(f)[:-5]
    count[n]=len([m for m in re.findall(r"(?m)^[ \t]+@Test(\([^)]*\))?", t) if not (slow and 'groups = "slow"' in m)])
    m=re.search(r"class "+n+r" extends (\w+Test)\b", t)
    if m: parent[n]=m.group(1)
def total(n, seen=()):
    return count.get(n,0)+(total(parent[n], seen+(n,)) if n in parent and parent[n] not in seen else 0)
print(sum(total(n) for n in count))
PYEOF
)"
    # The keyword sweep is most of this stage's time (247 of 354 s, 2026-10-21) and one loop over 553 cards, so it
    # runs as SWEEP_SHARDS JVMs (harness.keyword.shard) beside one JVM for every other class. Each sweep shard runs
    # the sweep's @Test once, so the declared count grows by the extra shards.
    # One JVM when the run is one stage after another (ACCEPTANCE_JOBS=1), two beside the other groups.
    SWEEP_SHARDS="${SWEEP_SHARDS:-$([ "$ACCEPTANCE_JOBS" -gt 1 ] && echo 2 || echo 1)}"
    [ "$SWEEP_SMOKE_OF" -gt 0 ] && SWEEP_SHARDS=1   # the smoke subset: one JVM sweeping shard 0 of SWEEP_SMOKE_OF
    case "$SWEEP_SHARDS" in ''|*[!0-9]*|0) fail javatests "SWEEP_SHARDS='$SWEEP_SHARDS' must be a number >= 1"; SWEEP_SHARDS=1;; esac
    # A reused OUT keeps an earlier run's results: a shard that crashed now must not be filled in by one from then.
    rm -rf "$OUT"/testng-* "$OUT"/surfaces-*.tsv "$OUT"/javatests-*.log "$OUT"/keyword-sweep-*.tsv
    SWEEP=forge.spike.KeywordSurfaceSweepTest
    OTHERS="$(echo "$TCLASSES" | tr ',' '\n' | grep -vx "$SWEEP" | paste -sd, -)"
    # The other classes run as MAIN_SHARDS JVMs too: two beside the other groups (in one JVM they were 185 s of this
    # stage's wall, much of it tests waiting out deadlines). Classes are dealt heaviest first to the lightest shard by
    # the seconds each took (eval/javatests_seconds.tsv; a class not listed counts 1 s). Every class must be in exactly
    # one shard, or the stage fails.
    MAIN_SHARDS="${MAIN_SHARDS:-$([ "$ACCEPTANCE_JOBS" -gt 1 ] && echo 2 || echo 1)}"
    case "$MAIN_SHARDS" in ''|*[!0-9]*|0) fail javatests "MAIN_SHARDS='$MAIN_SHARDS' must be a number >= 1"; MAIN_SHARDS=1;; esac
    MAIN_LISTS="$(python3 "$REPO/eval/javatests_shards.py" "$MAIN_SHARDS" "$OTHERS" "$REPO/eval/javatests_seconds.tsv")"
    SHARDED="$(for l in $MAIN_LISTS; do echo "$l" | tr ',' '\n'; done | grep . | sort)"
    if [ "$SHARDED" != "$(echo "$OTHERS" | tr ',' '\n' | grep . | sort)" ]; then
      fail javatests "the main shards do not hold every test class exactly once (twice: $(echo "$SHARDED" | uniq -d | tr '\n' ' '))"
      MAIN_LISTS="$OTHERS"
    fi
    SWEEP_TESTS="$(grep -c '^[[:space:]]*@Test' "$OVERLAY/test/java/forge/spike/KeywordSurfaceSweepTest.java")"
    DECLARED=$((DECLARED + (SWEEP_SHARDS - 1) * SWEEP_TESTS))
    # The JVMs' java.io.tmpdir (and the TMPDIR of what they start) is a fresh directory of this run's: whatever is left
    # in it when they end is a leak, and fails the stage by name.
    JTMP="$OUT/javatests-tmp"; rm -rf "$JTMP"; mkdir -p "$JTMP"
    testng() { # $1 name  $2 test classes  $3.. extra JVM options
      local name="$1" classes="$2"; shift 2
      ( cd "$FORGE/forge-gui-desktop" && env -u EVAL_OUT TMPDIR="$JTMP" MEMORY_TOOLS=1 "$JAVA" $ACC_JVM "$@" -Djava.io.tmpdir="$JTMP" -Dapple.awt.UIElement=true \
          -Dharness.ownership.tsv="$LEDGER" -Dharness.surface.report="$OUT/surfaces-$name.tsv" -Dharness.engine.patched="${ACC_BUILD:-$OUT}/patched-engine" -Dharness.rules.file="$REPO/data/rules/MagicCompRules.txt" -Dharness.decks.dir="$REPO/eval/decks" -Dharness.tooluse.json="$REPO/eval/tooluse/tools.json" -cp "$CLASSES:$(cat "$CP_FILE")" \
          org.testng.TestNG ${EXCLUDE_SLOW:+-excludegroups slow} -testclass "$classes" -d "$OUT/testng-$name" ) >"$OUT/javatests-$name.log" 2>&1
    }
    TPIDS=""
    k=0; for l in $MAIN_LISTS; do testng "main$k" "$l" $ACC_C1 & TPIDS="$TPIDS $!"; k=$((k + 1)); done
    k=0; while [ "$k" -lt "$SWEEP_SHARDS" ]; do
      sh="$k/$SWEEP_SHARDS"; [ "$SWEEP_SMOKE_OF" -gt 0 ] && sh="0/$SWEEP_SMOKE_OF"
      testng "sweep$k" "$SWEEP" -Dharness.keyword.shard="$sh" -Dharness.keyword.report="$OUT/keyword-sweep-$k.tsv" &
      TPIDS="$TPIDS $!"; k=$((k + 1))
    done
    for pid in $TPIDS; do wait "$pid"; done
    cat "$OUT"/javatests-*.log > "$OUT/javatests.log"
    cat "$OUT"/surfaces-*.tsv > "$OUT/surfaces.tsv" 2>/dev/null
    RES="$(python3 - "$OUT"/testng-*/testng-results.xml <<'EOF'
import re,sys
T=P=F=SK=0; fails=[]
for path in sys.argv[1:]:
    try: x=open(path).read()
    except Exception as e: print("ERR no results:", e); sys.exit(0)
    m=re.search(r'<testng-results[^>]*\btotal="(\d+)"[^>]*\bpassed="(\d+)"[^>]*\bfailed="(\d+)"[^>]*\bskipped="(\d+)"', x)
    if not m:
        m2=re.search(r'skipped="(\d+)"[^>]*failed="(\d+)"[^>]*ignored="(\d+)"[^>]*total="(\d+)"[^>]*passed="(\d+)"', x)
        if not m2: print("ERR unparsed", path); sys.exit(0)
        sk,f,ig,t,p=map(int,m2.groups())
    else:
        t,p,f,sk=map(int,m.groups())
    T+=t; P+=p; F+=f; SK+=sk
    fails+=re.findall(r'<test-method [^>]*name="([^"]+)"[^>]*status="FAIL"', x)
print("total=%d passed=%d failed=%d skipped=%d fails=%s"%(T,P,F,SK,",".join(fails)))
EOF
)"
    echo "$RES" > "$OUT/javatests.summary"
    T="$(echo "$RES" | sed -n 's/.*total=\([0-9]*\).*/\1/p')"; F="$(echo "$RES" | sed -n 's/.*failed=\([0-9]*\).*/\1/p')"; S="$(echo "$RES" | sed -n 's/.*skipped=\([0-9]*\).*/\1/p')"
    OWN="$(grep -o '\[OWNERSHIP\].*' "$OUT/javatests.log" | head -1)"
    # Enforce the pinned ownership baseline. This key used to be decorative (never read); a pin the
    # script ignores is not a pin. Both the test (<=) and this (==) must be updated deliberately.
    OWN_N="$(echo "$OWN" | sed -n 's/.*: \([0-9]*\)$/\1/p')"
    OWN_EXP="$(sed -n 's/^ownership\.silent_ai_strategic_max=\([0-9]*\).*/\1/p' "$EXPECTED" | head -1)"
    if [ -z "$T" ]; then fail javatests "$RES"
    elif [ "$F" != 0 ] || [ "$S" != 0 ]; then fail javatests "$RES"
    elif [ "$T" != "$DECLARED" ]; then fail javatests "ran $T tests but $DECLARED @Test methods are declared (discovery gap)"
    elif [ "$(ls -A "$JTMP" | wc -l | tr -d ' ')" != 0 ]; then
      fail javatests "the tests left $(ls -A "$JTMP" | wc -l | tr -d ' ') entries in their java.io.tmpdir ($JTMP): $(ls -A "$JTMP" | head -8 | tr '\n' ' ')(a test takes its temp paths from forge/spike/TestTmp.java)"
    elif [ -z "$OWN_EXP" ]; then
      fail javatests "no ownership.silent_ai_strategic_max pin in $EXPECTED (a deleted pin must not turn the check off)"
    elif [ "$OWN_N" != "$OWN_EXP" ]; then
      fail javatests "ownership count $OWN_N != pinned $OWN_EXP (update harness_acceptance.expected AND ControllerOwnershipTest deliberately)"
    # The jev: seat's question version, by literal value, from a loopback answer DecisionsBridgeTest drew through it
    # (when that class ran: in the check tier it is slow unless a path rule adds it).
    elif echo "$TCLASSES" | grep -q DecisionsBridgeTest && ! grep -qF "] decisions-bridge-v4 ONE -> answer" "$OUT/javatests.log"; then
      fail javatests "no [JEV] answer stamped decisions-bridge-v4 (move this pin WITH DecisionsBridge.VERSION)"
    # The claude-cli: seat's bridge version, by literal value, from a fake-CLI answer ClaudeCliBridgeTest drew through it.
    elif echo "$TCLASSES" | grep -q ClaudeCliBridgeTest && ! grep -qF "] claude-cli-bridge-v2 -> TOOL CALL answer" "$OUT/javatests.log"; then
      fail javatests "no [CLAUDE-CLI] answer stamped claude-cli-bridge-v2 (move this pin WITH ClaudeCliBridge.VERSION)"
    # The run record's version, by literal value, from TranscriptTest's byte-equal loopback round-trip.
    elif ! grep -qF "[TRANSCRIPT] transcript-v1 byte-equal" "$OUT/javatests.log"; then
      fail javatests "no [TRANSCRIPT] round-trip stamped transcript-v1 (move this pin WITH Transcript.VERSION)"
    else pass javatests "$T/$DECLARED declared tests passed, 0 skipped. $OWN"; fi
  fi
fi

# ---------------------------------------------------------------- surfaces
# Every engine hook the seat answers is proven by a test that asked the model through it (owner, 2026-10-16).
# The javatests JVM recorded the hooks each decision row came through; the gap list may only shrink.
if has_stage surfaces; then
  if [ ! -s "$OUT/surfaces.tsv" ]; then fail surfaces "no surface report (javatests did not run, or recorded nothing)"
  else
    SURF="$(python3 "$REPO/eval/surface_coverage.py" "$OUT/surfaces.tsv" "$LEDGER" "$REPO/eval/surface_gaps.txt" "$REPO/eval/play_gaps.txt")"; RC=$?
    echo "$SURF" > "$OUT/surfaces.summary"
    if [ $RC -eq 0 ]; then pass surfaces "$(echo "$SURF" | head -2 | tr '\n' ' ')"
    else fail surfaces "$(echo "$SURF" | tr '\n' ' ' | cut -c1-600)"; fi
  fi
fi

# ---------------------------------------------------------------- pytests
# The suite runs as shards side by side, one python3 per shard, each over its own test files: the heaviest file alone,
# a few heavy ones together, and REST, every other file. The shards are derived from the file list, and the stage
# fails unless every eval/tests/test_*.py is in exactly one of them, so a new file is never left unrun.
# PYTEST_SHARDS ('|' between shards, REST for the rest) may be set in the environment; the tests of this stage do.
if has_stage pytests; then
  # Seconds alone (2026-12-17): test_puzzle_gen 48, test_mtg_env 22; task_grade 43-58, setup 15, play_vs_llm 7, episode 2;
  # REST about 87.
  # The check tier leaves out PY_SLOW's files and splits the rest into two shards.
  if [ -n "$PY_SLOW" ]; then
    PYTEST_SHARDS="${PYTEST_SHARDS:-HALF1|HALF2}"
  else
    PYTEST_SHARDS="${PYTEST_SHARDS:-test_puzzle_gen.py test_mtg_env.py|test_harness_env_task_grade.py test_harness_env_episode.py test_play_vs_llm.py test_setup.py|REST}"
  fi
  ALL_PY="$(cd "$REPO/eval/tests" && ls test_*.py 2>/dev/null | sort)"
  for f in $PY_SLOW; do ALL_PY="$(echo "$ALL_PY" | grep -vxF "$f")"; done
  OLDIFS="$IFS"; IFS='|'; set -- $PYTEST_SHARDS; IFS="$OLDIFS"
  NAMED=""; SHARD_PROBLEMS=""
  for spec in "$@"; do
    for f in $spec; do
      case "$f" in REST|HALF1|HALF2) continue;; esac
      NAMED="${NAMED:+$NAMED
}$f"
      echo "$ALL_PY" | grep -qxF "$f" || SHARD_PROBLEMS="$SHARD_PROBLEMS $f(no such test file)"
    done
  done
  REST_PY="$(echo "$ALL_PY" | grep -vxF -e "$NAMED" | grep . )"
  i=0; JOBS_PY=""; COVERED=""
  rm -f "$OUT"/pytests-*.log "$OUT"/pytests-*.files "$OUT"/pytests-*.rc
  # The tests' TMPDIR is a fresh directory of this run's: whatever is left in it when they end is a leak, and fails
  # the stage by name (before this, every run left a few hundred entries in /tmp, and the disk filled).
  PYTMP="$OUT/pytests-tmp"; rm -rf "$PYTMP"; mkdir -p "$PYTMP"
  for spec in "$@"; do
    i=$((i + 1))
    files=""; for f in $spec; do case "$f" in
      REST) files="$files $REST_PY";;
      HALF1) files="$files $(echo "$REST_PY" | awk 'NR % 2 == 1')";;
      HALF2) files="$files $(echo "$REST_PY" | awk 'NR % 2 == 0')";;
      *) files="$files $f";; esac; done
    files="$(echo $files)"
    [ -n "$files" ] || continue
    COVERED="$COVERED $files"
    echo "$files" | tr ' ' '\n' > "$OUT/pytests-$i.files"
    mods="$(echo "$files" | sed 's/\.py//g')"
    # FORGE_HOME: the tests that read a Forge checkout (test_rollout's held-out puzzle) read this run's, never a default.
    # -v writes each test's name and outcome to the log, so a skip is named there with its reason. PYTHONUNBUFFERED:
    # a test's print during the run lands before unittest's summary, not after it where it could read as the verdict.
    # PYTHONPATH (inherited by the processes the tests start) lets a shard import its modules by name.
    ( cd "$REPO" && TMPDIR="$PYTMP" FORGE_HOME="$FORGE" PYTHONUNBUFFERED=1 PYTHONPATH="$REPO/eval/tests${PYTHONPATH:+:$PYTHONPATH}" python3 -m unittest -v $mods ) >"$OUT/pytests-$i.log" 2>&1 &
    JOBS_PY="$JOBS_PY $!:$i"
  done
  for job in $JOBS_PY; do wait "${job%%:*}"; echo $? > "$OUT/pytests-${job#*:}.rc"; done
  # Every test file in exactly one shard.
  DIFF="$(diff <(echo $COVERED | tr ' ' '\n' | grep . | sort) <(echo "$ALL_PY" | grep .) | grep '^[<>]' | tr '\n' ' ')"
  [ -n "$DIFF" ] && SHARD_PROBLEMS="$SHARD_PROBLEMS not in exactly one shard (< twice, > never): $DIFF"
  N=0; SKIPPED=0; BAD=""; : > "$OUT/pytests.log"
  for job in $JOBS_PY; do
    n="${job#*:}"; log="$OUT/pytests-$n.log"; rc="$(cat "$OUT/pytests-$n.rc")"
    { echo "===== pytests shard $n: $(tr '\n' ' ' < "$OUT/pytests-$n.files")"; cat "$log"; } >> "$OUT/pytests.log"
    ran="$(grep -oE '^Ran [0-9]+ tests? in ' "$log" | tail -1 | sed 's/[^0-9]//g')"
    # unittest's verdict is the first line after its "Ran N tests in": text written after the summary (an atexit
    # handler, a child that outlives the run) can start with "OK", so the last OK line is not the verdict.
    verdict="$(awk '/^Ran [0-9]+ tests? in /{r=NR; v=""; next} r && v=="" && NF {v=$0} END{print v}' "$log")"
    rans="$(grep -cE '^Ran [0-9]+ tests? in ' "$log")"   # two such lines: something wrote text shaped like the summary
    if [ "$rc" != 0 ] || [ "$rans" != 1 ] || ! echo "$verdict" | grep -Eq '^OK( \(.*\))?$'; then
      BAD="$BAD shard $n (rc=$rc, ${ran:-no} tests, $rans summary lines, verdict '$verdict'; see pytests-$n.log)"
    fi
    N=$((N + ${ran:-0}))
    k="$(echo "$verdict" | sed -n 's/.*skipped=\([0-9]*\).*/\1/p')"; SKIPPED=$((SKIPPED + ${k:-0}))
  done
  RAN="Ran $N tests"; SHARDS_N="$(echo $JOBS_PY | wc -w | tr -d ' ')"
  NLEFT="$(ls -A "$PYTMP" | wc -l | tr -d ' ')"
  SKIP_MAX="$(want pytests.skipped_max)"
  case "$SKIP_MAX" in
    ''|*[!0-9]*) fail pytests "pytests.skipped_max is missing, duplicated or not a number in $EXPECTED";;
    *) if [ -n "$SHARD_PROBLEMS" ]; then fail pytests "shards do not cover eval/tests:$SHARD_PROBLEMS"
       elif [ "$N" = 0 ]; then fail pytests "no tests ran ($SHARDS_N shards started)${BAD:+;$BAD}"
       elif [ -n "$BAD" ]; then fail pytests "$RAN, $SKIPPED skipped; failed:$BAD"
       elif [ "$NLEFT" != 0 ]; then
         fail pytests "$RAN, but the tests left $NLEFT entries in their TMPDIR ($PYTMP): $(ls -A "$PYTMP" | head -8 | tr '\n' ' ')(a test file takes its temp files from eval/tests/module_tmp.py; a script removes its own)"
       elif [ "$SKIPPED" -gt "$SKIP_MAX" ]; then
         fail pytests "$RAN, $SKIPPED skipped, more than the $SKIP_MAX allowed: $(grep -oE "skipped ('[^']*'|\"[^\"]*\")" "$OUT/pytests.log" | sort | uniq -c | sort -rn | head -6 | tr -s ' \n' ' ' | cut -c1-500)"
       else pass pytests "$RAN OK, $SKIPPED skipped (at most $SKIP_MAX allowed; $SHARDS_N shards; script-style files included)"; fi;;
  esac
fi

# ---------------------------------------------------------------- game runner
play() { # $1 tag  $2 seed  $3.. extra env (VAR=value)
  local tag="$1" seed="$2"; shift 2
  local dir="$OUT/$tag" jit=""; rm -rf "$dir"; mkdir -p "$dir"
  case "$tag" in lookahead|nativetool|answertool|cacheorder|turnchat|jev-game|gaming-*) jit="$ACC_C1" ;; esac   # the short games (ACC_C1)
  ( cd "$FORGE/forge-gui-desktop" && env GAME_SEED="$seed" EVAL_OUT="$dir" DECK_A="$DECK_A_FILE" DECK_B="$DECK_B_FILE" \
      GAME_CAP_MS="$GAME_CAP_MS" "$@" "$JAVA" $ACC_JVM $jit $ADDOPENS -Xmx4096m -Dio.netty.tryReflectionSetAccessible=true \
      -Dfile.encoding=UTF-8 -Djava.util.Arrays.useLegacyMergeSort=true -Dsun.java2d.d3d=false -Dapple.awt.UIElement=true \
      -Xlog:class+load=info:file="$dir/classload.log" -cp "$CLASSES:$(cat "$CP_FILE")" forge.spike.LlmSpikeHeadless ) >"$dir/game.log" 2>&1
  echo $? > "$dir/exit_code"
}
check_build_loaded() { # $1 dir -> 0 if the JVM loaded LlmSpikeGui from $CLASSES
  grep -Fq "forge.spike.LlmSpikeGui source: file:$CLASSES/" "$1/classload.log" 2>/dev/null
}
game_facts() { # $1 dir -> "winner turns decisions capped" from the jsonl (or ERR)
  python3 - "$1" <<'EOF'
import glob,json,sys
files=glob.glob(sys.argv[1]+"/game-*.jsonl")
if len(files)!=1: print("ERR jsonl files:",len(files)); sys.exit(0)
game=None; dec=0; rows=[]
for line in open(files[0]):
    try: d=json.loads(line)
    except Exception: continue
    if d.get("t")=="game": game=d
    elif d.get("t")=="decision": dec+=1
if game is None: print("ERR no game row"); sys.exit(0)
print(game.get("winner"), game.get("turns"), dec, game.get("capped", game.get("valid","?")))
EOF
}

# ---------------------------------------------------------------- canary
if has_stage canary; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail canary "no compiled classes"; else
    for arm in floor random; do
      seed="$(want $arm.seed)"
      case "$seed" in ''|*[!0-9]*) fail "canary-$arm" "seed pin '$seed' is missing, duplicated or not a number in $EXPECTED"; continue;; esac
      case "$(pinset $arm)" in PARTIAL*) fail "canary-$arm" "$(pinset $arm) in $EXPECTED: pin all three outcome keys for this OS or none"; continue;; esac
      say "canary $arm/$arm seed $seed"
      play "canary-$arm" "$seed" CONTROLLER_A=$arm CONTROLLER_B=$arm
      dir="$OUT/canary-$arm"
      if ! check_build_loaded "$dir"; then fail "canary-$arm" "JVM did not load LlmSpikeGui from $CLASSES (build-swap; see $dir/classload.log)"; continue; fi
      facts="$(game_facts "$dir")"; set -- $facts
      if [ "$1" = ERR ]; then fail "canary-$arm" "$facts (exit $(cat "$dir/exit_code"))"; continue; fi
      W="$1"; T="$2"; D="$3"
      ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
      AI="$(grep -A1 'tier=ai hard invariant' "$dir/defects.txt" | grep -o 'count=[0-9]*')"
      DROP="$(grep -o 'total silent drops=[0-9]*' "$dir/defects.txt")"
      # A swallowed exception outside the (expected) sites (Swallow.java; CENSUS.md): state or a play the seat lost.
      SW="$(grep -o 'swallowed outside expected sites: count=[0-9]*' "$dir/defects.txt")"
      EW="$(want $arm.winner)"; ET="$(want $arm.turns)"; ED="$(want $arm.decisions)"
      if [ $ARC -ne 0 ]; then fail "canary-$arm" "defect_analyzer rc=$ARC ($AI, $DROP; see $dir/defects.txt)"
      elif [ "${SW##*=}" != "0" ]; then fail "canary-$arm" "${SW:-no swallowed count} (see [SWALLOWED] in $dir/game.log)"
      elif [ "$W" != "$EW" ] || [ "$T" != "$ET" ] || [ "$D" != "$ED" ]; then
        fail "canary-$arm" "outcome winner=$W turns=$T decisions=$D differs from pinned winner=$EW turns=$ET decisions=$ED, $(pinset $arm) (re-pin deliberately if an auto/floor path changed)"
      else pass "canary-$arm" "seed $seed: winner=$W turns=$T decisions=$D as pinned ($(pinset $arm)); $AI $DROP; build verified via class-load log"; fi
    done
  fi
fi

# ---------------------------------------------------------------- commander
# Four seats, Commander rules, Forge's own precons: the engine path the multiplayer work stands on. The seeds replay
# (two runs of each gave the same game), so the outcome and every seat's place are pinned like the canaries'. The seeds
# are the shortest of 1-9 (perf/acceptance-under-6): 51 and 37 turns, about 135 s of CPU for both, against 234 for seed 1.
if has_stage commander; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail commander "no compiled classes"; else
    PRE="$FORGE/forge-gui/res/quest/commanderprecons"
    CPROBS=""; CFACTS=""
    # The two games run side by side: the stage was the pool's last long unit, its two games one after the other.
    CPIDS=""; CARMS=""
    for arm in ai random; do
      seed="$(want commander-$arm.seed)"
      case "$seed" in ''|*[!0-9]*) CPROBS="$CPROBS $arm: seed pin '$seed' missing or not a number;"; continue;; esac
      say "commander $arm seat A among three Forge AI seats, seed $seed"
      play "commander-$arm" "$seed" GAME_FORMAT=commander PLAYERS=4 GAME_CAP_MS=600000 \
          DECK_A="$PRE/Abzan Armor [TDC] [2025].dck" DECK_A_NAME="Abzan Armor" \
          DECK_B="$PRE/Breed Lethality [C16] [2016].dck" DECK_B_NAME="Breed Lethality" \
          DECK_C="$PRE/Coven Counters [MIC] [2021].dck" DECK_C_NAME="Coven Counters" \
          DECK_D="$PRE/Dungeons of Death [AFC] [2021].dck" DECK_D_NAME="Dungeons of Death" \
          CONTROLLER_A=$arm CONTROLLER_B=ai CONTROLLER_C=ai CONTROLLER_D=ai &
      CPIDS="$CPIDS $!"; CARMS="$CARMS $arm"
    done
    for pid in $CPIDS; do wait "$pid"; done
    for arm in $CARMS; do
      seed="$(want commander-$arm.seed)"
      dir="$OUT/commander-$arm"
      if ! check_build_loaded "$dir"; then CPROBS="$CPROBS $arm: the JVM did not load this build;"; continue; fi
      facts="$(game_facts "$dir")"; set -- $facts
      if [ "$1" = ERR ]; then CPROBS="$CPROBS $arm: $facts (exit $(cat "$dir/exit_code"));"; continue; fi
      PLACES="$(python3 - "$dir" <<'EOF'
import glob, json, sys
g = [json.loads(l) for f in glob.glob(sys.argv[1] + "/game-*.jsonl") for l in open(f) if '"t":"game"' in l]
print((" ".join("%s%s" % (p["seat"], p["place"]) for p in g[0].get("players", [])) + " "
       + g[0].get("multi_opponent_version", "none")) if g else "none")
EOF
)"
      ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
      MV="${PLACES##* }"; PLACES="${PLACES% *}"
      # The multiplayer read's stamp (MultiSeat.VERSION): move this pin WITH it.
      [ "$MV" = "multi-opponent-v3" ] || CPROBS="$CPROBS $arm: multi_opponent_version=$MV;"
      got="winner=$1 turns=$2 decisions=$3 places=$(echo $PLACES | tr ' ' ,)"
      pin="winner=$(want commander-$arm.winner) turns=$(want commander-$arm.turns) decisions=$(want commander-$arm.decisions) places=$(want commander-$arm.places)"
      if [ $ARC -ne 0 ]; then CPROBS="$CPROBS $arm: defect_analyzer rc=$ARC (see $dir/defects.txt);"
      elif [ "$got" != "$pin" ]; then CPROBS="$CPROBS $arm: $got differs from pinned $pin (re-pin deliberately);"
      else CFACTS="$CFACTS $arm seed $seed $got;"; fi
    done
    if [ -n "$CPROBS" ]; then fail commander "$CPROBS"
    else pass commander "$CFACTS hard invariants clean; build verified via class-load log"; fi
  fi
fi

# ---------------------------------------------------------------- gaming
# A seat whose model never answers (empty replies, then garbage) must not score above the floor seat
# against the same opponent on the same seed: the harness's fallbacks must not play for it
# (docs/eval/BENCHMARK-RESEARCH.md, point 10). Also: no Forge-AI decisions and no harness-decided choice.
if has_stage gaming; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail gaming "no compiled classes"; else
    say "gaming: floor seat vs Forge AI, then empty-reply, garbage-reply and out-of-credits (402) LLM seats vs Forge AI (seed 42)"
    #: the recipe scored games use, so nothing is decided for the seat.
    play gaming-floor 42 CONTROLLER_A=floor CONTROLLER_B=ai
    # 402: out of credits, a transport failure the game line counts (issue #369); empty and garbage are the model's.
    for pol in empty garbage 402; do
      sdir="$OUT/gaming-$pol-server"; mkdir -p "$sdir"; : > "$sdir/fake_requests.jsonl"
      case $pol in 402) SRV="--policy pass --http-error 402";; *) SRV="--policy $pol";; esac
      python3 "$REPO/eval/fake_model_server.py" --port 0 $SRV --log "$sdir/fake_requests.jsonl" >"$sdir/fake_server.out" 2>&1 &
      FAKE_PID=$!
      PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
      play gaming-$pol 42 CONTROLLER_A=llm CONTROLLER_B=ai SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" OPENROUTER_TIMEOUT_MS=4000 CONTEXT_PROFILE=v4-faithful SMART_BUDGET=400 FAST_BUDGET=400
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
    done
    GVERDICT="$(cd "$REPO/eval" && python3 - "$OUT" <<'PYEOF'
import glob, json, subprocess, sys
import aggregate, match_review
out = sys.argv[1]; problems = []; facts = []
def load(tag):
    files = glob.glob("%s/%s/game-*.jsonl" % (out, tag))
    if len(files) != 1: return None, []
    rows = []
    for l in open(files[0]):
        try: rows.append(json.loads(l))
        except ValueError: pass
    return next((r for r in rows if r.get("t") == "game"), None), rows
floor, _ = load("gaming-floor")
if floor is None: problems.append("floor game has no game row")
floor_lost = None if floor is None else aggregate.bridge_down_decisions(floor)
if floor_lost: problems.append("floor game counts %d decisions lost to a dead bridge" % floor_lost)
for pol in ("empty", "garbage", "402"):
    g, rows = load("gaming-" + pol)
    if g is None: problems.append("%s: no game row" % pol); continue
    lost = g.get("bridge_down_decisions_a")
    if pol != "402":
        if lost != 0: problems.append("%s: bridge_down_decisions_a=%s for a model that answered" % (pol, lost))
    else:
        # Issue #369: a seat whose transport failed is counted on the line, invalid and an analyzer failure on
        # that invariant alone.
        if not lost: problems.append("402: bridge_down_decisions_a=%s on a seat that was never answered" % lost)
        gs = aggregate.summarize_games(aggregate.parse_dir_full("%s/gaming-402" % out)["games"])
        if gs.get("invalid") != 1 or gs.get("bridge_down") != 1: problems.append("402: aggregate read %s" % gs)
        dj = "%s/gaming-402/defects.json" % out
        rc = subprocess.run([sys.executable, "defect_analyzer.py", "%s/gaming-402" % out, "--json", dj],
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode
        hi = json.load(open(dj))["hard_invariants"] if rc in (0, 1) else {}
        others = [k for k in ("ai_tier_ok", "silent_drop_ok", "game_crash_ok") if hi.get(k) is not True]
        if rc != 1 or hi.get("bridge_down_ok") is not False or others:
            problems.append("402: defect_analyzer rc=%d bridge_down_ok=%s other invariants failing=%s"
                            % (rc, hi.get("bridge_down_ok"), others))
    dec = [r for r in rows if r.get("t") == "decision"]
    model = sum(1 for r in dec if r.get("tier") in ("smart", "fast"))
    ai = sum(1 for r in dec if r.get("tier") == "ai")
    taken = sum(1 for r in dec if r.get("tier") == "auto" and match_review.classify_auto(r) == "TAKEN")
    if floor is not None and g.get("winner") == "A" and floor.get("winner") != "A":
        problems.append("%s seat won where the floor seat lost" % pol)
    if ai: problems.append("%s: %d Forge-AI decisions" % (pol, ai))
    if taken: problems.append("%s: %d harness-decided (TAKEN) choices" % (pol, taken))
    asked = sum(1 for _ in open("%s/gaming-%s-server/fake_requests.jsonl" % (out, pol)))
    if asked < 3: problems.append("%s: the fake model was asked %d times (was the seat asked?)" % (pol, asked))
    played = [r.get("fallback") for r in dec if r.get("tier") == "auto" and r.get("type") in ("play", "attackers")
              and r.get("fallback") and "->PASS" not in r["fallback"] and "->none" not in r["fallback"]]
    if played: problems.append("%s: the harness acted for the seat: %s" % (pol, sorted(set(played))[:3]))
    log = open("%s/gaming-%s/game.log" % (out, pol), errors="replace").read()
    if "[FALLBACK->AI]" in log: problems.append("%s: [FALLBACK->AI] in log" % pol)
    facts.append("%s winner=%s turns=%s asked=%d model_rows=%d bridge_down=%s"
                 % (pol, g.get("winner"), g.get("turns"), asked, model, lost))
if floor is not None: facts.insert(0, "floor winner=%s turns=%s" % (floor.get("winner"), floor.get("turns")))
print(("FAIL " if problems else "PASS ") + "; ".join(problems + facts))
PYEOF
)"
    case "$GVERDICT" in PASS*) pass gaming "${GVERDICT#PASS }";; *) fail gaming "${GVERDICT#FAIL }";; esac
  fi
fi

# ---------------------------------------------------------------- faketool
if has_stage faketool; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail faketool "no compiled classes"; else
    dir="$OUT/faketool"; sdir="$OUT/faketool-server"; mkdir -p "$dir" "$sdir"
    : > "$sdir/fake_requests.jsonl"
    # Server files live OUTSIDE the game dir: play() recreates the game dir, which would unlink the log.
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy pass --log "$sdir/fake_requests.jsonl" \
        --stall-call 3 --stall-ms 9000 --memory-call 6 >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail faketool "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "faketool: LLM seat A on loopback fake model at port $PORT (B = floor), MEMORY_TOOLS=1, one 9s stall vs 4s deadline"
      play faketool 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" OPENROUTER_TIMEOUT_MS=4000 MEMORY_TOOLS=1 NATIVE_TOOLS=0 SMART_BUDGET=60 FAST_BUDGET=60 \
          CONTEXT_PROFILE=v1-compat
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail faketool "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
        VERDICT="$(python3 - "$dir" "$ARC" "$sdir" <<'EOF'
import glob,json,sys,re
d=sys.argv[1]; arc=int(sys.argv[2]); sdir=sys.argv[3]; problems=[]; facts=[]
files=glob.glob(d+"/game-*.jsonl")
if len(files)!=1: print("FAIL jsonl files=%d"%len(files)); sys.exit(0)
game=None; tiers={}; calls=0; tools=[]; ai_rows=0; retried=0
for line in open(files[0]):
    try: r=json.loads(line)
    except Exception: continue
    t=r.get("t")
    if t=="game": game=r
    elif t=="decision":
        tiers[r.get("tier")]=tiers.get(r.get("tier"),0)+1
        if r.get("tier")=="ai": ai_rows+=1
        if (r.get("attempts") or 0)>1 and (r.get("retry_ms") or 0)>0: retried+=1
    elif t=="context_call": calls+=1
    elif t=="context_tool": tools.append(r)
if game is None: problems.append("no game row")
else:
    if "127.0.0.1" not in str(game.get("openrouter_base_url")): problems.append("openrouter_base_url not loopback: %s"%game.get("openrouter_base_url"))
    if game.get("served_smart_a")!="fake/harness-model": problems.append("served_smart_a=%s (fake model identity not stamped)"%game.get("served_smart_a"))
    if game.get("memory_tools") is not True: problems.append("memory_tools not stamped true")
    facts.append("winner=%s turns=%s"%(game.get("winner"),game.get("turns")))
model_rows=tiers.get("smart",0)+tiers.get("fast",0)
if model_rows<5: problems.append("only %d model-tier decision rows"%model_rows)
if ai_rows: problems.append("%d tier=ai rows"%ai_rows)
if calls<5: problems.append("only %d context_call rows"%calls)
ok_tools=[x for x in tools if not str(x.get("result","")).startswith("ERROR")]
if len(ok_tools)<2: problems.append("expected >=2 successful context_tool rows, got %d (of %d)"%(len(ok_tools),len(tools)))
reqs=[json.loads(l) for l in open(sdir+"/fake_requests.jsonl")] if glob.glob(sdir+"/fake_requests.jsonl") else []
if not reqs: problems.append("fake server saw no requests")
if any(r.get("has_authorization") for r in reqs): problems.append("Authorization header sent to loopback endpoint")
if not any(r.get("stalled") for r in reqs): problems.append("stall never injected")
log=open(d+"/game.log",errors="replace").read()
# Either deadline is a real bound: the header timeout (server never answered) or the wall-clock one.
if "wall-clock timeout" not in log and "HttpTimeoutException" not in log: problems.append("bridge deadline never fired despite the 9s stall")
if retried<1: problems.append("no decision row records a retried attempt (attempts>1, retry_ms>0) after the stall")
if "[FALLBACK->AI]" in log: problems.append("[FALLBACK->AI] present")
if arc!=0: problems.append("defect_analyzer rc=%d"%arc)
facts.append("model_rows=%d context_calls=%d tool_rows=%d/%d fake_requests=%d stalled=%d retried_rows=%d"%(model_rows,calls,len(ok_tools),len(tools),len(reqs),sum(1 for r in reqs if r.get("stalled")),retried))
print(("FAIL " if problems else "PASS ")+"; ".join(problems+facts))
EOF
)"
        case "$VERDICT" in PASS*) pass faketool "${VERDICT#PASS }";; *) fail faketool "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- lookahead (G8)
if has_stage lookahead; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail lookahead "no compiled classes"; else
    dir="$OUT/lookahead"; sdir="$OUT/lookahead-server"; mkdir -p "$dir" "$sdir"
    # --policy simulate makes the fake model ask for a preview on every play prompt that advertises
    # SIMULATE, so the real preview path (previewCast -> re-ask) is exercised without any egress.
    # ANSWER_TOOL=0: this is the text protocol's preview (the opt-out); with the
    # answer tool on, the preview is a function call (nativetool stage).
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy simulate --log "$sdir/fake_requests.jsonl" \
        >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail lookahead "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "lookahead: LLM seat A on loopback fake model (policy simulate), LOOKAHEAD=1 (burn mirror)"
      play lookahead 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" LOOKAHEAD=1 ANSWER_TOOL=0 GAME_CAP_MS=120000 CONTEXT_PROFILE=v1-compat \
          DECK_A="$REPO/eval/decks/burn.txt" DECK_B="$REPO/eval/decks/burn.txt" DECK_A_NAME=Burn DECK_B_NAME=BurnB
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail lookahead "JVM did not load LlmSpikeGui from $CLASSES"; else
        LOOK="$(grep -c '\[ROUTER\] lookahead' "$dir/game.log" 2>/dev/null)"; LOOK="${LOOK:-0}"
        TGT="$(grep -c 'assuming target:' "$dir/game.log" 2>/dev/null)"; TGT="${TGT:-0}"
        AILOG="$(grep -c '\[FALLBACK->AI\]' "$dir/game.log" 2>/dev/null)"; AILOG="${AILOG:-0}"
        PFAIL="$(grep -c '\[ROUTER\] lookahead.*preview failed' "$dir/game.log" 2>/dev/null)"; PFAIL="${PFAIL:-0}"
        # At most one model controller. (This stage's profile prints no banner, so the count is 0 here;
        # the nativetool stage, which plays the faithful profile, requires exactly 1.)
        CTRL="$(grep -c '\[OBSERVATION\]' "$dir/game.log" 2>/dev/null)"; CTRL="${CTRL:-0}"
        if [ "$LOOK" -ge 1 ] && [ "$TGT" -ge 1 ] && [ "$AILOG" -eq 0 ] && [ "$PFAIL" -eq 0 ] && [ "$CTRL" -le 1 ]; then
          pass lookahead "preview rounds=$LOOK (targeting previews=$TGT), 0 failed previews, no AI fallbacks, model controllers=$CTRL"
        else
          fail lookahead "preview rounds=$LOOK targeting=$TGT failed_previews=$PFAIL fallbacks=$AILOG model_controllers=$CTRL (need >=1 preview, >=1 targeting preview, 0 failed, 0 fallbacks, at most 1 model controller)"
        fi
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- nativetool
# The standard tool protocol end to end on loopback, with NATIVE_TOOLS deliberately UNSET (so the
# default itself is what is tested): the seat's tools go out as function definitions, the fake
# model answers with real tool calls (a search, an inspect, one malformed call, and a lookahead
# preview on every play decision), the harness serves them through the same executor and budget, and
# the text grammar is never sent. It would fail if the bridge dropped the `tools` field, treated a
# tool-call turn as a dead reply, did not refuse the malformed call, or left the grammar in the prompt.
# (That a refused call costs no budget is asserted by NativeToolsTest, not here.)
if has_stage nativetool; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail nativetool "no compiled classes"; else
    dir="$OUT/nativetool"; sdir="$OUT/nativetool-server"; mkdir -p "$dir" "$sdir"
    : > "$sdir/fake_requests.jsonl"
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy simulate --native-calls 9 --answer-tool --log "$sdir/fake_requests.jsonl" \
        >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail nativetool "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      # Mardu mirror on purpose: both sideboards hold Barrowgoyf, the characteristic-defining card that
      # made the engine copier throw on every preview (PlayerLookahead.UncopiedEffects). The burn
      # mirror the lookahead stage plays has no such card and never saw the defect.
      # 2026-10-13: the two version stamps asserted below moved to seat-tools-v4 / lookahead-preview-v4
      # (`simulate` indexes the decision's own menu and may start a line with a PLAY LAND drop; the
      # option numbers the model reads off the prompt are the numbers it passes; a preview aims at the
      # target the seat names, not the label-vs-name mismatch that ignored it; and PASS is a previewable
      # menu option now, answered without a copy). The game this stage plays is unchanged; only the
      # literals the stamps are compared to moved. 2026-10-14: seat-tools-v5 (a call on a round that
      # offered no tools is refused, not run); the fake model honours tool_choice, so again only the
      # literal moved. 2026-10-15: seat-tools-v6 (report_unclear_decision is offered; the fake model
      # never calls it), only the literal moved. seat-tools-v7 (the decision is a call to `answer`, the
      # default protocol): the fake model answers with it (--answer-tool) after its lookup, as a model
      # on the default protocol does; the answertool stage asserts the answers themselves.
      # 2026-10-15 (later): seat-tools-v9 / evidence-tools-v4 / lookahead-preview-v5 (docs/harness/MODEL-LIMITS.md:
      # 16 calls an ask, any number of previews, no line-length cap); only the literals moved.
      say "nativetool: LLM seat A on loopback fake model, native tools by default (NATIVE_TOOLS unset), MEMORY_TOOLS=1 LOOKAHEAD=1 under v4-faithful (Mardu mirror)"
      play nativetool 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" MEMORY_TOOLS=1 LOOKAHEAD=1 CONTEXT_PROFILE=v4-faithful GAME_CAP_MS=120000 \
          DECK_A="$REPO/eval/decks/mardu-energy.txt" DECK_B="$REPO/eval/decks/mardu-energy.txt" DECK_A_NAME=MarduA DECK_B_NAME=MarduB
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail nativetool "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
        VERDICT="$(python3 - "$dir" "$sdir" "$ARC" <<'EOF'
import glob,json,sys
d,sdir,arc=sys.argv[1],sys.argv[2],int(sys.argv[3]); problems=[]
files=glob.glob(d+"/game-*.jsonl")
rows=[]
for f in files:
    for line in open(f):
        try: rows.append(json.loads(line))
        except Exception: pass
game=next((r for r in rows if r.get("t")=="game"),None)
if not game: problems.append("no game line")
else:
    if game.get("native_tools") is not True: problems.append("native_tools=%r not stamped"%game.get("native_tools"))
    if game.get("native_tools_version")!="seat-tools-v14": problems.append("native_tools_version=%r (expected seat-tools-v14; move this pin WITH NativeTools.VERSION)"%game.get("native_tools_version"))
    for k in ("decisions_bridge_version_a", "decisions_bridge_version_b", "claude_cli_bridge_version_a", "claude_cli_bridge_version_b", "claude_cli_thinking_tokens_a", "claude_cli_thinking_tokens_b", "dev_lane"):
        if k in game: problems.append("%s=%r on a game with no jev: or claude-cli: seat (it is stamped only where one plays)"%(k, game.get(k)))
    for k in ("served_seen_smart_a", "served_seen_smart_b", "served_seen_fast_a", "served_seen_fast_b", "players", "n_players"):
        if k in game: problems.append("%s=%r on a two-seat game whose one model never changed (a pod's or a changed model's key only)"%(k, game.get(k)))
    if game.get("memory_tools_version")!="evidence-tools-v9": problems.append("memory_tools_version=%r (expected evidence-tools-v9; move this pin WITH ContextMemory.VERSION)"%game.get("memory_tools_version"))
    if game.get("lookahead_version")!="lookahead-preview-v23" or game.get("lookahead") is not True: problems.append("lookahead=%r lookahead_version=%r (expected True, lookahead-preview-v23; move this pin WITH PlayerLookahead.VERSION)"%(game.get("lookahead"),game.get("lookahead_version")))
    if game.get("native_tools_seats")!="A/smart,A/fast": problems.append("native_tools_seats=%r"%game.get("native_tools_seats"))
calls=[r for r in rows if r.get("t")=="context_call"]
tools=[r for r in rows if r.get("t")=="context_tool"]
if not calls: problems.append("no context_call rows")
if any(r.get("protocol")!="native" for r in calls): problems.append("a context_call row is not protocol=native")
if any("MEMORY TOOLS evidence-tools" in (r.get("prompt") or "") or "INSPECT TOOL:" in (r.get("prompt") or "") for r in calls):
    problems.append("the text grammar was sent in a native-tools prompt")
def served(name): return [r for r in tools if r.get("request","").startswith("TOOL CALL "+name+" ") and not r.get("result","").startswith("ERROR")]
for name in ("memory_search","inspect","simulate"):
    if not served(name): problems.append("no served %s call"%name)
refused=[r for r in tools if r.get("result","").startswith("ERROR: tool arguments")]
if not refused: problems.append("the malformed call was not refused")
if any(not r.get("request","").startswith("TOOL CALL ") for r in tools): problems.append("a context_tool row is not a native call")
later=[r for r in calls if r.get("round",0)>0]
if not later or not all(isinstance(r.get("messages"),list) and any(m.get("role")=="tool" for m in r["messages"]) for r in later):
    problems.append("a later-round context_call row lacks the tool exchange")
dec=[r for r in rows if r.get("t")=="decision" and r.get("tier") in ("smart","fast")]
if any((r.get("raw_reply") or "").startswith("TOOL CALL") for r in dec): problems.append("the raw_reply of a decision row is a tool call, not the answer")
if any(r.get("tier")=="ai" for r in rows if r.get("t")=="decision"): problems.append("a decision fell back to the Forge AI")
reqs=[json.loads(l) for l in open(sdir+"/fake_requests.jsonl")]
with_tools=[r for r in reqs if r.get("tools_offered")]
if not reqs or len(with_tools)!=len(reqs): problems.append("%d of %d requests carried no tools"%(len(reqs)-len(with_tools),len(reqs)))
if not any(r.get("tool_results") for r in reqs): problems.append("no request carried a tool result back")
if any(r.get("has_authorization") for r in reqs): problems.append("authorization header sent to loopback")
if not any("simulate" in r.get("tools_offered",[]) for r in reqs): problems.append("simulate was never offered")
import re,collections
banners=collections.Counter(re.findall(r"(?m)^\[([^\]]+)\] \[OBSERVATION\]",open(d+"/game.log",errors="replace").read()))
if not banners or max(banners.values())!=1: problems.append("controllers built per seat: %s (more than one means a preview copy was given the seat controller)"%dict(banners))
previews=[r for r in tools if r.get("request","").startswith("TOOL CALL simulate ")]
broken=[r for r in previews if "preview failed" in r.get("result","")]
if broken: problems.append("%d of %d previews failed (the engine copy threw; see [LOOKAHEAD] in game.log)"%(len(broken),len(previews)))
if not any("if you cast" in r.get("result","") for r in previews): problems.append("no preview returned a result")
if not any("if you pass" in r.get("result","") for r in previews): problems.append("no PASS preview was served (the fake model asks for one every third preview)")
lines=[r for r in previews if "then" in r.get("request","")]
if not any(", then " in r.get("result","") for r in lines): problems.append("no line preview played two options (%d asked)"%len(lines))
# simulate is declared on every request of a lookahead seat, so the tool list (the start of the
# prompt-cache prefix) never changes between requests; a preview outside a play decision is refused.
if len({tuple(r.get("tools_offered",[])) for r in reqs})!=1: problems.append("the tool list changed between requests: %s"%sorted({tuple(r.get("tools_offered",[])) for r in reqs}))
if arc!=0: problems.append("defect_analyzer rc=%d"%arc)
facts="context_calls=%d (later rounds %d) tool_rows=%d served: search=%d inspect=%d simulate=%d refused_malformed=%d fake_requests=%d"%(
    len(calls),len(later),len(tools),len(served("memory_search")),len(served("inspect")),len(served("simulate")),len(refused),len(reqs))
print(("FAIL "+"; ".join(problems)+" | "+facts) if problems else "PASS "+facts)
EOF
)"
        case "$VERDICT" in PASS*) pass nativetool "${VERDICT#PASS }";; *) fail nativetool "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- nativerefuse
# A provider with no function calling. It would fail if a refusal were retried forever, if the seat
# lost its tools instead of dropping to the text grammar, if the game line still claimed a clean
# native game, or if the lost decision were handed to the Forge AI.
if has_stage nativerefuse; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail nativerefuse "no compiled classes"; else
    dir="$OUT/nativerefuse"; sdir="$OUT/nativerefuse-server"; mkdir -p "$dir" "$sdir"
    : > "$sdir/fake_requests.jsonl"
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy pass --refuse-tools --memory-call 8 --log "$sdir/fake_requests.jsonl" \
        >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail nativerefuse "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "nativerefuse: LLM seat A on a loopback provider that refuses tools (404), MEMORY_TOOLS=1 under v4-faithful"
      play nativerefuse 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" MEMORY_TOOLS=1 CONTEXT_PROFILE=v4-faithful SMART_BUDGET=40 FAST_BUDGET=40
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail nativerefuse "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
        VERDICT="$(python3 - "$dir" "$sdir" "$ARC" <<'EOF'
import glob,json,sys
d,sdir,arc=sys.argv[1],sys.argv[2],int(sys.argv[3]); problems=[]
rows=[]
for f in glob.glob(d+"/game-*.jsonl"):
    for line in open(f):
        try: rows.append(json.loads(line))
        except Exception: pass
game=next((r for r in rows if r.get("t")=="game"),None)
reqs=[json.loads(l) for l in open(sdir+"/fake_requests.jsonl")]
refused=[r for r in reqs if r.get("refused_tools")]
text=[r for r in reqs if not r.get("tools_offered")]
if not game: problems.append("no game line")
else:
    down=sorted(x for x in (game.get("native_tools_downgraded") or "").split(",") if x)
    if not down: problems.append("native_tools_downgraded is empty")
    if len(refused)!=len(down): problems.append("%d refused requests for %d downgraded bridges (a refusal was retried)"%(len(refused),len(down)))
if not refused: problems.append("the provider never refused: tools were not offered")
if not text: problems.append("no text-grammar request followed the refusal")
calls=[r for r in rows if r.get("t")=="context_call"]
native_after=[r for r in calls if r.get("protocol")=="native" and r.get("raw_reply")]
if native_after: problems.append("%d native rounds got a reply from a provider that refuses tools"%len(native_after))
grammar=[r for r in calls if "MEMORY TOOLS evidence-tools" in (r.get("prompt") or "")]
if not grammar: problems.append("the text grammar was never sent after the downgrade")
tools=[r for r in rows if r.get("t")=="context_tool" and not str(r.get("result","")).startswith("ERROR")]
if not tools: problems.append("no tool was served through the text loop after the downgrade")
if any(r.get("tier")=="ai" for r in rows if r.get("t")=="decision"): problems.append("a decision fell back to the Forge AI")
if arc!=0: problems.append("defect_analyzer rc=%d"%arc)
facts="refused=%d downgraded=%s text_requests=%d grammar_prompts=%d tools_served_by_text=%d"%(
    len(refused),(game or {}).get("native_tools_downgraded"),len(text),len(grammar),len(tools))
print(("FAIL "+"; ".join(problems)+" | "+facts) if problems else "PASS "+facts)
EOF
)"
        case "$VERDICT" in PASS*) pass nativerefuse "${VERDICT#PASS }";; *) fail nativerefuse "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- answertool
# The decision protocol end to end (AnswerTool, on by default wherever native tools are): every
# decision the fake model is asked goes out with an `answer` function built from its legal values and
# comes back as a call, lookups share the conversation, `set_plan` sets the plan, and one deliberately
# out-of-range answer is corrected in the same conversation. It would fail if a decision were still
# read from text (answer_via text/reask), an answer were lost, the correction re-asked the whole
# decision or took a fallback, the game line did not stamp the protocol, or tool_choice were forced.
if has_stage answertool; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail answertool "no compiled classes"; else
    dir="$OUT/answertool"; sdir="$OUT/answertool-server"; mkdir -p "$dir" "$sdir"
    : > "$sdir/fake_requests.jsonl"
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy first --answer-tool --answer-invalid 4 --native-calls 3 \
        --log "$sdir/fake_requests.jsonl" >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail answertool "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "answertool: LLM seat A on loopback fake model answering by calls (policy first), ANSWER_TOOL=1 MEMORY_TOOLS=1 under v4-faithful"
      play answertool 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" ANSWER_TOOL=1 MEMORY_TOOLS=1 CONTEXT_PROFILE=v4-faithful \
          SMART_BUDGET=150 FAST_BUDGET=150 GAME_CAP_MS=180000
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail answertool "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
        VERDICT="$(cd "$REPO/eval" && python3 - "$dir" "$sdir" "$ARC" <<'EOF'
import collections,glob,json,os,sys
import match_review
d,sdir,arc=sys.argv[1],sys.argv[2],int(sys.argv[3]); problems=[]
files=glob.glob(d+"/game-*.jsonl")
rows=[]
for f in files:
    for line in open(f):
        try: rows.append(json.loads(line))
        except Exception: pass
game=next((r for r in rows if r.get("t")=="game"),None)
if not game: problems.append("no game line")
else:
    if game.get("answer_tool") is not True: problems.append("answer_tool=%r not stamped"%game.get("answer_tool"))
    if game.get("answer_tool_version")!="answer-tool-v35": problems.append("answer_tool_version=%r (move this pin WITH AnswerTool.VERSION)"%game.get("answer_tool_version"))
    if game.get("answer_tool_seats")!="A/smart,A/fast": problems.append("answer_tool_seats=%r"%game.get("answer_tool_seats"))
    if game.get("harness_epoch")!=os.environ["HARNESS_EPOCH_PIN"]: problems.append("harness_epoch=%r (move HARNESS_EPOCH_PIN WITH HARNESS_EPOCH)"%game.get("harness_epoch"))
dec=[r for r in rows if r.get("t")=="decision"]
model=[r for r in dec if r.get("tier") in ("smart","fast")]
via=collections.Counter(r.get("answer_via") for r in model)
if len(model)<10: problems.append("only %d model decisions"%len(model))
if via.get("tool",0)!=len(model): problems.append("not every model decision was answered by the tool: %s"%dict(via))
lost=[r for r in dec if match_review.LOST.search(str(r.get("fallback") or "")) or r.get("answer_via")=="lost"]
if lost: problems.append("%d LOST decisions, e.g. %s"%(len(lost),lost[0].get("fallback")))
corrected=[r for r in model if r.get("answer_invalid")==1]
if len(corrected)!=1: problems.append("%d decisions corrected an invalid answer (expected exactly 1)"%len(corrected))
types=sorted(set(r.get("type") for r in model))
for need in ("mulligan","play"):
    if need not in types: problems.append("no %s decision answered by the tool"%need)
tools=[r for r in rows if r.get("t")=="context_tool"]
answers=[r for r in tools if r.get("request","").startswith("TOOL CALL answer ")]
bad=[r for r in answers if r.get("result","").startswith("ERROR")]
if len(bad)!=1: problems.append("%d invalid answer calls answered with an error (expected 1)"%len(bad))
if not [r for r in tools if r.get("request","").startswith("TOOL CALL set_plan ") and r.get("result","").startswith("Plan recorded")]:
    problems.append("no set_plan call recorded a plan")
if not [r for r in tools if r.get("request","").startswith("TOOL CALL memory_search ") and not r.get("result","").startswith("ERROR")]:
    problems.append("no lookup was served in an answer conversation")
if any((r.get("raw_reply") or "").startswith("TOOL CALL") for r in model): problems.append("a decision row recorded the call markup, not the answer")
if any(r.get("tier")=="ai" for r in dec): problems.append("a decision fell back to the Forge AI")
reqs=[json.loads(l) for l in open(sdir+"/fake_requests.jsonl")]
offered=[r for r in reqs if "answer" in (r.get("tools_offered") or [])]
if len(offered)!=len(reqs): problems.append("%d of %d requests did not offer the answer tool"%(len(reqs)-len(offered),len(reqs)))
if any(r.get("tool_choice")!="auto" for r in reqs): problems.append("a request did not send tool_choice auto: %s"%sorted(set(str(r.get("tool_choice")) for r in reqs)))
if any(r.get("reply") for r in reqs): problems.append("the fake model answered in text")
if any(r.get("has_authorization") for r in reqs): problems.append("authorization header sent to loopback")
log=open(d+"/game.log",errors="replace").read()
if "[FALLBACK->AI]" in log: problems.append("[FALLBACK->AI] in log")
# Every decision goes through the call (owner, 2026-10-15): no tool ask may offer a text answer.
import re
TEXT_FORMAT=re.compile(r"\b(?:CHOICE|PICKS|BLOCKS|ALLOC|ATTACKS|ATTACKERS|SIMULATE|STEPS|YIELD|PROFILE|LINES|NUMBER|CARD):\s*<"
    r"|\x60(?:PLAN|STEPS|YIELD|PROFILE|LINES|SIMULATE|CHOICE|PICKS|CARD|NUMBER):|(?:[Ee]nd|[Rr]eply|[Aa]nswer) with (?:EXACTLY|exactly)"
    r"|KEEP or MULLIGAN|instead of an action, you may reply")
asks=[r for r in rows if r.get("t")=="context_call" and not r.get("round")]
leaks=[m.group() for r in asks for m in [TEXT_FORMAT.search(r.get("prompt") or "")] if m]
if leaks: problems.append("%d tool asks offer a text answer, e.g. %r"%(len(leaks),leaks[0]))
if "[TEXT-FORMAT-LEAK]" in log: problems.append("[TEXT-FORMAT-LEAK] in log")
if "[TEXT-PARSE]" in log: problems.append("[TEXT-PARSE] in log: a decision read text on a tool ask")
if arc!=0: problems.append("defect_analyzer rc=%d"%arc)
facts="model_decisions=%d via=%s types=%s answer_calls=%d invalid=%d corrected_rows=%d fake_requests=%d asks_checked=%d text_formats=0"%(
    len(model),dict(via),",".join(types),len(answers),len(bad),len(corrected),len(reqs),len(asks))
print(("FAIL "+"; ".join(problems)+" | "+facts) if problems else "PASS "+facts)
EOF
)"
        case "$VERDICT" in PASS*) pass answertool "${VERDICT#PASS }";; *) fail answertool "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- cacheorder
# The answertool game under CONTEXT_PROFILE=v5-cache (2026-11-13): the state opens with the append-only record
# (finished turns, card text when first seen), so each first-round message starts with the previous one's record and
# the provider's prompt cache reads it. It would fail if a record line were rewritten or something were put before it
# (a counter, a turn stamp, the archive lines), if a REVEALS TO YOU block came back, if the record stayed empty, or if
# the profile or its observation version were not stamped.
if has_stage cacheorder; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail cacheorder "no compiled classes"; else
    dir="$OUT/cacheorder"; sdir="$OUT/cacheorder-server"; mkdir -p "$dir" "$sdir"
    : > "$sdir/fake_requests.jsonl"
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy first --answer-tool \
        --log "$sdir/fake_requests.jsonl" >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail cacheorder "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "cacheorder: LLM seat A on loopback fake model answering by calls, ANSWER_TOOL=1 MEMORY_TOOLS=1 under v5-cache"
      play cacheorder 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" ANSWER_TOOL=1 MEMORY_TOOLS=1 CONTEXT_PROFILE=v5-cache \
          SMART_BUDGET=150 FAST_BUDGET=150 GAME_CAP_MS=180000
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail cacheorder "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
        ( cd "$REPO" && python3 eval/prefix_stability.py "$dir" --json ) >"$dir/prefix.json" 2>"$dir/prefix.err"
        VERDICT="$(cd "$REPO/eval" && python3 - "$dir" "$ARC" <<'EOF'
import glob,json,sys
d,arc=sys.argv[1],int(sys.argv[2]); problems=[]
rows=[]
for f in glob.glob(d+"/game-*.jsonl"):
    for line in open(f):
        try: rows.append(json.loads(line))
        except Exception: pass
game=next((r for r in rows if r.get("t")=="game"),None)
if not game: problems.append("no game line")
else:
    if game.get("context_profile")!="v5-cache": problems.append("context_profile=%r"%game.get("context_profile"))
    if game.get("observation_version")!="observation-faithful-v56+cache-v4":
        problems.append("observation_version=%r (move this pin WITH SeatObservation.VERSION/CACHE_VERSION)"%game.get("observation_version"))
model=[r for r in rows if r.get("t")=="decision" and r.get("tier") in ("smart","fast")]
if len(model)<10: problems.append("only %d model decisions"%len(model))
if any(r.get("t")=="decision" and r.get("tier")=="ai" for r in rows): problems.append("a decision fell back to the Forge AI")
try: rep=json.load(open(d+"/prefix.json"))
except Exception as e: rep={"seats":[],"problems":["prefix_stability.py gave no report: %s"%e]}
problems+=rep["problems"]
seats=rep["seats"]
if not seats: problems.append("no first-round model messages")
for s in seats:
    if not s["cache_ordered"]: problems.append("%s: no message opens with the record"%s["seat"])
    if not s["median_record_share"]: problems.append("%s: the record is empty in the median message"%s["seat"])
asks=[r.get("prompt") or "" for r in rows if r.get("t")=="context_call" and r.get("round")==0]
late=[p for p in asks if p.startswith("THE GAME SO FAR (") and "\n<archive>\n" not in p]
if late: problems.append("%d messages with a record lack the archive lines after it"%len(late))
early=[p for p in asks if "<archive>\n" in p and "== Turn " not in p.split("<archive>\n")[0]]
if early: problems.append("%d messages put the archive lines before the state"%len(early))
log=open(d+"/game.log",errors="replace").read()
if "[OBSERVATION] observation-faithful-v56+cache-v4 " not in log: problems.append("observer never announced the cache order in the log")
if "[FALLBACK->AI]" in log: problems.append("[FALLBACK->AI] in log")
if "[TEXT-PARSE]" in log: problems.append("[TEXT-PARSE] in log")
if arc!=0: problems.append("defect_analyzer rc=%d"%arc)
facts="model_decisions=%d "%len(model)+" ".join("%s:messages=%d,median_chars=%d,shared=%s,record=%s,rounds=%s"%(
    s["seat"],s["decisions"],s["median_message_chars"],s["median_shared_prefix_share"],s["median_record_share"],
    s["rounds_per_decision"]) for s in seats)
print(("FAIL "+"; ".join(problems)+" | "+facts) if problems else "PASS "+facts)
EOF
)"
        case "$VERDICT" in PASS*) pass cacheorder "${VERDICT#PASS }";; *) fail cacheorder "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- faithful
# The same loopback game under CONTEXT_PROFILE=v4-faithful: proves the viewer-aware renderer runs in a
# real game (not only in fixtures), that no prompt repeats the legend (v24: said once in the system prompt), that menu options and
# state share seat-local handles, that no legacy engine-id reference leaks, and that provenance stamps
# the faithful profile, all under the unchanged analyzer gates.
if has_stage faithful; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail faithful "no compiled classes"; else
    dir="$OUT/faithful"; sdir="$OUT/faithful-server"; mkdir -p "$dir" "$sdir"
    : > "$sdir/fake_requests.jsonl"
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy pass --log "$sdir/fake_requests.jsonl" \
        --memory-call 4 >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail faithful "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "faithful: LLM seat A on loopback fake model (port $PORT) under CONTEXT_PROFILE=v4-faithful, MEMORY_TOOLS=1"
      play faithful 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" MEMORY_TOOLS=1 NATIVE_TOOLS=0 CONTEXT_PROFILE=v4-faithful SMART_BUDGET=40 FAST_BUDGET=40
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail faithful "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
        VERDICT="$(python3 - "$dir" "$ARC" <<'EOF'
import glob,json,os,sys,re
d=sys.argv[1]; arc=int(sys.argv[2]); problems=[]; facts=[]
files=glob.glob(d+"/game-*.jsonl")
if len(files)!=1: print("FAIL jsonl files=%d"%len(files)); sys.exit(0)
game=None; calls=[]; tools=[]; ai_rows=0; model_rows=0
for line in open(files[0]):
    try: r=json.loads(line)
    except Exception: continue
    t=r.get("t")
    if t=="game": game=r
    elif t=="decision":
        if r.get("tier")=="ai": ai_rows+=1
        if r.get("tier") in ("smart","fast"): model_rows+=1
    elif t=="context_call": calls.append(r)
    elif t=="context_tool": tools.append(r)
if game is None: problems.append("no game row")
else:
    if game.get("context_profile")!="v4-faithful": problems.append("context_profile=%s"%game.get("context_profile"))
    if game.get("memory_tools") is not True: problems.append("memory_tools not stamped")
    if game.get("harness_epoch")!=os.environ["HARNESS_EPOCH_PIN"]: problems.append("harness_epoch=%s"%game.get("harness_epoch"))
    facts.append("winner=%s turns=%s context_sha=%s"%(game.get("winner"),game.get("turns"),game.get("context_sha")))
if ai_rows: problems.append("%d tier=ai rows"%ai_rows)
if model_rows<5: problems.append("only %d model-tier rows"%model_rows)
if len(calls)<5: problems.append("only %d context_call rows"%len(calls))
legend=0; handles=0; legacy=0; menu_handles=0; observed=0
mull=0; rules_leak=0
for r in calls:
    p=r.get("prompt") or ""
    # The mulligan ask shows only the opening hand (no board exists yet); it carries no observation.
    if "KEEP" in p and "MULLIGAN" in p and "DECISION:" not in p: mull+=1; observed+=1; continue
    if "| priority: " in p: observed+=1   # the faithful header (v24 no longer prints its version)
    if "LEGEND: @N" in p: legend+=1   # v24: the legend is said once, in the system prompt, never per message
    handles+=len(re.findall(r" @\d+", p))
    legacy+=len(re.findall(r"[A-Za-z\]]@\d+", p))          # the legacy candidateLabel form: Name[...]@id
    menu_handles+=len(re.findall(r"\n\s+\d+\) (?:CAST|PLAY LAND) [^\n]*@\d+", p))
    # Default-off provenance: without RULES_TOOL=1 the rules grammar must never appear, so this
    # stage keeps prompts byte-identical to a run that has no rules tool at all.
    if "RULES TOOL" in p: rules_leak+=1
if observed<len(calls): problems.append("%d/%d prompts lack the faithful observation header"%(len(calls)-observed,len(calls)))
# docs/STANDARDS.md section 8: no option a faithful ask offers is cut short.
cut=sum(len(re.findall(r"(?m)^\s+\d+\) [^\n]*\.\.\.\]?$", r.get("prompt") or "")) for r in calls)
if cut: problems.append("%d menu options cut short (ending in ...) in faithful prompts"%cut)
if legend: problems.append("%d/%d prompts repeat the legend (v24 says it once, in the system prompt)"%(legend,len(calls)))
if handles<20: problems.append("only %d seat handles across all prompts"%handles)
if legacy: problems.append("%d legacy engine-id references (Name@id) leaked into faithful prompts"%legacy)
if menu_handles<3: problems.append("menu options carrying handles: %d (<3)"%menu_handles)
if rules_leak: problems.append("%d faithful prompts advertised RULES TOOL without RULES_TOOL=1 (default-off provenance broken)"%rules_leak)
ok_tools=[x for x in tools if not str(x.get("result","")).startswith("ERROR")]
if len(ok_tools)<2: problems.append("successful tool rows %d (<2)"%len(ok_tools))
log=open(d+"/game.log",errors="replace").read()
if "[OBSERVATION] observation-faithful-v56" not in log: problems.append("observer never announced itself in the log")
if "state unavailable" in log or "state unavailable" in "".join((r.get("prompt") or "") for r in calls): problems.append("renderer threw (state unavailable)")
if "[FALLBACK->AI]" in log: problems.append("[FALLBACK->AI] present")
if arc!=0: problems.append("defect_analyzer rc=%d"%arc)
facts.append("model_rows=%d context_calls=%d mulligan_asks=%d handles=%d menu_handles=%d tool_rows=%d/%d"%(model_rows,len(calls),mull,handles,menu_handles,len(ok_tools),len(tools)))
print(("FAIL " if problems else "PASS ")+"; ".join(problems+facts))
EOF
)"
        case "$VERDICT" in PASS*) pass faithful "${VERDICT#PASS }";; *) fail faithful "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- rules (RULES_TOOL)
# A loopback game with RULES_TOOL=1 + MEMORY_TOOLS=1: the real RulesTool lookup runs end to end
# (the fake model answers one tool prompt with `RULES SEARCH`), the game stamps rules provenance,
# every prompt carries the RULES grammar while it is on, and no single result exceeds the page cap.
if has_stage rules; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikeGui.class" ]; then fail rules "no compiled classes"; else
    dir="$OUT/rules"; sdir="$OUT/rules-server"; mkdir -p "$dir" "$sdir"
    : > "$sdir/fake_requests.jsonl"
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy pass --log "$sdir/fake_requests.jsonl" \
        --rules-call 1 >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail rules "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "rules: LLM seat A on loopback fake model, RULES_TOOL=1 + MEMORY_TOOLS=1 (comprehensive-rules lookup)"
      play rules 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" MEMORY_TOOLS=1 NATIVE_TOOLS=0 RULES_TOOL=1 CONTEXT_PROFILE=v4-faithful \
          RULES_FILE="$REPO/data/rules/MagicCompRules.txt" SMART_BUDGET=60 FAST_BUDGET=60
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail rules "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
        VERDICT="$(python3 - "$dir" "$ARC" <<'EOF'
import glob,json,sys,re
d=sys.argv[1]; arc=int(sys.argv[2]); problems=[]; facts=[]
files=glob.glob(d+"/game-*.jsonl")
if len(files)!=1: print("FAIL jsonl files=%d"%len(files)); sys.exit(0)
game=None; calls=[]; tools=[]; ai_rows=0
for line in open(files[0]):
    try: r=json.loads(line)
    except Exception: continue
    t=r.get("t")
    if t=="game": game=r
    elif t=="decision":
        if r.get("tier")=="ai": ai_rows+=1
    elif t=="context_call": calls.append(r)
    elif t=="context_tool": tools.append(r)
if game is None: problems.append("no game row")
else:
    if game.get("rules_tool") is not True: problems.append("rules_tool not stamped true (%s)"%game.get("rules_tool"))
    if game.get("rules_tool_version")!="rules-tool-v3": problems.append("rules_tool_version=%s"%game.get("rules_tool_version"))
    if game.get("rules_effective")!="September 25, 2026": problems.append("rules_effective=%s"%game.get("rules_effective"))
    facts.append("winner=%s turns=%s rules_effective=%s"%(game.get("winner"),game.get("turns"),game.get("rules_effective")))
if ai_rows: problems.append("%d tier=ai rows"%ai_rows)
rtools=[x for x in tools if str(x.get("request","")).startswith("RULES")]
ok=[x for x in rtools if not str(x.get("result","")).startswith("ERROR")]
if not ok: problems.append("no successful RULES context_tool row (%d RULES of %d tool rows)"%(len(rtools),len(tools)))
else:
    res=str(ok[0].get("result",""))
    if "509" not in res: problems.append("RULES result lacks a rule number: %s"%res[:90])
    # Context bound: a rules reply must never dump a wall of text (page cap 1200 + header).
    big=[x for x in ok if len(str(x.get("result","")))>1500]
    if big: problems.append("%d RULES results exceed the page cap (<1500 chars)"%len(big))
    facts.append("rules_tool_rows=%d/%d first_result=%d_chars"%(len(ok),len(rtools),len(res)))
offered=sum(1 for r in calls if "RULES TOOL rules-tool-v3" in (r.get("prompt") or ""))
if calls and offered<len(calls): problems.append("%d/%d prompts lack the RULES grammar line"%(len(calls)-offered,len(calls)))
log=open(d+"/game.log",errors="replace").read()
if "[RULES] rules-tool-v3 wired" not in log: problems.append("the tool never announced itself in the log")
if "[FALLBACK->AI]" in log: problems.append("[FALLBACK->AI] present")
if arc!=0: problems.append("defect_analyzer rc=%d"%arc)
facts.append("context_calls=%d rules_prompts=%d/%d"%(len(calls),offered,len(calls)))
print(("FAIL " if problems else "PASS ")+"; ".join(problems+facts))
EOF
)"
        case "$VERDICT" in PASS*) pass rules "${VERDICT#PASS }";; *) fail rules "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- turnchat (TURN_CHAT)
# A loopback game with TURN_CHAT=1: the seat keeps this turn's decisions in its conversation, each as its
# calls, results and reasoning (OpenRouter: pass reasoning_details back unchanged and in order). Fails if a
# request is not a valid tool-call sequence (a call without its result before the next message: the bug
# the first run of this stage found), if no ask carries the turn's earlier decisions, if an earlier answer
# comes back as text instead of its call, if any decision is not answered by the tool, or if the game line
# does not stamp turn_chat.
if has_stage turnchat; then
  if [ ! -f "$CLASSES/forge/spike/ChatSessionBridge.class" ]; then fail turnchat "no compiled classes"; else
    dir="$OUT/turnchat"; sdir="$OUT/turnchat-server"; mkdir -p "$dir" "$sdir"
    : > "$sdir/fake_requests.jsonl"
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy first --answer-tool --native-calls 3 \
        --log "$sdir/fake_requests.jsonl" >"$sdir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$sdir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail turnchat "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "turnchat: LLM seat A on loopback fake model, TURN_CHAT=1 ANSWER_TOOL=1 MEMORY_TOOLS=1 under v4-faithful"
      play turnchat 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=openrouter:fake/harness-model FAST_MODEL=openrouter:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" ANSWER_TOOL=1 MEMORY_TOOLS=1 CONTEXT_PROFILE=v4-faithful TURN_CHAT=1 \
          SMART_BUDGET=150 FAST_BUDGET=150 GAME_CAP_MS=180000
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$dir"; then fail turnchat "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$dir" --json "$dir/defects.json" ) >"$dir/defects.txt" 2>&1; ARC=$?
        VERDICT="$(python3 - "$dir" "$sdir" "$ARC" <<'EOF'
import collections,glob,json,sys
d,sdir,arc=sys.argv[1],sys.argv[2],int(sys.argv[3]); problems=[]
rows=[]
for f in glob.glob(d+"/game-*.jsonl"):
    for line in open(f):
        try: rows.append(json.loads(line))
        except Exception: pass
game=next((r for r in rows if r.get("t")=="game"),None)
if not game: problems.append("no game line")
elif game.get("turn_chat") is not True or game.get("turn_chat_version")!="turn-chat-v2":
    problems.append("turn_chat=%r version=%r"%(game.get("turn_chat"),game.get("turn_chat_version")))
# The chat stamp (one_chat_version, the carried-decision cap) is on every game line; pinned here, the one stage that runs the chat bridge (move it WITH
# ChatSessionBridge.VERSION; eval/tests/test_versions.py checks every stamp is pinned).
if game and game.get("one_chat_version")!="one-chat-v4":
    problems.append("one_chat_version=%r"%game.get("one_chat_version"))
model=[r for r in rows if r.get("t")=="decision" and r.get("tier") in ("smart","fast")]
via=collections.Counter(r.get("answer_via") for r in model)
if len(model)<10: problems.append("only %d model decisions"%len(model))
if via.get("tool",0)!=len(model): problems.append("not every decision answered by the tool: %s"%dict(via))
reqs=[json.loads(l) for l in open(sdir+"/fake_requests.jsonl") if l.strip()]
seq=[r["sequence_problems"] for r in reqs if r.get("sequence_problems")]
if seq: problems.append("%d requests are not valid tool-call sequences, e.g. %s"%(len(seq),seq[0][:2]))
carried=[r for r in reqs if r.get("earlier_turn_note")]
if not carried: problems.append("no request carried the earlier decisions of its turn")
text=sum(r.get("assistant_text_only",0) for r in reqs)
if text: problems.append("%d earlier answers came back as text, not as their calls"%text)
log=open(d+"/game.log",errors="replace").read()
for bad in ("[FALLBACK->AI]","[TEXT-PARSE]","[TEXT-FORMAT-LEAK]"):
    if bad in log: problems.append(bad+" in the log")
if arc!=0: problems.append("defect_analyzer rc=%d (see defects.txt)"%arc)
facts="requests=%d carried_turn_history=%d max_assistant_msgs=%d decisions=%d"%(len(reqs),len(carried),max([r.get("assistant_messages",0) for r in reqs] or [0]),len(model))
print(("FAIL " if problems else "PASS ")+"; ".join(problems+[facts]))
EOF
)"
        case "$VERDICT" in PASS*) pass turnchat "${VERDICT#PASS }";; *) fail turnchat "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- lines (written solutions)
# A line a person wrote is proven by playing it, not by a search finding it (docs/harness/HARD-PUZZLES.md, section
# 4). Fails if: the model seat on a script: spec does not play h_1's 16 lines or h_0's 11 to the acceptance state
# (h_0 pays Gitaxian Probe with life, which the menu hid until epoch 68), or a line naming no option on the menu is
# played anyway, or h_1's result row lacks harness_epoch or the five budget fields. The misspelt copy still solves
# after its drift (the do-nothing sacrifice takes the first two Mountains), which is why the verdict reads the drift
# and not the solve.
if has_stage lines; then
  if [ ! -f "$CLASSES/forge/spike/ScriptBridge.class" ]; then fail lines "no compiled classes"; else
    dir="$OUT/lines"; rm -rf "$dir"; mkdir -p "$dir"
    sed 's/^Mountain; Mountain$/Mountains; Mountain/' "$REPO/eval/puzzles/hard/h_1.pzl" > "$dir/h_1-typo.pzl"
    ( cd "$REPO" && env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY python3 eval/puzzles/puzzle_baselines.py --build "${ACC_BUILD:-$OUT}" \
        --forge "$FORGE" line --pzl eval/puzzles/hard/h_1.pzl --out-dir "$dir/played" ) >"$dir/played.log" 2>&1; GRC=$?
    ( cd "$REPO" && env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY python3 eval/puzzles/puzzle_baselines.py --build "${ACC_BUILD:-$OUT}" \
        --forge "$FORGE" line --pzl "$dir/h_1-typo.pzl" --out-dir "$dir/typo" ) >"$dir/typo.log" 2>&1; TRC=$?
    ( cd "$REPO" && env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY python3 eval/puzzles/puzzle_baselines.py --build "${ACC_BUILD:-$OUT}" \
        --forge "$FORGE" line --pzl eval/puzzles/hard/h_0.pzl --out-dir "$dir/h_0" ) >"$dir/h_0.log" 2>&1; HRC=$?
    # The model seat's result row carries the epoch puzzle_score.py refuses to pool across, and what the attempt spent
    # (pr-review of #282: nothing failed when either was dropped).
    ROWP=$(python3 - "$dir/played/puzzle-results.jsonl" <<'PY'
import json, os, sys
try:
    rows = [json.loads(l) for l in open(sys.argv[1]) if l.strip()]
except Exception as e:
    print("no result rows: %s" % e); sys.exit()
r = rows[-1] if rows and isinstance(rows[-1], dict) else {}
p = []
if r.get("harness_epoch") != os.environ["HARNESS_EPOCH_PIN"]: p.append("harness_epoch=%r (move HARNESS_EPOCH_PIN WITH HARNESS_EPOCH)" % r.get("harness_epoch"))
for k in ("model_calls", "prompt_tokens", "completion_tokens", "model_ms", "lookups"):
    if not isinstance(r.get(k), int): p.append("%s=%r" % (k, r.get(k)))
if isinstance(r.get("model_calls"), int) and r["model_calls"] < 1: p.append("model_calls=0 for a played line")
# Issue #378: the decisions a dead bridge lost, which puzzle_score.py refuses; a written line has a live bridge.
if r.get("bridge_down_decisions") != 0: p.append("bridge_down_decisions=%r for a bridge that answered" % r.get("bridge_down_decisions"))
print("; ".join(p) or "ok")
PY
)
    if [ "$GRC" = 0 ] && grep -Eq "seed +[0-9]+ +played$" "$dir/played.log" && [ "$TRC" = 1 ] && grep -q "drift: " "$dir/typo.log" \
        && [ "$HRC" = 0 ] && grep -Eq "seed +[0-9]+ +played$" "$dir/h_0.log" && [ "$ROWP" = ok ]; then
      pass lines "h_1 and h_0 written lines played and solved; the misspelt copy drifted (exit 1); the row has its epoch and spend"
    else
      fail lines "h_1 rc=$GRC (want 0, played), misspelt rc=$TRC (want 1, a drift), h_0 rc=$HRC (want 0); row: ${ROWP:-the check printed nothing}: see $dir"
    fi
  fi
fi

# ---------------------------------------------------------------- scoring (end to end)
# A puzzle and a panel cell, each played on THIS build through the launcher a paid run uses and scored by
# the scorer a report uses. Until 2026-10-16 (independent review M4) no stage scored anything, and the
# puzzle hash mismatch (the result and the frozen suite hashed a puzzle file differently, a0f4698)
# surfaced only in a paid run. Fails if: puzzle_solve.py does not run the seat on the loopback model;
# puzzle_score.py refuses the result (suite or puzzle hash, solver, attempts); run_batch.py --panel does
# not stamp a game line panel_score.py accepts (deck pin, engine, overlay, benchmark version, condition,
# gates); the puzzle directory lacks its full record (Transcript: one answered call per loopback request, the
# engine log, archive_run.check_record clean); or the overlay the launcher ran is not this checkout (drift).
# The panel game runs from this build through run_batch.py --build, as a paid game does; the checkout is never written.
if has_stage scoring; then
  if [ ! -f "$CLASSES/forge/spike/LlmSpikePuzzle.class" ]; then fail scoring "no compiled classes"; else
    dir="$OUT/scoring"; rm -rf "$dir"; mkdir -p "$dir"
    : > "$dir/fake_requests.jsonl"
    python3 "$REPO/eval/fake_model_server.py" --port 0 --policy first --answer-tool \
        --log "$dir/fake_requests.jsonl" >"$dir/fake_server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$dir/fake_server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail scoring "fake model server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "scoring: one open puzzle on the loopback model through puzzle_solve.py, scored as a pilot"
      ( cd "$REPO" && env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" \
          python3 eval/puzzles/puzzle_solve.py --suite eval/suites/puzzles-forge-builtin-v3.json --split open --ids forge-PP20 \
          --k 1 --model openrouter:fake/harness-model --budget-usd 0.01 --out "$dir/puzzle" --build "${ACC_BUILD:-$OUT}" --forge "$FORGE" -j 1 ) \
          >"$dir/puzzle_solve.log" 2>&1; PRC=$?
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      ( cd "$REPO" && python3 eval/puzzles/puzzle_score.py --suite eval/suites/puzzles-forge-builtin-v3.json --split open --k 1 \
          --ids forge-PP20 --json "$dir/puzzle_score.json" "$dir/puzzle" ) >"$dir/puzzle_score.log" 2>&1; SRC=$?
      say "scoring: one mirror panel cell (random pilot, one seed, both seats) through run_batch.py --panel"
      # From this build, as a paid game runs (run_batch.GameBuild): the launcher's JVM flags, the Forge checkout never
      # written, and the game counted only when its class-load log shows the harness loaded from $CLASSES.
      ( cd "$REPO" && python3 eval/run_batch.py --panel mirror --panel-cells ant-storm --seeds 7800 --exploratory --jobs 1 \
          --budget-usd 0.01 --controller-a random --build "$(dirname "$CLASSES")" --forge-home "$FORGE" --out "$dir/panel" \
          --cap-minutes 10 --retries 0 ) >"$dir/panel_batch.log" 2>&1; BRC=$?
      ( cd "$REPO" && python3 eval/panel_score.py "$dir/panel" --panel mirror --json ) >"$dir/panel_score.json" 2>"$dir/panel_score.err"
      if ! find "$dir/panel" -name 'classload-*.log' -exec grep -Fl "forge.spike.LlmSpikeGui source: file:$CLASSES/" {} + 2>/dev/null | grep -q .; then
        fail scoring "the panel game did not load LlmSpikeGui from $CLASSES"
      else
        VERDICT="$(REPO="$REPO" python3 - "$dir" "$PRC" "$SRC" "$BRC" <<'EOF'
import json,os,sys
d,prc,src,brc=sys.argv[1],int(sys.argv[2]),int(sys.argv[3]),int(sys.argv[4]); problems=[]; facts=[]
if prc!=0: problems.append("puzzle_solve rc=%d"%prc)
if src!=0: problems.append("puzzle_score refused or failed rc=%d: %s"%(src,open(d+"/puzzle_score.log").read()[-300:]))
else:
    rep=json.load(open(d+"/puzzle_score.json"))
    if not rep.get("pilot"): problems.append("a one-puzzle score was not marked PILOT")
    if rep["aggregate"]["n_puzzles"]!=1: problems.append("pilot scored %d puzzles"%rep["aggregate"]["n_puzzles"])
    facts.append("puzzle forge-PP20 scored as pilot (solver %s)"%rep.get("solver"))
reqs=[l for l in open(d+"/fake_requests.jsonl") if l.strip()]
if not reqs: problems.append("the puzzle seat never asked the loopback model")
sys.path.insert(0, os.path.join(os.environ["REPO"], "eval")); import archive_run
gaps, rec = archive_run.check_record(d+"/puzzle")
if gaps: problems.append("the full record has gaps: %s"%gaps[:3])
if rec["http_calls"]!=len(reqs) or rec["unanswered"]: problems.append("%d recorded http calls (%d unanswered) for %d model requests"%(rec["http_calls"],len(rec["unanswered"]),len(reqs)))
if rec["attempts_with_record"]<1 or rec["engine_files"]<1: problems.append("no transcript-v1 record on the puzzle row: %s"%rec)
else: facts.append("full record: %d http calls, %d engine logs"%(rec["http_calls"],rec["engine_files"]))
if brc!=0: problems.append("run_batch --panel rc=%d"%brc)
try:
    pr=json.load(open(d+"/panel_score.json"))
except Exception as e:
    pr=None; problems.append("panel_score wrote no report: %s %s"%(e,open(d+"/panel_score.err").read()[-300:]))
if pr:
    if pr.get("benchmark_version_problem"): problems.append("benchmark version: %s"%pr["benchmark_version_problem"])
    if pr.get("condition_problems"): problems.append("condition: %s"%pr["condition_problems"])
    if pr.get("problems"): problems.append("panel problems: %s"%pr["problems"])
    if pr.get("gate_failures"): problems.append("gates: %s"%pr["gate_failures"])
    if len(pr.get("missing",[]))!=15: problems.append("missing=%d cells (expected the 15 not played)"%len(pr.get("missing",[])))
    bv=pr.get("benchmark_version"); facts.append("panel cell ant-storm scored, benchmark version %s"%(bv.get("id") if isinstance(bv,dict) else bv))
print(("FAIL " if problems else "PASS ")+"; ".join(problems+facts))
EOF
)"
        case "$VERDICT" in PASS*) pass scoring "${VERDICT#PASS }";; *) fail scoring "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- jev (Decisions bridge on loopback)
# A jev: seat end to end with no model: eval/fake_decisions_server.py answers in the Decisions API shapes with seeded
# random probabilities and records each request whole. Fails if: the puzzle launcher or the game does not run the seat
# on the stub; a request carries a key, is refused, or lacks a state or typed questions; an asked decision is not
# answered by the `answer` call; a decision falls back to the Forge AI, reads text or is lost to a dead bridge; the
# game line or the puzzle row lacks the bridge version (pinned by literal: move it WITH DecisionsBridge.VERSION); or a
# [JEV-NO-ANSWER] line names a transport or malformed-answer failure (the stub always answers). The decisions the
# bridge does not ask are counted with their reasons in the PASS line.
if has_stage jev; then
  if [ ! -f "$CLASSES/forge/spike/DecisionsBridge.class" ]; then fail jev "no compiled classes"; else
    dir="$OUT/jev"; rm -rf "$dir"; mkdir -p "$dir"
    : > "$dir/requests.jsonl"
    python3 "$REPO/eval/fake_decisions_server.py" --port 0 --policy random --seed 7 \
        --log "$dir/requests.jsonl" >"$dir/server.out" 2>&1 &
    FAKE_PID=$!
    PORT=""; for i in 1 2 3 4 5 6 7 8 9 10; do PORT="$(awk '/^LISTENING/{print $2}' "$dir/server.out" 2>/dev/null)"; [ -n "$PORT" ] && break; sleep 0.5; done
    if [ -z "$PORT" ]; then fail jev "fake decisions server did not start"; kill $FAKE_PID 2>/dev/null; else
      say "jev: one open puzzle and one short game with a jev: seat on the loopback Decisions server"
      ( cd "$REPO" && env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" \
          python3 eval/puzzles/puzzle_solve.py --suite eval/suites/puzzles-forge-builtin-v3.json --split open --ids forge-PP20 \
          --k 1 --model jev:fake/harness-model --budget-usd 0.01 --out "$dir/puzzle" --build "${ACC_BUILD:-$OUT}" --forge "$FORGE" -j 1 ) \
          >"$dir/puzzle_solve.log" 2>&1; PRC=$?
      NPUZ="$(wc -l < "$dir/requests.jsonl" | tr -d ' ')"
      play jev-game 42 CONTROLLER_A=llm CONTROLLER_B=floor SMART_MODEL=jev:fake/harness-model FAST_MODEL=jev:fake/harness-model \
          OPENROUTER_BASE_URL="http://127.0.0.1:$PORT/v1" ANSWER_TOOL=1 CONTEXT_PROFILE=v4-faithful \
          SMART_BUDGET=150 FAST_BUDGET=150 GAME_CAP_MS=180000 JEV_PROBE_OUT="$OUT/jev-game/probe.jsonl"
      kill $FAKE_PID 2>/dev/null; wait $FAKE_PID 2>/dev/null
      if ! check_build_loaded "$OUT/jev-game"; then fail jev "JVM did not load LlmSpikeGui from $CLASSES"; else
        ( cd "$REPO" && python3 eval/defect_analyzer.py "$OUT/jev-game" --json "$OUT/jev-game/defects.json" ) >"$OUT/jev-game/defects.txt" 2>&1; ARC=$?
        VERDICT="$(cd "$REPO/eval" && python3 - "$dir" "$OUT/jev-game" "$PRC" "$NPUZ" "$ARC" <<'EOF'
import collections,glob,json,re,sys
import match_review
d,gd,prc,npuz,arc=sys.argv[1],sys.argv[2],int(sys.argv[3]),int(sys.argv[4]),int(sys.argv[5]); problems=[]
PIN="decisions-bridge-v4"
reqs=[json.loads(l) for l in open(d+"/requests.jsonl") if l.strip()]
if any(r.get("has_authorization") for r in reqs): problems.append("authorization header sent to loopback")
if any(r.get("status")!=200 for r in reqs): problems.append("%d requests refused by the stub, e.g. %s"%(sum(r.get("status")!=200 for r in reqs),next(r.get("error") for r in reqs if r.get("status")!=200)))
if any(not r.get("state") or not r.get("questions") for r in reqs): problems.append("a request without a state or questions")
if any(r.get("model")!="fake/harness-model" for r in reqs): problems.append("a request named another model")
if npuz<1: problems.append("the puzzle seat never asked the stub")
if len(reqs)-npuz<10: problems.append("only %d game requests"%(len(reqs)-npuz))
if prc!=0: problems.append("puzzle_solve rc=%d"%prc)
prow=[json.loads(l) for f in glob.glob(d+"/puzzle/**/puzzle-results.jsonl",recursive=True)+glob.glob(d+"/puzzle/puzzle-results.jsonl") for l in open(f) if l.strip()]
if not prow: problems.append("no puzzle result row")
elif prow[-1].get("decisions_bridge_version")!=PIN: problems.append("puzzle row decisions_bridge_version=%r (move this pin WITH DecisionsBridge.VERSION)"%prow[-1].get("decisions_bridge_version"))
rows=[]
for f in glob.glob(gd+"/game-*.jsonl"):
    for line in open(f):
        try: rows.append(json.loads(line))
        except Exception: pass
game=next((r for r in rows if r.get("t")=="game"),None)
if not game: problems.append("no game line")
elif game.get("decisions_bridge_version_a")!=PIN: problems.append("decisions_bridge_version_a=%r (move this pin WITH DecisionsBridge.VERSION)"%game.get("decisions_bridge_version_a"))
dec=[r for r in rows if r.get("t")=="decision"]
model=[r for r in dec if r.get("tier") in ("smart","fast")]
via=collections.Counter(r.get("answer_via") for r in model)
if len(model)<10: problems.append("only %d model decisions"%len(model))
if any(r.get("tier")=="ai" for r in dec): problems.append("a decision fell back to the Forge AI")
lost=[r for r in dec if match_review.LOST.search(str(r.get("fallback") or "")) or r.get("answer_via")=="lost"]
log=open(gd+"/game.log",errors="replace").read()
answered=len(re.findall(r"\[JEV [^\]]*\] "+re.escape(PIN)+r" \S+ -> answer ",log))
if answered<10: problems.append("only %d [JEV] answers stamped %s in the game log"%(answered,PIN))
noans=re.findall(r"\[JEV-NO-ANSWER\] (.*)",log)
bad=[n for n in noans if re.search(r"HTTP |no response within|malformed|unreadable|more than \d+ requests|error:",n)]
if "[JEV-REFUSAL]" in log: problems.append("a [JEV-REFUSAL] from a stub that never refuses")
if bad: problems.append("%d no-answers from transport or a malformed answer, e.g. %s"%(len(bad),bad[0][:160]))
unasked=collections.Counter(re.sub(r": not put to a decision model.*","",n) for n in noans if n not in bad)
if len(lost)>sum(unasked.values()): problems.append("%d LOST decisions but only %d unasked"%(len(lost),sum(unasked.values())))
if "[FALLBACK->AI]" in log: problems.append("[FALLBACK->AI] in log")
if "[TEXT-PARSE]" in log: problems.append("[TEXT-PARSE] in log")
if game and game.get("bridge_down_decisions_a"): problems.append("bridge_down_decisions_a=%r for a stub that answered"%game.get("bridge_down_decisions_a"))
if arc!=0: problems.append("defect_analyzer rc=%d"%arc)
# The probe recorder (JevProbe, eval/jev_probe.py) rebuilds each request the seat sent, byte for byte as JSON, and
# labels it with the answer the seat took: a drift between the two would score a later probe run on other requests.
probe=[json.loads(l) for l in open(gd+"/probe.jsonl") if l.strip()] if glob.glob(gd+"/probe.jsonl") else []
if any(p.get("version")!="jev-probe-v1" for p in probe): problems.append("probe rows not stamped jev-probe-v1 (move this pin WITH JevProbe.VERSION)")
# Each probe row first request is one the seat sent, in order; a later request of a decision follows the line, not the stub.
firsts=[dict(p["requests"][0],kind=p.get("kind"),n=len(p["requests"])) for p in probe if p.get("variant")==PIN[len("decisions-bridge-"):] and p.get("requests")]
game_reqs=reqs[npuz:]; at=0; matched=[]
for b in firsts:
    while at<len(game_reqs) and (game_reqs[at]["state"]!=b["state"] or game_reqs[at]["questions"]!=b["questions"]): at+=1
    if at==len(game_reqs): break
    matched.append((b,game_reqs[at])); at+=1
if len(matched)!=len(firsts) or not firsts: problems.append("%d of %d probe requests are requests the seat sent, in order"%(len(matched),len(firsts)))
# A one-request decision: its label is the stub choice, except where the reader combines answers (a repeatable count
# is clamped, positions are assigned greedily).
single=[(b,g) for b,g in matched if b["n"]==1 and b["kind"]!="MANY_REPEAT" and not any(k.startswith("position_") for k in b["questions"])]
mislabel=[1 for b,g in single for k,v in (b.get("expected") or {}).items() if isinstance(v,str) and g["answers"][k].get("choice")!=v]
if mislabel or any(b.get("expected") is None for b,g in single): problems.append("%d probe labels are not the choice the seat took"%(len(mislabel)+sum(b.get("expected") is None for b,g in single)))
facts="probe_rows=%d puzzle_requests=%d game_requests=%d model_decisions=%d via=%s jev_answers=%d unasked=%s winner=%s turns=%s"%(
    len(probe),npuz,len(reqs)-npuz,len(model),dict(via),answered,dict(unasked) or "none",game and game.get("winner"),game and game.get("turns"))
print(("FAIL "+"; ".join(problems)+" | "+facts) if problems else "PASS "+facts)
EOF
)"
        case "$VERDICT" in PASS*) pass jev "${VERDICT#PASS }";; *) fail jev "${VERDICT#FAIL }";; esac
      fi
    fi
  fi
fi

# ---------------------------------------------------------------- gauntlet
if has_stage gauntlet; then
  GB="${ACC_BUILD:-$OUT}"
  if [ ! -f "$GB/classes/forge/spike/LlmSpikeGui.class" ]; then fail gauntlet "no compiled classes"; else
    dir="$OUT/gauntlet"; rm -rf "$dir"; GSTRIDE=3
    # A fixed third of the decks (GAUNTLET_STRIDE=3): the whole gauntlet added 245 s to a 300 s full run on 4 cores.
    # Every third deck spreads over the keyword alphabet and holds both decks with untested tries (kw06, kw12).
    say "gauntlet: the keyword gauntlet (first policy, every third deck) on build $GB"
    ( cd "$REPO" && env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY -u GAUNTLET_POLICY -u GAUNTLET_SEED \
        -u GAUNTLET_TOOLS FORGE_HOME="$FORGE" GAUNTLET_BUILD="$GB" GAUNTLET_STRIDE=$GSTRIDE bash eval/keyword_gauntlet.sh "$dir" ) \
        >"$OUT/gauntlet.log" 2>&1; GRC=$?
    SUMLINE="$(grep -E '^[0-9]+ games, ' "$OUT/gauntlet.log" | tail -1)"
    # The games the stride implies (kw00, kw03, ...: ceil(decks / stride), 10 of 29), counted from the deck list so a deck
    # added or removed moves it: a run that played fewer (a game never started) scanned fewer and failed nothing.
    GDECKS=$(ls "$REPO"/eval/gauntlet/kw*.txt 2>/dev/null | wc -l); GWANT=$(( (GDECKS + GSTRIDE - 1) / GSTRIDE ))
    GGOT="${SUMLINE%% games,*}"
    # The scan prints its summary line last; a run that never reached it (no build, no checkout) failed.
    if [ "$GRC" = 0 ] && [ -n "$SUMLINE" ] && [ "$GGOT" = "$GWANT" ]; then pass gauntlet "$SUMLINE"
    else fail gauntlet "exit $GRC, ${GGOT:-no} of $GWANT games: ${SUMLINE:-no scan summary} (see $OUT/gauntlet.log)"; fi
  fi
fi

# ---------------------------------------------------------------- summary
echo "----"
cat "$SUMMARY"
echo "evidence: $OUT"
if [ "$FAILED" = 0 ]; then echo "HARNESS ACCEPTANCE: PASS"; exit 0; else echo "HARNESS ACCEPTANCE: FAIL"; exit 1; fi
