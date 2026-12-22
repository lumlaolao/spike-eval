#!/usr/bin/env python3
"""Batch driver for the MTG Forge LLM eval.

Orchestrates N headless games, each a separate JVM with per-game env vars (GAME_SEED, SWAP_SEATS, EVAL_OUT, ...),
started from an ISOLATED BUILD: an acceptance OUT's classes/ and classpath.txt (--build DIR, default the newest one
under runs/harness-acceptance compiled from this checkout's overlay), run from the Forge checkout with the game
launcher's own JVM flags. The checkout is never rebuilt for a game, the game line's overlay_sha is the build's, and a
build compiled from another overlay than this worktree's is refused. --from-checkout runs `bash run-llm-headless.sh`
in FORGE_HOME as before (install.sh and mvn install first). Resumable: seed/swap combos whose JSONL
in --out already contains a final game line RECORDED UNDER THIS BATCH'S
CONDITION are skipped. The condition (decks, identities, controllers, models,
context profile, memory tools, checkpoint, shas, cap, plans, env overrides) is
written to <out>/batch-manifest.json on first launch; a later invocation with a
different condition against the same --out is refused, so one directory is
always one experiment. --context-profile, --memory-tools, --rules-tool,
--text-tools, --text-answers, --answer-tool-strict, --lookahead, --one-tier/--two-tier, --no-coaching,
--turn-chat, --tier-fast-types, --reasoning-effort and --match are the only way to set CONDITION_ENV_KEYS (ambient
values are scrubbed, --env is refused for them); unset means the JVM's historical baseline. ONE_CHAT_TURNS and
OPENROUTER_IDLE_MS (and ANSWER_SCHEMA, ANSWER_TOOL_CHOICE, DECKLIST, PLAN_SIDECAR) have no flag: a batch runs their
defaults. The retired arms ONE_CHAT, PLAN_EXECUTE, MULLIGAN_HEURISTIC and SKIP_HEURISTICS were deleted on 2026-12-17;
older manifests that recorded them still resume.

Two modes:
  CITED (default) — the only mode whose numbers may be quoted. Enforces a
    mirror-deck setup (same decklist both seats, distinct identity names),
    forces the plans off, refuses a seat on the Claude CLI (a development lane), and stamps full provenance
    (engine/overlay/deck shas + discipline). Refuses to run on any violation
    or on spike-file drift.
  --exploratory — skips the mirror/heuristic/held-out-seed guards for quick pokes.
    Still stamps provenance (discipline=exploratory) but prints a loud banner
    that the numbers are NOT citable.

Panels and sanity arms (docs/eval/SCORING.md):
  --panel mirror|cross launches every cell of a frozen panel (eval/suites/panels-v1.json), one
    block directory per cell under --out, all capped by one --budget-usd (required). A cross-panel
    cell is the one asymmetric matchup cited mode accepts: its decks must hash to the panel's pins.
  --panel mirror --panel-file eval/suites/panels-heldout-v1.json --open-heldout plays STR-HELDOUT: its
    seeds are the final exam, refused without the flag, and each launch that starts a game is logged.
  --sanity-arms plays floor, random and the loopback fake model (empty and garbage replies) as
    identity A on the scored block's seeds and decks, in <out>__sanity-<arm>; sanity_arms.py
    checks that none of them beats the floor.

Examples:
  # cited mirror run (numbers citable)
  python3 eval/run_batch.py --seeds 1..20 --pairs --deck eval/decks/mardu-energy.txt \
      --controller-a llm --controller-b llm --smart-a openrouter:deepseek/deepseek-v4.1-flash \
      --fast-a openrouter:deepseek/deepseek-v4.1-flash --smart-b ... --fast-b ... --budget-usd 5
  # exploratory poke (not citable; free seats need no budget)
  python3 eval/run_batch.py --seeds 3,7,42 --exploratory --jobs 2 --controller-a random --controller-b ai \
      --deck-a eval/decks/grixis-reanimator.txt --deck-b eval/decks/mardu-energy.txt
  # the mirror panel, a 3-seed block per cell, with its sanity arms
  python3 eval/run_batch.py --panel mirror --seeds 7800..7802 --sanity-arms --budget-usd 6 \
      --controller-a llm --smart-a openrouter:deepseek/deepseek-v4.1-flash \
      --fast-a openrouter:deepseek/deepseek-v4.1-flash --out runs/panel-mirror-deepseek
"""

import argparse
import copy
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import cost_report  # noqa: E402  what a batch directory has cost so far (--budget-usd, the [cost] line)
# Games a dead model bridge played (issue #369) and the log each game names.
from aggregate import (bridge_down_decisions, context_limit_decisions, game_log, log_game_file,  # noqa: E402
                       paired_log, unscorable)
import deck_legality  # noqa: E402  the deck grammar LlmSpikeGui.deckEntries reads (--match: a sideboard)
import seed_policy  # noqa: E402  seed governance (EVAL-DESIGN.md §6.5), the authority
import seed_registry  # noqa: E402  enforcement layer over seed_policy's blocks
import panel_score  # noqa: E402  the panels file: cells, deck pins, published seeds (--panel)
import sanity_arms  # noqa: E402  the zero-cost arms beside a scored block (--sanity-arms)
import benchmark_version  # noqa: E402  the overlay's file list and its hash (OVERLAY_SHA, drift)
import puzzle_format  # noqa: E402  forge_checkout: the Forge checkout, $FORGE_HOME as given

PRINT_LOCK = threading.Lock()

# Repo root = parent of eval/. runs/ and forge-overlay/ live here.
REPO_ROOT = Path(__file__).resolve().parent.parent
PANEL_FILE = REPO_ROOT / "eval" / "suites" / "panels-v1.json"
# Env keys cited mode owns; a user --env override of these is refused.
CITED_FORCED_KEYS = ("PLAN_A", "PLAN_B")
# Set only by their dedicated flags (listed in the module docstring).
# The condition a batch runs when --context-profile is not given: the faithful seat, the same default as
# run-llm-headless.sh. v1-compat (the JVM's own unset default, frozen 2026-12-17: runnable, bytes not maintained)
# carries coaching, a two-sentence reasoning cap and a 25-decision turn cap; it is only ever a named arm.
DEFAULT_CONTEXT_PROFILE = "v4-faithful"
# Reasoning effort is a named condition (owner, 2026-12-17; docs/STANDARDS.md section 8): --reasoning-effort pins
# SMART_REASONING_EFFORT for the run directory; unset sends none, the provider's default. OpenRouter's vocabulary plus
# "none" (reasoning off), and the models whose endpoints list fewer: mirrors OpenRouterBridge.EFFORTS / MODEL_EFFORTS
# (test_run_batch reads the Java), so a value the endpoint refuses stops the batch before its first game.
EFFORTS = ("none", "minimal", "low", "medium", "high", "xhigh", "max")
MODEL_EFFORTS = {"openai/gpt-6-luna": ("none", "low", "medium", "high", "xhigh", "max")}   # listing of 2026-12-19
NO_EFFORT = "provider-default"
CONDITION_ENV_KEYS = ("CONTEXT_PROFILE", "MEMORY_TOOLS", "RULES_TOOL", "NATIVE_TOOLS", "LOOKAHEAD", "ONE_TIER", "NO_COACHING",
                      "ANSWER_TOOL", "ANSWER_TOOL_STRICT", "ANSWER_SCHEMA", "ANSWER_TOOL_CHOICE",
                      "TURN_CHAT", "TIER_FAST_TYPES", "GAME_FORMAT", "PROPOSE_ACTIONS", "PROPOSE_AUDIT",
                      "PROPOSE_TERSE", "PROPOSE_NOTEBOOK", "SMART_REASONING_EFFORT",
                      # A best-of-three match per seed and seating (--match bo3) and its wall-clock cap (three times
                      # GAME_CAP_MS, set with it); unset, one game.
                      "MATCH", "MATCH_CAP_MS",
                      # The Forge AI profile of an ai / ai-log seat (--ai-profile-a / -b); "" = the compiled AiProps
                      # defaults, the opponent every recorded STR-AI score met (issue #381).
                      "AI_PROFILE_A", "AI_PROFILE_B",
                      # A CLI seat's settings: only --claude-cli-effort / --claude-cli-thinking-tokens set them.
                      "CLAUDE_BRIDGE_EFFORT", "CLAUDE_BRIDGE_EFFORT_SMART", "CLAUDE_BRIDGE_EFFORT_FAST",
                      "CLAUDE_CLI_THINKING_TOKENS",
                      # No flag sets these: a batch, a puzzle run and a tournament run their defaults. The chat cap
                      # changes what a chat seat is carried; the stall cut can lose a call to the fixed option
                      # (pr-review of #354).
                      "ONE_CHAT_TURNS", "OPENROUTER_IDLE_MS",
                      # Measurement arms with no flag (the docstring, docs/harness/SETTINGS.md): pinned to their defaults.
                      "DECKLIST", "PLAN_SIDECAR")
# Every name run_batch.py pins from its flags. A launcher that does not go through run_batch.py strips these from the
# shell (STANDARDS section 4).
PINNED_ENV_KEYS = CONDITION_ENV_KEYS
# Condition env keys that a pre-flag manifest could only have recorded as an --env override. The
# resume comparison folds them out of `env_overrides` and back into their own condition field, so a
# directory made with `--env LOOKAHEAD=1` (or PLAN_EXECUTE / TIER_FAST_TYPES) resumes under the flag.
PROMOTED_ENV_KEYS = ("LOOKAHEAD", "PLAN_EXECUTE", "TIER_FAST_TYPES")
# Env keys that DEFINE the run (decks, identities, arms, models, seeding,
# caps, provenance). Cited mode refuses --env overrides of these — otherwise
# e.g. `--env DECK_A=other.txt` would silently break the mirror while the run
# stays stamped "cited". They are also scrubbed from the ambient environment
# in build_env so a stray exported var can't leak into any batch.
RUN_DEFINING_KEYS = (
    "DECK_A", "DECK_B", "DECK_A_NAME", "DECK_B_NAME",
    "CONTROLLER_A", "CONTROLLER_B",
    "SMART_MODEL", "FAST_MODEL",
    "SMART_MODEL_A", "SMART_MODEL_B", "FAST_MODEL_A", "FAST_MODEL_B",
    "GAME_SEED", "SWAP_SEATS", "EVAL_OUT", "GAME_CAP_MS",
    # A game of more seats (PLAYERS) and its seats C and D (multiplayer_args): only their flags set them.
    "PLAYERS", "DECK_C", "DECK_D", "DECK_C_NAME", "DECK_D_NAME", "CONTROLLER_C", "CONTROLLER_D",
    "SMART_MODEL_C", "SMART_MODEL_D", "FAST_MODEL_C", "FAST_MODEL_D", "AI_PROFILE_C", "AI_PROFILE_D",
    "PLAN_C", "PLAN_D",
    "ENGINE_SHA", "OVERLAY_SHA", "DECK_SHA", "RUN_DISCIPLINE",
    "CHECKPOINT_SHA", "SEED_BANK",
    # A price ceiling and a precision filter: only puzzle_solve.py --max-price-at-list / --quantizations set them. A
    # batch scrubs an ambient value and refuses one in --env.
    "OPENROUTER_MAX_PRICE", "OPENROUTER_QUANTIZATIONS",
    # Context shape and the seat's tools are experimental CONDITIONS (they change
    # what the model can see and do); only their flags set them, never the
    # ambient environment or --env.
) + CONDITION_ENV_KEYS
# Settings the JVM reads that change what a seat is given or how its calls go, and that no flag of this script sets:
# the per-model config (token caps, timeouts, reasoning effort), the loop guards, the call deadlines, the endpoint,
# provider routing and the prompt cache, and the run-mode switches that turn a batch game into something else.
# Most are stamped on the game line (aggregate splits on them), but a cited batch must not inherit one from the shell
# unseen: cited mode scrubs them and refuses them in --env. An exploratory batch keeps the shell's values, may set
# them with --env, and records the ambient ones in the manifest (`ambient_env`), so a resume from a shell with other
# values is refused instead of writing a second experiment into the directory.
AMBIENT_CONDITION_KEYS = (
    "OPENROUTER_MODEL_CFG", "SMART_BUDGET", "FAST_BUDGET", "OPENROUTER_TIMEOUT_MS", "CLAUDE_DEADLINE_MS",
    "OPENROUTER_PROVIDER_SORT", "PROMPT_CACHE", "PUZZLE", "PUZZLE_JOBS", "FORK_MODE", "REPLAY_HANDOVER",
)
# OPENROUTER_BASE_URL is not among them: the endpoint (a self-hosted checkpoint, a loopback model) reaches every batch
# from the shell, is stamped on the game line (openrouter_base_url) and splits experiments in aggregate.py.
# Per-knob context overrides (CTX_RECENT_EVENTS, ...) stamp a "+ovr" profile
# name and a different context_sha on the game line. Cited mode refuses them;
# exploratory mode allows them via --env and records them in the manifest.
CTX_OVERRIDE_PREFIX = "CTX_"
# Batch-level record of the condition every game in --out was launched under.
MANIFEST_NAME = "batch-manifest.json"
MANIFEST_SCHEMA = "batch-manifest.v1"
# Manifest fields that DEFINE the condition: a resume whose values differ on
# any of these is refused, because the games would land in one directory as
# two experiments (aggregate.py would keep them apart, but the operator asked
# for one batch, and a silent second condition is exactly the mixing this
# guard exists to prevent).
CONDITION_KEYS = (
    "discipline", "deck_a", "deck_b", "name_a", "name_b",
    "controller_a", "controller_b", "smart_a", "smart_b", "fast_a", "fast_b",
    "plan_a", "plan_b", "context_profile", "memory_tools", "rules_tool", "native_tools", "answer_tool", "answer_tool_strict",
    "lookahead", "one_tier", "no_coaching", "one_chat", "turn_chat", "reasoning_effort", "match",
    "plan_execute", "tier_fast_types", "claude_cli_effort", "claude_cli_thinking_tokens", "propose_actions",
    "propose_audit", "propose_terse", "propose_notebook", "ai_profile_a", "ai_profile_b",
    "ctx_overrides", "checkpoint_sha", "engine_sha", "overlay_sha", "deck_sha",
    "cap_minutes", "shadow_ai", "env_overrides", "fake_policy", "ambient_env",
    # The format and the seats (Commander, PLAYERS=3/4): a directory holds one format and one seat count.
    "game_format", "players", "seats_cd",
    # How each game's JVM was started: "build" (an isolated build, GameBuild) or "checkout" (--from-checkout).
    "launch",
)
# The seats a game of more than two seats adds after A and B.
EXTRA_SEATS = ("c", "d")
# Forge's Commander precons, under the checkout's res/ (a --deck-x that is not a file names one: commander_deck).
PRECON_DIR = "forge-gui/res/quest/commanderprecons"
# --env values that must never be written to a manifest on disk.
SECRET_KEY_HINTS = ("KEY", "TOKEN", "SECRET", "PASSWORD", "CREDENTIAL")


def log(msg):
    with PRINT_LOCK:
        print(msg, flush=True)


def _refuse(msg):
    """Print a clear refusal to stderr and exit 2 (guard violation)."""
    print("run_batch: REFUSING (cited mode): " + msg, file=sys.stderr)
    print("           pass --exploratory to bypass this guard "
          "(numbers become non-citable).", file=sys.stderr)
    sys.exit(2)


def parse_seeds(spec):
    """Accept '1..20' (inclusive range) or '3,7,42' (explicit list) or '5'."""
    spec = spec.strip()
    m = re.fullmatch(r"(-?\d+)\.\.(-?\d+)", spec)
    if m:
        lo, hi = int(m.group(1)), int(m.group(2))
        if hi < lo:
            raise argparse.ArgumentTypeError("seed range end < start: %s" % spec)
        return list(range(lo, hi + 1))
    try:
        return [int(s) for s in spec.split(",") if s.strip()]
    except ValueError:
        raise argparse.ArgumentTypeError("bad --seeds spec: %s" % spec)


# ----------------------------------------------------------- provenance

def _sha12_bytes(b):
    return hashlib.sha256(b).hexdigest()[:12]


def _read_bytes(p):
    try:
        return Path(p).read_bytes()
    except OSError:
        return None


def _engine_sha(forge_home):
    """git -C <forge-home> rev-parse HEAD, or 'unknown' on any failure."""
    try:
        out = subprocess.run(["git", "-C", str(forge_home), "rev-parse", "HEAD"],
                             capture_output=True, text=True, timeout=30)
        sha = out.stdout.strip()
        return sha if out.returncode == 0 and sha else "unknown"
    except (OSError, subprocess.SubprocessError):
        return "unknown"


def _overlay_sha(forge_home):
    """sha256[:12] over every overlay source as INSTALLED under forge_home (benchmark_version.
    overlay_tree_sha over this checkout's file list): the harness classes and the engine patches.
    'unknown' if any is unreadable. It covered only LlmSpikeGui/LlmSpikeHeadless until 2026-10-16."""
    return benchmark_version.overlay_tree_sha(forge_home, benchmark_version.overlay_files(REPO_ROOT))


# The game launcher's JVM flags (forge-overlay/run-llm-headless.sh), the ones a game from an isolated build runs with;
# eval/tests/test_launchers.py keeps the two equal, so a game from a build and one from the checkout run one JVM.
LAUNCHER_JVM_FLAGS = tuple((
    "--add-opens java.desktop/java.beans=ALL-UNNAMED --add-opens java.desktop/javax.swing.border=ALL-UNNAMED "
    "--add-opens java.desktop/javax.swing.event=ALL-UNNAMED --add-opens java.desktop/sun.swing=ALL-UNNAMED "
    "--add-opens java.desktop/java.awt.image=ALL-UNNAMED --add-opens java.desktop/java.awt.color=ALL-UNNAMED "
    "--add-opens java.desktop/sun.awt.image=ALL-UNNAMED --add-opens java.desktop/javax.swing=ALL-UNNAMED "
    "--add-opens java.desktop/java.awt=ALL-UNNAMED --add-opens java.desktop/java.awt.font=ALL-UNNAMED "
    "--add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED "
    "--add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.text=ALL-UNNAMED "
    "--add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED "
    "--add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/java.math=ALL-UNNAMED "
    "--add-opens java.base/java.util.concurrent=ALL-UNNAMED --add-opens java.base/java.net=ALL-UNNAMED "
    "-Xmx4096m -Dio.netty.tryReflectionSetAccessible=true -Dfile.encoding=UTF-8 "
    "-Djava.util.Arrays.useLegacyMergeSort=true -Dsun.java2d.d3d=false -Dapple.awt.UIElement=true").split())
# The launcher's Homebrew JDKs (Apple silicon, then Intel); LAUNCH_JDK_DIRS overrides, as it does for the launcher.
LAUNCH_JDK_DIRS = "/opt/homebrew/opt/openjdk@17 /usr/local/opt/openjdk@17"


CLASS_LOAD = re.compile(r"\] (\S+) source: (\S+)")


def class_sources(text, build_dir, forge):
    """Where the classes of a JVM class-load log (-Xlog:class+load) came from: {"build": n, "checkout": n, "other": n}
    by the file each was read from (the build directory, the Forge checkout, anything else: the JDK, ~/.m2, classes
    defined at run time), with the first checkout class, the harness classes (forge.spike) read from outside the
    build, and whether LlmSpikeGui was read from it."""
    build, home = "file:%s/" % Path(build_dir), "file:%s/" % Path(forge)
    out = {"build": 0, "checkout": 0, "other": 0, "checkout_first": None, "spike_elsewhere": [], "spike_gui": False}
    for name, src in CLASS_LOAD.findall(text):
        where = "build" if src.startswith(build) else "checkout" if src.startswith(home) else "other"
        out[where] += 1
        if where == "checkout" and out["checkout_first"] is None:
            out["checkout_first"] = name
        if name.startswith("forge.spike.") and src.startswith("file:"):
            if where != "build":
                out["spike_elsewhere"].append(name)
            elif name == "forge.spike.LlmSpikeGui":
                out["spike_gui"] = True
    return out


class GameBuild:
    """The isolated build a batch's games run from (puzzle_baselines.Build's rule): an acceptance OUT holding classes/,
    classpath.txt and the overlay-sha.txt its compile stage wrote. Only a build compiled from this worktree's overlay
    runs: there is no stale-build override for a game. Each game is a JVM started from the Forge checkout with the
    launcher's flags (LAUNCHER_JVM_FLAGS) and a class-load log, which run_one reads to prove the game loaded the
    harness from this build and not from the checkout's own target/classes."""

    def __init__(self, build_dir, forge_home):
        import puzzle_baselines as pb             # imports run_batch: loaded here, once run_batch is
        self.checkout_sha = pb.checkout_overlay_sha()
        self.dir = Path(build_dir).expanduser().resolve() if build_dir else pb.newest_acceptance_build(
            self.checkout_sha).resolve()
        self.classes = self.dir / "classes"
        if not (self.classes / "forge/spike/LlmSpikeHeadless.class").is_file():
            raise SystemExit("run_batch: no compiled harness in %s: build one first: OUT=<dir> %s"
                             % (self.classes, pb.BUILD_HOW))
        cp = self.dir / "classpath.txt"
        if not cp.is_file():
            raise SystemExit("run_batch: no classpath.txt in %s" % self.dir)
        self.classpath = cp.read_text().strip()
        self.overlay_sha = pb.recorded_overlay_sha(self.dir)
        if self.overlay_sha is None or self.checkout_sha == "unknown" or self.overlay_sha != self.checkout_sha:
            raise SystemExit("run_batch: REFUSING: build %s was compiled from overlay %s and this worktree's overlay is "
                             "%s: its games would play another harness under this worktree's name. Build again: "
                             "OUT=<dir> %s" % (self.dir, self.overlay_sha or "(not recorded)", self.checkout_sha,
                                               pb.BUILD_HOW))
        self.forge = Path(forge_home)
        if not (self.forge / "forge-gui-desktop").is_dir():
            raise SystemExit("run_batch: no Forge checkout at %s (set FORGE_HOME or --forge-home)" % self.forge)
        # The checkout the build was compiled against (harness_acceptance.sh writes its real path, then its HEAD): the
        # games read that checkout's res/ and load its engine jars, so another --forge-home would mix two checkouts. A
        # build from before the file names none and is not checked.
        named = self.dir / "forge-home.txt"
        lines = named.read_text().splitlines() if named.is_file() else []
        if lines and lines[0].strip() and Path(lines[0].strip()).resolve() != self.forge.resolve():
            raise SystemExit("run_batch: REFUSING: build %s was compiled against the Forge checkout %s and "
                             "--forge-home is %s: pass --forge-home %s, or build again against this checkout: "
                             "OUT=<dir> %s" % (self.dir, lines[0].strip(), self.forge.resolve(), lines[0].strip(),
                                               pb.BUILD_HOW))

    def still_built(self):
        """True while the build directory still holds the build checked at the start (a recompile into the same OUT
        removes overlay-sha.txt first, then writes another)."""
        import puzzle_baselines as pb
        return pb.recorded_overlay_sha(self.dir) == self.overlay_sha

    def java(self, environ=None):
        """(java executable, JAVA_HOME or None) as the launcher picks them: a Homebrew JDK 17 first, then JAVA_HOME,
        then the java on PATH."""
        environ = os.environ if environ is None else environ
        for d in environ.get("LAUNCH_JDK_DIRS", LAUNCH_JDK_DIRS).split():
            home = Path(d) / "libexec/openjdk.jdk/Contents/Home"
            if home.is_dir():
                return str(home / "bin" / "java"), str(home)
        jh = environ.get("JAVA_HOME")
        return (str(Path(jh) / "bin" / "java") if jh else "java"), jh

    def command(self, classload_log, environ=None):
        return ([self.java(environ)[0]] + list(LAUNCHER_JVM_FLAGS)
                + ["-Xlog:class+load=info:file=%s" % classload_log, "-cp", "%s:%s" % (self.classes, self.classpath),
                   "forge.spike.LlmSpikeHeadless"])

    def env(self, env):
        """The launcher's own additions to a game's environment: JAVA_HOME (a Homebrew JDK), the claude CLI's
        directory on PATH, and the rules file (the launcher's RULES_FILE default, from this repository)."""
        env = dict(env)
        java, home = self.java(env)
        if home:
            env["JAVA_HOME"] = home
        env["PATH"] = os.pathsep.join(x for x in ((str(Path(home) / "bin") if home else ""),
                                                  str(Path.home() / ".local/bin"), env.get("PATH", "")) if x)
        env.setdefault("RULES_FILE", str(REPO_ROOT / "data/rules/MagicCompRules.txt"))
        return env

    def loaded(self, classload_log):
        """None when the class-load log shows every harness class (forge.spike) loaded from this build, LlmSpikeGui
        among them, and no class at all from the Forge checkout; else why not."""
        try:
            text = Path(classload_log).read_text(errors="replace")
        except OSError as e:
            return "no class-load log (%s)" % e
        src = class_sources(text, self.dir, self.forge)
        if src["checkout"]:
            return "%d classes loaded from the Forge checkout %s (first: %s)" % (src["checkout"], self.forge,
                                                                                src["checkout_first"])
        if src["spike_elsewhere"]:
            return "harness classes loaded from outside the build: %s" % ", ".join(src["spike_elsewhere"][:3])
        if not src["spike_gui"]:
            return "LlmSpikeGui was not loaded from %s" % self.dir
        return None

    def provenance(self):
        return {"build_dir": str(self.dir), "build_overlay_sha": self.overlay_sha,
                "checkout_overlay_sha": self.checkout_sha}


def _deck_sha(path):
    """sha256[:12] of the decklist file, or 'unknown'."""
    if not path:
        return "unknown"
    b = _read_bytes(path)
    return _sha12_bytes(b) if b is not None else "unknown"


def _checkpoint_sha(spec):
    """Identity of the model weights under test, for the game line.

    --checkpoint takes either a path (an adapter dir or weights file, hashed) or
    an opaque string (a tag or a hash you computed elsewhere, passed through).
    A directory hashes its file NAMES and CONTENTS in sorted order, so swapping
    an adapter without renaming it still changes the sha.

    This is the operator's claim about which weights are being served. The
    game line ALSO records what the endpoint said answered (served_*); when
    those two disagree, the run is not what its driver thought it was."""
    if not spec:
        return "unknown"
    p = Path(spec).expanduser()
    if not p.exists():
        return spec  # opaque tag: record it verbatim
    if p.is_file():
        b = _read_bytes(p)
        return _sha12_bytes(b) if b is not None else "unknown"
    h = hashlib.sha256()
    for f in sorted(p.rglob("*")):
        if not f.is_file():
            continue
        h.update(str(f.relative_to(p)).encode("utf-8"))
        b = _read_bytes(f)
        if b is None:
            return "unknown"
        h.update(b)
    return h.hexdigest()[:12]


def _spike_drift(forge_home, overlay_root=None, java=True):
    """Overlay files (paths relative to forge-overlay) whose INSTALLED bytes under forge_home differ
    from this checkout's sources, or that are missing on either side. Empty list == no drift. Every
    overlay source counts: an uninstalled AnswerTool or engine patch is as stale as LlmSpikeGui. An engine
    patch is compared as the file it makes from forge_home's own git (benchmark_version.checkout_sources).
    java=False checks only the files that are not .java: the card scripts an engine patch makes under res/, which a
    game reads from forge_home at run time even when its classes come from an isolated build."""
    overlay_root = Path(overlay_root) if overlay_root else REPO_ROOT / "forge-overlay"
    drift = []
    for rel, over in benchmark_version.checkout_sources(overlay_root.parent, Path(forge_home)).items():
        if not java and rel.endswith(".java"):
            continue
        inst = _read_bytes(Path(forge_home) / rel)
        if inst is None or over is None or inst != over:
            drift.append(rel)
    return drift


# ------------------------------------------------------------- env build

def ai_profile(args, ident):
    """--ai-profile-a / -b as it is pinned, compared and stamped: stripped, "" when not given (the compiled defaults)."""
    return (getattr(args, "ai_profile_" + ident, None) or "").strip()


def build_env(args, seed, swap, out_dir):
    env = os.environ.copy()
    # Scrub every run-defining / heuristic key from the ambient environment:
    # only flags, --env (re-applied below), and forced_env may set them.
    for k in RUN_DEFINING_KEYS + CITED_FORCED_KEYS:
        env.pop(k, None)
    for k in [k for k in env if k.startswith(CTX_OVERRIDE_PREFIX)]:
        env.pop(k, None)
    if not getattr(args, "exploratory", False):
        for k in AMBIENT_CONDITION_KEYS:        # cited: no shell value reaches the seat (--env is refused for them)
            env.pop(k, None)
    env["GAME_SEED"] = str(seed)
    # Context condition, PINNED EXPLICITLY. The play scripts (run-llm-headless.sh) default
    # CONTEXT_PROFILE/MEMORY_TOOLS/RULES_TOOL for a human's own games; a batch must never inherit
    # those, or a baseline arm would silently stamp the match model -- either refused as a condition
    # mismatch or, worse, pooled with a different measurement. Every condition key is set here,
    # always, to the requested value or its documented baseline. (This was a real bug: the always-on
    # play defaults leaked into a v1-compat arm.)
    env["CONTEXT_PROFILE"] = args.context_profile or DEFAULT_CONTEXT_PROFILE
    env["MEMORY_TOOLS"] = "1" if getattr(args, "memory_tools", False) else "0"
    env["RULES_TOOL"] = "1" if getattr(args, "rules_tool", False) else "0"
    # The answer tool is a function call too: NATIVE_TOOLS stays on for it even without --memory-tools.
    answer = bool(getattr(args, "answer_tool", False))
    env["NATIVE_TOOLS"] = "1" if getattr(args, "native_tools", False) or answer else "0"
    env["ANSWER_TOOL"] = "1" if answer else "0"
    env["ANSWER_TOOL_STRICT"] = "1" if answer and getattr(args, "answer_tool_strict", False) else "0"
    env["LOOKAHEAD"] = "1" if getattr(args, "lookahead", False) else "0"
    env["ONE_TIER"] = "1" if getattr(args, "one_tier", False) else "0"
    env["NO_COACHING"] = "1" if getattr(args, "no_coaching", False) else "0"
    env["TURN_CHAT"] = "1" if getattr(args, "turn_chat", False) else "0"
    env["PROPOSE_ACTIONS"] = "1" if getattr(args, "propose_actions", False) else "0"
    # The terse refusal arm: what a rules refusal tells the seat (propose_refusal: only with --propose-actions).
    env["PROPOSE_TERSE"] = "1" if getattr(args, "propose_terse", False) else "0"
    # The refusal notebook: each proposal decision lists the game's earlier refusals (only with --propose-actions).
    env["PROPOSE_NOTEBOOK"] = "1" if getattr(args, "propose_notebook", False) else "0"
    # The Forge AI profile per identity: pinned ("" when unset, which the JVM reads as unset) so a shell's value cannot
    # change the opponent unrecorded.
    env["AI_PROFILE_A"] = ai_profile(args, "a")
    env["AI_PROFILE_B"] = ai_profile(args, "b")
    # The seat count and seats C and D (a two-seat game sets none of them: its environment is as before).
    env.update(multiplayer_env(args))
    # The checker audit is a diagnostic of the gauntlet (keyword_gauntlet.sh), never of a batch: pinned off, so a shell's
    # PROPOSE_AUDIT=1 cannot change a game's handles unrecorded (pr-review of #342).
    env["PROPOSE_AUDIT"] = "0"
    env["TIER_FAST_TYPES"] = normalize_tier_fast_types(getattr(args, "tier_fast_types", None))
    # The smart tier's reasoning effort: the flag's, never the shell's ("" is unset to the JVM: no field is sent).
    env["SMART_REASONING_EFFORT"] = getattr(args, "reasoning_effort", None) or ""
    # Explicitly clear SWAP_SEATS when not swapping so an inherited value
    # can't silently flip seats.
    if swap:
        env["SWAP_SEATS"] = "1"
    else:
        env.pop("SWAP_SEATS", None)
    env["EVAL_OUT"] = str(out_dir)
    if args.cap_minutes > 0:
        env["GAME_CAP_MS"] = str(int(args.cap_minutes * 60_000))
    # A best-of-three match (--match bo3): every game keeps GAME_CAP_MS, the whole match MATCH_CAP_MS (the JVM's own
    # default, three game caps, pinned here so the backstop agrees). Unset, both stay scrubbed: one game, as before.
    if is_match(args):
        env["MATCH"] = args.match
        if args.cap_minutes > 0:
            env["MATCH_CAP_MS"] = str(int(process_cap_minutes(args) * 60_000))
    # A claude-cli: seat's effort and thinking budget are the flags', never the shell's (cost_report.cli_env).
    if has_cli_seat(args):
        env.update(cost_report.cli_env(getattr(args, "claude_cli_effort", None),
                                       getattr(args, "claude_cli_thinking_tokens", None)))

    passthrough = {
        "SMART_MODEL_A": args.smart_a,
        "SMART_MODEL_B": args.smart_b,
        "FAST_MODEL_A": args.fast_a,
        "FAST_MODEL_B": args.fast_b,
        "CONTROLLER_A": args.controller_a,
        "CONTROLLER_B": args.controller_b,
        "DECK_A": args.deck_a,
        "DECK_B": args.deck_b,
        "GAME_FORMAT": getattr(args, "format", None),
        "PLAN_A": args.plan_a,
        "PLAN_B": args.plan_b,
    }
    for key, val in passthrough.items():
        if val is not None:
            env[key] = val
    for kv in args.env or []:
        if "=" not in kv:
            raise SystemExit("--env expects KEY=VALUE, got: %s" % kv)
        k, _, v = kv.partition("=")
        env[k] = v
    # Forced/provenance env wins over everything (heuristic switches, identity
    # names, ENGINE_SHA/OVERLAY_SHA/DECK_SHA/RUN_DISCIPLINE). Cited mode has
    # already refused any user --env that touches the forced heuristic keys.
    for k, v in (args.forced_env or {}).items():
        env[k] = v
    # A sanity arm's loopback endpoint. Not recorded in the manifest: its port changes on every
    # launch, and fake_policy already names the condition.
    for k, v in (getattr(args, "loopback_env", None) or {}).items():
        env[k] = v
    return env


def players(args):
    """The seat count: --players, 2 when not given."""
    return getattr(args, "players", None) or 2


def seat_ids(args):
    """The seats in play: a and b, then c and d up to --players (a seat past it is refused by multiplayer_refusal)."""
    return ("a", "b") + EXTRA_SEATS[:max(0, players(args) - 2)]


def controller_of(args, ident):
    """A seat's controller as the JVM reads it: an unset controller is llm on seats A and B, ai on C and D."""
    return getattr(args, "controller_" + ident, None) or ("ai" if ident in EXTRA_SEATS else "llm")


def llm_seats(args):
    """The model seats in play, in seat order: every check that guards a model seat loops over these."""
    return [i for i in seat_ids(args) if controller_of(args, i) == "llm"]


def is_commander(args):
    return (getattr(args, "format", None) or "").strip().lower() == "commander"


def placed(args):
    """A game whose line carries n_players and players: more than two seats, or Commander."""
    return players(args) > 2 or is_commander(args)


def multiplayer_env(args):
    """PLAYERS and each seat C, D's DECK_X, DECK_X_NAME, CONTROLLER_X, SMART_MODEL_X, FAST_MODEL_X and AI_PROFILE_X;
    empty for two seats."""
    n = players(args)
    if n <= 2:
        return {}
    env = {"PLAYERS": str(n)}
    for ident in EXTRA_SEATS[:n - 2]:
        up = ident.upper()
        for key, val in (("DECK_" + up, getattr(args, "deck_" + ident, None)),
                         ("DECK_%s_NAME" % up, getattr(args, "name_" + ident, None)),
                         ("CONTROLLER_" + up, getattr(args, "controller_" + ident, None) or "ai"),
                         ("SMART_MODEL_" + up, getattr(args, "smart_" + ident, None)),
                         ("FAST_MODEL_" + up, getattr(args, "fast_" + ident, None))):
            if val is not None:
                env[key] = val
        env["AI_PROFILE_" + up] = ai_profile(args, ident)
    return env


def seats_cd(args):
    """Seats C and D as the manifest records them ({} for two seats)."""
    out = {}
    for ident in EXTRA_SEATS[:max(0, players(args) - 2)]:
        deck = getattr(args, "deck_" + ident, None)
        out[ident] = {"deck": deck, "deck_sha": _deck_sha(deck) if deck else None,
                      "name": getattr(args, "name_" + ident, None),
                      "controller": getattr(args, "controller_" + ident, None) or "ai",
                      "smart": getattr(args, "smart_" + ident, None), "fast": getattr(args, "fast_" + ident, None),
                      "ai_profile": ai_profile(args, ident)}
    return out


def commander_deck(spec, forge_home):
    """A Commander deck: a file as given, else the Forge precon (res/quest/commanderprecons) whose file name is
    `spec` or starts with `spec [` ("Abzan Armor" is "Abzan Armor [TDC] [2025].dck"). (path, None) or (None, why)."""
    p = os.path.abspath(os.path.expanduser(spec))
    if os.path.isfile(p):
        return p, None
    d = Path(forge_home) / PRECON_DIR
    if not d.is_dir():
        return None, "%s is not a file and %s holds no precons" % (spec, d)
    want = spec[:-4] if spec.lower().endswith(".dck") else spec
    hits = sorted(f for f in os.listdir(d) if f.endswith(".dck")
                  and (f[:-4].lower() == want.lower() or f.lower().startswith(want.lower() + " [")))
    if len(hits) == 1:
        return str(d / hits[0]), None
    if not hits:
        return None, "no Commander precon is named %r (in %s)" % (spec, d)
    return None, "%r names %d precons: %s; name one in full" % (spec, len(hits), ", ".join(h[:-4] for h in hits))


def multiplayer_refusal(args):
    """Why this batch's seats or format cannot launch, or None. More than two seats and Commander are exploratory
    (placement scoring is not built: docs/harness/ARCHITECTURE.md), every seat names a deck, and two-seat --pairs is
    no rotation. A model seat C or D is checked as seats A and B are (llm_seats: pinned tiers, prices, budget,
    egress, reasoning effort, the Claude-CLI opt-in)."""
    n = players(args)
    if not 2 <= n <= 4:
        return "--players must be 2, 3 or 4 (got %d)" % n
    used = [i for i in EXTRA_SEATS if any(getattr(args, "%s_%s" % (f, i), None) for f in
                                          ("deck", "name", "controller", "smart", "fast", "ai_profile"))]
    extra = [i for i in used if EXTRA_SEATS.index(i) >= n - 2]
    if extra:
        return "--players %d seats no %s: drop its flags or raise --players" % (n, ", ".join(i.upper() for i in extra))
    if not placed(args):
        return None
    if not getattr(args, "exploratory", False):
        return ("a Commander or %d-seat batch is exploratory: placement scoring is not built yet, so pass "
                "--exploratory" % n)
    if getattr(args, "pairs", False):
        return "--pairs swaps two seats; a game of more seats is not swapped"
    for ident in EXTRA_SEATS[:n - 2]:
        if not getattr(args, "deck_" + ident, None):
            return "--players %d needs --deck-%s" % (n, ident)
    return None


# The process backstop of a game, for a WEDGED JVM only; the game's own wall-clock cap is GAME_CAP_MS
# (worker.join(capMs) in LlmSpikeHeadless). A healthy game's wall time is the cap plus what lies outside it: before the
# cap timer starts (LlmSpikeHeadless.main sets t0 after it), JVM boot, the non-lazy load of ~33k card scripts and the
# deck load; after it, the grace an in-flight model call gets before System.exit (LlmSpikeGui.ModelCfg.maxDecisionMs()
# + 10 s, about 912 s with the 300 s timeout) and the game-summary writes. Only the load before t0 grows when JVMs
# contend; the cap and the grace are wall-clock. So the backstop is the cap plus two fixed amounts. It was twice the
# cap plus both (8.4 hours for the 240-minute default: engine-speed review, finding 13).
#
# GRACE_S is a documented constant, not derived live: the source of truth (ModelCfg.maxDecisionMs) is Java-side.
# 1000 = the ~912 s built-in grace (three attempts of the 300 s timeout, raised 2026-10-15 with the 32000-token cap)
# + margin. ContextProfileTest asserts it.
GRACE_S = 1000
# JVM boot + card-script parse + deck load (before the cap timer) + the summary and shutdown writes, generous for
# parallel contention where every JVM loads card scripts at once (alone: about 7.5 s).
STARTUP_SHUTDOWN_S = 600


def backstop_s(cap_minutes):
    """The seconds after which a game process is killed as wedged: the cap plus GRACE_S and STARTUP_SHUTDOWN_S, or None
    for an uncapped game (cap 0)."""
    return cap_minutes * 60 + GRACE_S + STARTUP_SHUTDOWN_S if cap_minutes > 0 else None


# A best-of-three match is up to this many games in one JVM, under one cap of as many game caps (MATCH_CAP_MS).
MATCH_GAMES = {"bo3": 3}


def is_match(args):
    """True when this batch plays a match per seed and seating (--match bo3), not one game."""
    return bool(getattr(args, "match", None))


def process_cap_minutes(args):
    """The wall-clock cap of one JVM: a game's cap, or a match's (MATCH_GAMES game caps) under --match."""
    return args.cap_minutes * MATCH_GAMES.get(getattr(args, "match", None) or "", 1)


def match_refusal(args):
    """Why --match cannot run with this batch, or None. A match is exploratory (no frozen panel has sideboards or a
    match score), two-seat, and every model seat's deck has a sideboard (the grammar LlmSpikeGui.deckEntries reads:
    deck_legality.parse_deck), or its sideboard ask would never come."""
    m = getattr(args, "match", None)
    if not m:
        return None
    if getattr(args, "panel", None) or not getattr(args, "exploratory", False):
        return ("--match %s is exploratory: no frozen panel has sideboards or a match score yet, so it is never a "
                "cited run or a panel; pass --exploratory" % m)
    if players(args) != 2:
        return "--match %s is two-seat: pass --players 2 (got %d)" % (m, players(args))
    for ident in ("a", "b"):
        if controller_of(args, ident) != "llm":
            continue
        path = getattr(args, "deck_" + ident, None) or getattr(args, "deck", None)
        if not path:
            continue
        try:
            side = deck_legality.parse_deck(Path(path).read_text(encoding="utf-8", errors="replace"))[1]
        except (OSError, ValueError) as e:
            return "--match %s: seat %s's deck %s cannot be read (%s)" % (m, ident.upper(), path, e)
        if not side:
            return ("--match %s: seat %s is a model seat and its deck %s has no sideboard (a \"Sideboard\" line, or "
                    "the first blank line after a card, starts one), so it would never be asked to sideboard; pick "
                    "a deck with one" % (m, ident.upper(), path))
    return None


def run_one(args, seed, swap, out_dir):
    """Run one game, or one match under --match. Returns (seed, swap, status, exit_code)."""
    env = build_env(args, seed, swap, out_dir)
    log_path = game_log(out_dir, seed, swap)
    timeout = backstop_s(process_cap_minutes(args))
    build = getattr(args, "game_build", None)
    if build is not None and not build.still_built():
        log("[fail] seed=%d swap=%d: build %s no longer holds overlay %s (compiled again?); not started"
            % (seed, swap, build.dir, build.overlay_sha))
        return (seed, swap, "build-changed", -1)
    classload = Path(out_dir) / ("classload-%d-%d.log" % (seed, 1 if swap else 0))
    if build is not None:
        cmd, cwd, env = build.command(classload, env), str(build.forge / "forge-gui-desktop"), build.env(env)
    else:
        cmd, cwd = ["bash", "run-llm-headless.sh"], str(args.forge_home)
    log("[start] seed=%d swap=%d -> %s" % (seed, swap, log_path.name))
    started = time.time()
    try:
        with open(log_path, "w", encoding="utf-8") as lf:
            proc = subprocess.run(cmd, cwd=cwd, env=env, stdout=lf, stderr=subprocess.STDOUT, timeout=timeout)
        code = proc.returncode
    except subprocess.TimeoutExpired:
        log("[timeout] seed=%d swap=%d killed after backstop timeout" % (seed, swap))
        return (seed, swap, "timeout", -1)
    except OSError as e:
        log("[error] seed=%d swap=%d failed to launch: %s" % (seed, swap, e))
        return (seed, swap, "launch-error", -1)

    if code != 0:
        log("[fail] seed=%d swap=%d exit=%d (see %s)" % (seed, swap, code, log_path))
        return (seed, swap, "nonzero-exit", code)
    if build is not None:
        why = build.loaded(classload) or (None if build.still_built() else "the build was compiled again during the game")
        if why:
            # Not this build's game: set aside under crashed/ (as a dead bridge's is), so nothing counts it.
            tag = "unbuilt-swap%d-" % (1 if swap else 0)
            moved = _move_to_crashed(out_dir, [(f, tag + f.name) for f in game_files_since(out_dir, seed, swap, log_path,
                                                                                         started)])
            moved += _move_to_crashed(out_dir, [(log_path, tag + log_path.name), (classload, tag + classload.name)])
            log("[fail] seed=%d swap=%d: %s; set aside %s" % (seed, swap, why, ", ".join(moved)))
            return (seed, swap, "build-not-loaded", code)
    # Exit 0 but no game line means the game crashed before summarizing;
    # aggregate.py will count the file (if any) as invalid.
    status = combo_status(out_dir, seed, swap, resume_expectation(args))
    if status == "missing":
        log("[warn] seed=%d swap=%d exited 0 but wrote no game line" % (seed, swap))
        return (seed, swap, "no-game-line", code)
    if status == "incomplete":
        log("[warn] seed=%d swap=%d exited 0 with game lines but no match line (or one counting other games): an "
            "interrupted match, not scored; a --resume sets it aside and plays it again" % (seed, swap))
        return (seed, swap, "incomplete-match", code)
    # A game whose seat lost decisions to a dead model bridge (issue #369) is not scored. It is not played again
    # in this run, where the outage would only repeat; a later --resume sets it aside and replays it.
    if status == "dead":
        reason = dead_reason(out_dir, seed, swap, resume_expectation(args))
        log("[%s] seed=%d swap=%d lost decisions to %s; not scored, a --resume replays it"
            % (reason, seed, swap, DEAD_AS[reason]))
        return (seed, swap, reason, code)
    # A game line whose recorded condition is not the one we launched means
    # the JVM did not honor the requested profile/tools: never count it done.
    if status == "foreign":
        log("[fail] seed=%d swap=%d wrote a game line under a DIFFERENT condition "
            "than requested (check context_profile/memory_tools on the line)"
            % (seed, swap))
        return (seed, swap, "condition-mismatch", code)
    log("[done] seed=%d swap=%d" % (seed, swap))
    return (seed, swap, "ok", code)


def iter_game_lines(out_dir, seed=None):
    """Yield every parseable game line in out_dir (optionally one seed's
    files). Defensive: skip unparseable lines and unreadable files."""
    pattern = "game-%d-*.jsonl" % seed if seed is not None else "game-*.jsonl"
    for path in sorted(Path(out_dir).glob(pattern)):
        yield from iter_game_lines_of(path)


def iter_game_lines_of(path, kind="game"):
    """The parseable game lines (or, with kind="match", match lines) of one file; nothing when it is unreadable."""
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    rec = json.loads(line)
                except (json.JSONDecodeError, ValueError):
                    continue
                if isinstance(rec, dict) and rec.get("t") == kind:
                    rec["_file"] = path.name        # so its log is paired as aggregate.py pairs it
                    yield rec
    except OSError:
        return


# Sentinel: the game line may lack this field entirely (legacy harness).
ABSENT = object()


def game_line_matches(rec, expect):
    """expect: {field: [acceptable values]} where ABSENT accepts a missing
    field. A field the line carries with a value outside the list is a
    mismatch: such a line was recorded under a different condition."""
    for field, allowed in (expect or {}).items():
        if field not in rec:
            if ABSENT in allowed:
                continue
            return False
        v = rec[field]
        if not any(a is not ABSENT and a == v for a in allowed):
            return False
    return True


def resume_expectation(args):
    """Which recorded fields a completed game line must show to count as
    THIS batch's game. Only fields the runner controls explicitly are
    demanded; the batch manifest guards the rest."""
    expect = {}
    if getattr(args, "context_profile", None):
        expect["context_profile"] = [args.context_profile]
    else:
        expect["context_profile"] = [DEFAULT_CONTEXT_PROFILE]
    if getattr(args, "memory_tools", False):
        expect["memory_tools"] = [True]
    else:
        expect["memory_tools"] = [False, ABSENT]
    if getattr(args, "native_tools", False):
        expect["native_tools"] = [True]
    else:
        expect["native_tools"] = [False, ABSENT]
    if getattr(args, "rules_tool", False):
        expect["rules_tool"] = [True]
    else:
        expect["rules_tool"] = [False, ABSENT]
    on = getattr(args, "lookahead", False)
    expect["lookahead"] = [on] if on != getattr(args, "unstamped_lookahead", False) else [on, ABSENT]
    # A game line written before the answer tool existed answered in text.
    expect["answer_tool"] = [True] if getattr(args, "answer_tool", False) else [False, ABSENT]
    expect["one_tier"] = [True] if getattr(args, "one_tier", False) else [False, ABSENT]
    expect["no_coaching"] = [True] if getattr(args, "no_coaching", False) else [False, ABSENT]
    expect["one_chat"] = [True] if getattr(args, "one_chat", False) else [False, ABSENT]
    expect["turn_chat"] = [True] if getattr(args, "turn_chat", False) else [False, ABSENT]
    # The hidden-menu arm (harness-epoch-74): a line from before it was a menu game.
    expect["propose_actions"] = [True] if getattr(args, "propose_actions", False) else [False, ABSENT]
    expect["propose_audit"] = [False, ABSENT]
    # A line from before the terse arm (harness-epoch-80) told every refusal its rule.
    expect["propose_terse"] = [True] if getattr(args, "propose_terse", False) else [False, ABSENT]
    # A line from before the notebook arm (harness-epoch-81) listed no earlier refusal.
    expect["propose_notebook"] = [True] if getattr(args, "propose_notebook", False) else [False, ABSENT]
    # A line from before the switch (issue #381) met the compiled AiProps defaults, as an empty stamp does.
    for ident in ("a", "b"):
        p = ai_profile(args, ident)
        expect["ai_profile_" + ident] = [p] if p else ["", ABSENT]
    # The shadow labeller (removed 2026-12-17) was stamped on the game line: a labelled game never resumes into a batch.
    expect["shadow_ai"] = [False, ABSENT]
    # The two opt-in play switches (issue #117). A line with no stamp is read as what a pre-flag
    # manifest recorded (an --env override), else off, so a batch run with `--env TIER_FAST_TYPES=...`
    # before the flag resumes instead of replaying its finished games as "a DIFFERENT condition".
    pe = bool(getattr(args, "plan_execute", False))
    up = bool(getattr(args, "unstamped_plan_execute", None))
    expect["plan_execute"] = [pe] if pe != up else [pe, ABSENT]
    tft = normalize_tier_fast_types(getattr(args, "tier_fast_types", None))
    utft = normalize_tier_fast_types(getattr(args, "unstamped_tier_fast_types", None))
    expect["tier_fast_types"] = [tft] if tft != utft else [tft, ABSENT]
    # The effort every openrouter: seat's smart tier sent ("n/a" for another seat); a line from before the stamp sent none.
    eff = getattr(args, "reasoning_effort", None) or NO_EFFORT
    for ident in ("a", "b"):
        expect["reasoning_effort_" + ident] = [eff, "n/a"] + ([ABSENT] if eff == NO_EFFORT else [])
    # The format and the seat count: a two-seat Constructed line carries no n_players.
    fmt = game_format(args)
    expect["game_format"] = [fmt, ABSENT] if fmt == "legacy" else [fmt]
    expect["n_players"] = [players(args)] if placed(args) else [ABSENT]
    # A match's game lines carry match="bo3"; a single game's carry none (combo_status also wants the match line).
    expect["match"] = [args.match] if is_match(args) else [ABSENT]
    for field, val in (("controller_a", args.controller_a), ("controller_b", args.controller_b),
                       ("smart_a", args.smart_a), ("smart_b", args.smart_b),
                       ("fast_a", args.fast_a), ("fast_b", args.fast_b)):
        if val is not None:
            expect[field] = [val]
    return expect


def has_game_line(out_dir, seed, swap, expect=None):
    """True if some game-<seed>-*.jsonl in out_dir has a final game line
    matching this seed/swap combo AND (when expect is given) the recorded
    condition. A game played under another profile/tool setting is not
    "already complete" for this batch, nor is one that lost a decision to a
    dead model bridge (issue #369): it is set aside and played again."""
    return combo_status(out_dir, seed, swap, expect) == "ok"


def expects_match(expect):
    """True when `expect` (resume_expectation) is a match batch's: its game lines must carry a match value."""
    return ABSENT not in (expect or {}).get("match", [ABSENT])


def match_file_incomplete(path, n_game_lines):
    """True when a match file is not whole: no {"t":"match"} line (an interrupted match), or a match line whose
    `games` is not the number of game lines the file holds (a game line cut from the write)."""
    lines = list(iter_game_lines_of(path, "match"))
    if not lines:
        return True
    games = lines[-1].get("games")
    return isinstance(games, int) and games != n_game_lines


def combo_status(out_dir, seed, swap, expect=None):
    """What out_dir holds for (seed, swap): "ok" (a game under `expect` the model played), "dead" (one under `expect`
    the model did not fully play, aggregate.unscorable: a dead bridge or a cut log; and none ok), "foreign" (lines
    only under another condition), or "missing". Under a match `expect` the unit is the match file: "ok" only when it
    holds its match line and every game in it was fully played, "dead" when one was not, and "incomplete" when it has
    game lines but no match line, or a match line whose `games` is not its number of game lines (an interrupted or
    cut match: never half-counted, set aside and replayed on --resume)."""
    status = "missing"
    match = expects_match(expect)
    for path in sorted(Path(out_dir).glob("game-%d-*.jsonl" % seed)):
        recs = [r for r in iter_game_lines_of(path) if r.get("seed") == seed and bool(r.get("swap", False)) == swap]
        if not recs:
            continue
        if not all(game_line_matches(r, expect) for r in recs):
            status = "foreign" if status == "missing" else status
        elif match and match_file_incomplete(path, len(recs)):
            status = "incomplete" if status in ("missing", "foreign") else status
        elif any(unscorable(r, out_dir) for r in recs):
            status = "dead"
        else:
            return "ok"
    return status


def set_aside_incomplete_match(out_dir, seed, swap, expect=None):
    """Move each match file of (seed, swap) under `expect` that has game lines but no match line (an interrupted
    match) or a match line counting other than its game lines (match_file_incomplete), and the log it pairs with, under crashed/ (incomplete-), so the replay is the match scored while the cut
    one is kept and still priced. Returns the moved names."""
    if not expects_match(expect):
        return []
    out_dir = Path(out_dir)
    tag = "incomplete-swap%d-" % (1 if swap else 0)
    moved = []
    for path in sorted(out_dir.glob("game-%d-*.jsonl" % seed)):
        recs = [r for r in iter_game_lines_of(path) if bool(r.get("swap", False)) == swap]
        if recs and all(game_line_matches(r, expect) for r in recs) and match_file_incomplete(path, len(recs)):
            log_path = paired_log(recs[-1], out_dir)
            moved += _move_to_crashed(out_dir, [(path, tag + path.name)]
                                      + ([(log_path, tag + path.stem + ".log")] if log_path else []))
    return moved


DEAD_AS = {"bridge-down": "a dead model bridge", "context-limit": "the model's context limit"}


def dead_reason(out_dir, seed, swap, expect=None):
    """Why (seed, swap)'s "dead" game was not scored: "context-limit" when every decision it lost was refused for the
    model's context window (aggregate.context_limit_decisions, none to a dead bridge), else "bridge-down". Both are
    set aside and replayed the same way; only the reason they are reported under differs."""
    for rec in iter_game_lines(out_dir, seed):
        if (rec.get("seed") == seed and bool(rec.get("swap", False)) == swap and game_line_matches(rec, expect)
                and unscorable(rec, out_dir)):
            if context_limit_decisions(rec) and not bridge_down_decisions(rec, out_dir):
                return "context-limit"
            return "bridge-down"
    return "bridge-down"


def set_aside_dead_bridge(out_dir, seed, swap, expect=None):
    """Move every game file of (seed, swap) the model did not fully play
    (aggregate.unscorable: a dead bridge's lost decisions, counted or read off an older line's log, or a cut log),
    and the log it was judged by, under crashed/ (bridgedown-, named after the game file, so a second dead replay
    does not overwrite the first), so the replay is the game scored while the old one is kept and still priced. Only a game under `expect`
    (the resume's condition) is moved: another condition's dead game is that batch's. Returns the moved names."""
    out_dir = Path(out_dir)
    tag = "bridgedown-swap%d-" % (1 if swap else 0)
    moved = []
    for path in sorted(out_dir.glob("game-%d-*.jsonl" % seed)):
        dead = next((rec for rec in iter_game_lines_of(path)
                     if bool(rec.get("swap", False)) == swap and game_line_matches(rec, expect)
                     and unscorable(rec, out_dir)), None)
        if dead is not None:
            log_path = paired_log(dead, out_dir)          # none of its own: no other game's log is moved
            moved += _move_to_crashed(out_dir, [(path, tag + path.name)]
                                      + ([(log_path, tag + path.stem + ".log")] if log_path else []))
    return moved


def plan_combos(out_dir, combos, expect=None):
    """Split (seed, swap) combos into (todo, skipped, foreign): skipped are
    complete under this condition; foreign are combos for which a game line
    exists only under a DIFFERENT condition (they are replayed, and the
    operator is told)."""
    todo, skipped, foreign = [], [], []
    for seed, swap in combos:
        if has_game_line(out_dir, seed, swap, expect):
            skipped.append((seed, swap))
            continue
        if expect and has_game_line(out_dir, seed, swap, None):
            foreign.append((seed, swap))
        todo.append((seed, swap))
    return todo, skipped, foreign


# ------------------------------------------------------------ manifest

def _scrub_env_overrides(kvs):
    """--env KEY=VALUE list -> {KEY: VALUE}, with secret-looking values
    replaced by a marker so the manifest never stores a credential."""
    out = {}
    for kv in kvs or []:
        if "=" not in kv:
            continue
        k, _, v = kv.partition("=")
        out[k] = "<redacted>" if any(h in k.upper() for h in SECRET_KEY_HINTS) else v
    return out


def batch_condition(args, cited):
    """The condition every game of this batch is launched under, as recorded
    in the manifest and compared on resume."""
    forced = getattr(args, "forced_env", None) or {}
    overrides = _scrub_env_overrides(args.env)
    ctx = {k: v for k, v in overrides.items() if k.startswith(CTX_OVERRIDE_PREFIX)}
    return {
        "discipline": "cited" if cited else "exploratory",
        "deck_a": args.deck_a, "deck_b": args.deck_b,
        "name_a": args.name_a, "name_b": args.name_b,
        "controller_a": args.controller_a, "controller_b": args.controller_b,
        "smart_a": args.smart_a, "smart_b": args.smart_b,
        "fast_a": args.fast_a, "fast_b": args.fast_b,
        "plan_a": args.plan_a, "plan_b": args.plan_b,
        "context_profile": getattr(args, "context_profile", None),
        "memory_tools": bool(getattr(args, "memory_tools", False)),
        "rules_tool": bool(getattr(args, "rules_tool", False)),
        "native_tools": bool(getattr(args, "native_tools", False)),
        "answer_tool": bool(getattr(args, "answer_tool", False)),
        "answer_tool_strict": bool(getattr(args, "answer_tool", False) and getattr(args, "answer_tool_strict", False)),
        "lookahead": bool(getattr(args, "lookahead", False)),
        "one_tier": bool(getattr(args, "one_tier", False)),
        "no_coaching": bool(getattr(args, "no_coaching", False)),
        "one_chat": bool(getattr(args, "one_chat", False)),
        "turn_chat": bool(getattr(args, "turn_chat", False)),
        "plan_execute": bool(getattr(args, "plan_execute", False)),
        "propose_actions": bool(getattr(args, "propose_actions", False)),
        "propose_audit": False,
        "propose_terse": bool(getattr(args, "propose_terse", False)),
        "propose_notebook": bool(getattr(args, "propose_notebook", False)),
        "tier_fast_types": normalize_tier_fast_types(getattr(args, "tier_fast_types", None)),
        "reasoning_effort": getattr(args, "reasoning_effort", None) or NO_EFFORT,
        # One game per seed and seating, or a match (--match bo3).
        "match": getattr(args, "match", None) or "single",
        "ai_profile_a": ai_profile(args, "a"),
        "ai_profile_b": ai_profile(args, "b"),
        # A claude-cli: seat's pinned CLI settings ("cli-default" when unset); absent for every other batch.
        "claude_cli_effort": (getattr(args, "claude_cli_effort", None) or "cli-default") if has_cli_seat(args) else None,
        "claude_cli_thinking_tokens": (str(getattr(args, "claude_cli_thinking_tokens", None) or "cli-default")
                                       if has_cli_seat(args) else None),
        "ctx_overrides": ctx,
        "checkpoint_sha": forced.get("CHECKPOINT_SHA"),
        "engine_sha": forced.get("ENGINE_SHA"),
        "overlay_sha": forced.get("OVERLAY_SHA"),
        "deck_sha": forced.get("DECK_SHA"),
        "cap_minutes": args.cap_minutes,
        "shadow_ai": False,   # the labeller is gone; kept so an older manifest still compares
        # A sanity arm's seat on the loopback fake model (sanity_arms.py): which policy answers.
        "fake_policy": getattr(args, "fake_policy", None),
        "env_overrides": {k: v for k, v in overrides.items()
                          if not k.startswith(CTX_OVERRIDE_PREFIX)},
        # The shell's values of AMBIENT_CONDITION_KEYS an exploratory game inherits (cited mode scrubs them).
        "ambient_env": {} if cited else ambient_condition_env(),
        "game_format": game_format(args),
        "players": players(args),
        "seats_cd": seats_cd(args),
        "launch": "checkout" if getattr(args, "game_build", None) is None else "build",
    }


def game_format(args):
    """The format as the JVM stamps it (PlayerControllerLLM.gameFormat): lowercased, legacy when unset."""
    return (getattr(args, "format", None) or "").strip().lower() or "legacy"


def ambient_condition_env():
    """{name: value} of the AMBIENT_CONDITION_KEYS set in this process's environment (none of them is a
    credential)."""
    return {k: os.environ[k] for k in AMBIENT_CONDITION_KEYS if k in os.environ}


def native_tools_requested(args):
    """Native function calling is the standard tool protocol: it is in effect whenever the seat has
    tools at all (--memory-tools), some LLM seat is on a backend that supports it (openrouter:), and
    --text-tools did not opt out. Mirrors NativeTools.usedBy + the game line's native_tools stamp."""
    if not getattr(args, "memory_tools", False) or getattr(args, "text_tools", False):
        return False
    # Each tier decides alone (NativeTools.seats): one openrouter tier on any model seat in play (C and D
    # of a pod too) is enough.
    return any(spec.startswith("openrouter:") for spec in _llm_seat_specs(args))


def answer_tool_requested(args):
    """The answer tool (AnswerTool: every decision answered by a function call) is the standard decision
    protocol: in effect whenever some LLM seat is on a backend with function calling (openrouter:),
    unless --text-answers (or --text-tools, no function calling at all) opted out. Unlike the lookups it
    does not need --memory-tools. A jev: decision model answers through it too (its typed answer becomes
    the call), and so does a claude-cli: seat (its structured output becomes the call). Mirrors AnswerTool.seats +
    the game line's answer_tool stamp."""
    if getattr(args, "text_answers", False) or getattr(args, "text_tools", False):
        return False
    return any(spec.startswith(cost_report.API_PREFIXES + (cost_report.CLI_PREFIX,)) for spec in _llm_seat_specs(args))


def _llm_seat_specs(args):
    """Every tier's model spec of every model seat in play (llm_seats: A to D), "" for a tier naming none."""
    return [getattr(args, tier + "_" + i, None) or "" for i in llm_seats(args) for tier in ("smart", "fast")]


def has_cli_seat(args):
    """True when a model seat of this batch runs on the Claude CLI: the development lane."""
    return bool(cli_specs(args))


def opt_in_refusal(args):
    """Why this batch's model seats (llm controllers only, as the JVM gates them) may not run: cost_report's
    cli_opt_in_refusal."""
    return cost_report.cli_opt_in_refusal(effective_llm_models(args), os.environ)


def lane_refusals(args):
    """Every flag a jev: or claude-cli: seat of this batch cannot take, for every such lane present (the JVM refuses
    each too): [] when none."""
    no_lookup = "cannot call a lookup, so the games would record a condition the seat never had"
    no_text = "answers only through the `answer` call, so every decision would be lost"
    no_chat = "is asked each decision in a fresh process, so the games would record a conversation the seat never had"
    lanes = sorted({cost_report.lane_of(getattr(args, "%s_%s" % (t, i), None))
                    for i in seat_ids(args) for t in ("smart", "fast")} - {None})
    out = []
    for lane in lanes:
        # A jev: seat with --lookahead is the "Jev + previews" lane (DecisionsBridge.PREVIEWS): the bridge previews
        # each option itself, stamped "+previews" on its version; a claude-cli: seat has no such lane.
        flags = [("--memory-tools", args.memory_tools, no_lookup),
                 ("--lookahead", args.lookahead and lane != cost_report.DECISIONS_PREFIX, no_lookup),
                 ("--text-answers", args.text_answers, no_text), ("--text-tools", args.text_tools, no_text)]
        if lane == cost_report.CLI_PREFIX:
            flags += [("--turn-chat", args.turn_chat, no_chat)]
        out += ["%s with a %s seat: such a seat %s" % (flag, lane, reason) for flag, on, reason in flags if on]
    return out


def jev_search_refusal(args, environ):
    """Why JEV_SEARCH=1 (the "Jev + search" lane, DecisionsBridge/JevSearch) cannot run with this batch, or None: the
    harness picks the move from Jev's evaluations there, so it is exploratory only, never a cited run or a panel
    (owner, 2026-11-29), and it plays its lines with `simulate` (--lookahead)."""
    if environ.get("JEV_HYBRID"):
        # Jev with an LLM partner on one seat (HybridBridge): exploratory too, and never with previews or search.
        if getattr(args, "panel", None) or not getattr(args, "exploratory", False):
            return "JEV_HYBRID=%s is an exploratory arm (Jev with an LLM partner), never a cited run or a panel: pass " \
                   "--exploratory" % environ["JEV_HYBRID"]
        if not (environ.get("JEV_PARTNER") or "").startswith("openrouter:"):
            return "JEV_HYBRID needs JEV_PARTNER=openrouter:<model>, the LLM partner"
        search = environ.get("JEV_SEARCH") == "1"
        if search and environ["JEV_HYBRID"] == "cascade":
            # "search + cascade": the search lane at the play menus needs --lookahead (its `simulate`).
            return None if getattr(args, "lookahead", False) else "JEV_SEARCH=1 plays its lines with `simulate`: pass --lookahead"
        if getattr(args, "lookahead", False) or search:
            return "JEV_HYBRID runs without --lookahead and JEV_SEARCH, except JEV_HYBRID=cascade with JEV_SEARCH=1"
        return None
    if environ.get("JEV_SEARCH") != "1":
        return None
    if getattr(args, "panel", None) or not getattr(args, "exploratory", False):
        return "JEV_SEARCH=1 is the exploratory \"Jev + search\" lane, never a cited run or a panel: pass --exploratory"
    if not getattr(args, "lookahead", False):
        return "JEV_SEARCH=1 plays its lines with `simulate`: pass --lookahead"
    return None


def ai_profile_refusal(args):
    """Why --ai-profile-a / -b cannot run with this batch, or None. The benchmark's opponent stays Forge's compiled
    defaults, so a profile is exploratory and never a panel; it belongs to a Forge AI seat (the JVM refuses a name
    Forge did not load, and a profile on any other seat)."""
    for ident in ("a", "b") + EXTRA_SEATS:
        p = ai_profile(args, ident)
        if p and (getattr(args, "panel", None) or not getattr(args, "exploratory", False)):
            return ("--ai-profile-%s is an exploratory condition, never a cited run or a panel: the benchmark's "
                    "opponent is Forge's compiled defaults" % ident)
        ctl = getattr(args, "controller_" + ident, None) or ("ai" if ident in EXTRA_SEATS else None)
        if p and ctl not in ("ai", "ai-log"):
            return ("--ai-profile-%s %s with --controller-%s %s: a profile configures a Forge AI seat (ai, ai-log)"
                    % (ident, p, ident, ctl))
    return None


def propose_refusal(args):
    """Why --propose-actions cannot run with this batch's other flags, or None. It is a measurement arm (exploratory,
    never a panel), the proposal is a field of the `answer` call, and the preview names menu numbers the arm hides.
    --propose-terse changes only what a refused proposal is told and --propose-notebook lists the refusals in later
    decisions, so each needs the arm."""
    if not getattr(args, "propose_actions", False):
        for flag, what in (("terse", "words"), ("notebook", "lists")):
            if getattr(args, "propose_" + flag, False):
                return ("--propose-%s without --propose-actions: it %s the arm's refusals, and a menu game has none"
                        % (flag, what))
        return None
    if getattr(args, "panel", None) or not getattr(args, "exploratory", False):
        return "--propose-actions is an exploratory measurement arm, never a cited run or a panel"
    if getattr(args, "lookahead", False):
        return "--propose-actions with --lookahead: the preview takes menu numbers, which this arm does not show"
    if getattr(args, "text_answers", False):
        return "--propose-actions with --text-answers: a proposal is a field of the `answer` call"
    return None


def spent_usd(out_dir):
    """Estimated spend recorded in a batch directory so far (cost_report: finished and unfinished games),
    crashed attempts set aside under crashed/ included: they were billed all the same."""
    return spent_and_started(out_dir)[0]


def spent_and_started(out_dir):
    """(spent_usd(out_dir), the games started there: finished plus unfinished, crashed/ included), the measure a
    match's budget check divides (match_budget_refusal)."""
    prices = cost_report.budget_prices(cost_report.load_prices())
    crashed = Path(out_dir) / CRASHED_DIR
    parts = [_dir_cost(Path(out_dir), prices)] + ([_dir_cost(crashed, prices)] if crashed.is_dir() else [])
    return sum(p[0] for p in parts), sum(p[1] for p in parts)


def match_budget_refusal(budget, spent, started, n_games):
    """Why a match of up to n_games games may not start under `budget`, or None. Spent at or past the budget stops
    it as it stops a game; past that, the rest must cover one whole match at the measured cost per game started
    (spent / started). Until a game has been measured (started 0) only the spent check applies."""
    if spent >= budget:
        return "$%.2f spent of $%.2f" % (spent, budget)
    if started:
        estimate = n_games * spent / started
        if budget - spent < estimate:
            return ("$%.2f left of $%.2f does not cover one whole match, estimated $%.2f (%d games at the measured "
                    "$%.3f per game started)" % (budget - spent, budget, estimate, n_games, spent / started))
    return None


# The budget is checked before every game, over every directory of a panel: a directory none of whose files changed
# (path, size, mtime) is not parsed again. A file that grew, a new file or a changed manifest re-reads its directory.
# This assumes game files are only appended to (the JVM's EvalLog) or moved away whole (set-aside); a rewrite that kept
# a file's size and mtime would read stale, which nothing in the harness does.
_USD_CACHE = {}
_USD_LOCK = threading.Lock()


def _dir_usd(d, prices):
    """cost_report.report_dir(d)["usd"], memoized on the directory's file signatures and the prices."""
    return _dir_cost(d, prices)[0]


def _dir_cost(d, prices):
    """(usd, games started: games plus unfinished) of cost_report.report_dir(d), memoized on the directory's file
    signatures and the prices."""
    sig = []
    for p in sorted(d.glob("*.jsonl")) + [d / "batch-manifest.json"]:
        try:
            st = p.stat()
        except OSError:
            continue
        sig.append((p.name, st.st_size, st.st_mtime_ns))
    key = (tuple(sig), json.dumps(prices, sort_keys=True))
    with _USD_LOCK:
        hit = _USD_CACHE.get(str(d))
        if hit and hit[0] == key:
            return hit[1]
    r = cost_report.report_dir(str(d), prices)
    # A game with model rows that recorded no usage priced them at $0: charge it the documented per-game mean on top
    # (cost_report.MISSING_USAGE_GAME_USD; audit 11 item 8), so the guard errs toward stopping.
    cost = (r["usd"] + r.get("missing_usage_allowance_usd", 0.0), r["games"] + r["unfinished"])
    # A call past its price entry's long-context threshold is priced at the one rate the table keeps: the spend is
    # a lower bound, said once per new signature of the directory (the memo below), never in silence. For the one
    # entry whose `max` already is its long-context rate (Haiku 5.5) the note is wrong on the safe side.
    if r.get("long_context_calls"):
        print("run_batch: budget in %s: %s" % (d, cost_report.long_context_note(r).replace("\n    ", "; ")),
              file=sys.stderr)
    with _USD_LOCK:
        _USD_CACHE[str(d)] = (key, cost)      # one entry per directory: its latest signature
    return cost


# A crashed attempt's files go here before its game is played again, so aggregate.py (which reads the
# directory's own game files) never counts them, while spend and the record keep them; so do a dead-bridge
# game's on resume (set_aside_dead_bridge, issue #369).
CRASHED_DIR = "crashed"
# Failures a second attempt can fix: the JVM died, wrote no game line, or hung. A condition mismatch or
# a launch error would fail the same way again.
RETRYABLE = ("nonzero-exit", "no-game-line", "timeout")


def play_with_retries(play, seed, swap, out_dir, retries, over_budget):
    """play() up to retries+1 times while it fails in a RETRYABLE way, setting each failed attempt aside.
    Returns the last result, or (seed, swap, "budget", 0) when the budget stops the first attempt."""
    result = None
    for attempt in range(retries + 1):
        if over_budget():
            return result or (seed, swap, "budget", 0)
        result = play()
        if result[2] not in RETRYABLE or attempt == retries:
            return result
        moved = set_aside(out_dir, seed, swap, attempt + 1)
        log("[retry] seed=%d swap=%d attempt %d %s; set aside %s and playing it again"
            % (seed, swap, attempt + 1, result[2], ", ".join(moved) or "nothing"))
    return result


def set_aside(out_dir, seed, swap, attempt):
    """Move one crashed attempt's log and game file under crashed/, named by attempt. Returns the moved names."""
    out_dir = Path(out_dir)
    log_path = game_log(out_dir, seed, swap)
    name = log_game_file(log_path)
    tag = "attempt%d-swap%d-" % (attempt, 1 if swap else 0)
    return _move_to_crashed(out_dir, [(p, tag + p.name) for p in ([out_dir / name] if name else []) + [log_path]])


# A combo whose log or game file was written this recently may belong to a JVM still playing (a launcher killed while
# its game ran on, a second run_batch on the same --out): this batch neither moves its files nor plays it. A playing
# JVM can be silent for one whole model call, up to the 300 s default deadline (ModelCfg), so twice that; it holds for
# the default only (an exploratory shell may raise OPENROUTER_TIMEOUT_MS past it).
LIVE_WRITE_S = 600
# A file dated more than this far in the future (a clock that moved) is not read as live.
FUTURE_SKEW_S = 5


def recently_written(out_dir, seed, swap, now=None):
    """Seconds since (seed, swap)'s log or the game file it names was last written (the newer of the two decides),
    when under LIVE_WRITE_S; else None. A file dated more than FUTURE_SKEW_S in the future is left out."""
    out_dir = Path(out_dir)
    log_path = game_log(out_dir, seed, swap)
    name = log_game_file(log_path)
    mtimes = []
    for p in [log_path] + ([out_dir / name] if name else []):
        try:
            mtimes.append(p.stat().st_mtime)
        except OSError:
            continue
    now = time.time() if now is None else now
    ages = [now - m for m in mtimes if now - m >= -FUTURE_SKEW_S]
    if not ages or min(ages) >= LIVE_WRITE_S:
        return None
    return int(max(min(ages), 0))


def hold_live(out_dir, todo):
    """(todo without the combos recently_written finds live, the (seed, swap) of those held), each held one named in a
    [resume] line. This batch never plays a held combo; the next resume decides it as usual (plan_combos)."""
    keep, held = [], []
    for seed, swap in todo:
        age = recently_written(out_dir, seed, swap)
        if age is None:
            keep.append((seed, swap))
            continue
        held.append((seed, swap))
        log("[resume] seed=%d swap=%d: its log or game file was written %d s ago, so a game may still be in flight "
            "(a launcher killed while its JVM ran on, or another batch on this --out): not set aside and not played by "
            "this batch" % (seed, swap, age))
    return keep, held


def game_files_since(out_dir, seed, swap, log_path, since):
    """The game file(s) a game wrote: the one its log names, else each game-<seed>-*.jsonl written since `since` whose
    game line, if it has one, is of this seating."""
    name = log_game_file(log_path)
    if name:
        return [Path(out_dir) / name]
    out = []
    for f in Path(out_dir).glob("game-%d-*.jsonl" % seed):
        if f.stat().st_mtime >= since - 1 and all(bool(g.get("swap")) == bool(swap) for g in iter_game_lines_of(f)):
            out.append(f)
    return out


def set_aside_unfinished(out_dir, seed, swap):
    """Before (seed, swap) is played again: move the game file its log names, when that file holds no game line (the
    last failed attempt of an earlier run, or a game cut by Ctrl-C), and the log, under crashed/ (unfinished-, named
    after the game file). Left in place it would count as a crash beside the replay forever, and run_one would
    overwrite its log. Returns the moved names."""
    out_dir = Path(out_dir)
    log_path = game_log(out_dir, seed, swap)
    name = log_game_file(log_path)
    if not name or not (out_dir / name).is_file() or any(True for _ in iter_game_lines_of(out_dir / name)):
        return []
    tag = "unfinished-swap%d-" % (1 if swap else 0)
    return _move_to_crashed(out_dir, [(out_dir / name, tag + name), (log_path, tag + Path(name).stem + ".log")])


def _move_to_crashed(out_dir, moves):
    """Move each (path, new name) that exists under crashed/; the batch manifest is copied there once, so cost_report
    can price what was set aside. Returns the moved names."""
    dest = Path(out_dir) / CRASHED_DIR
    dest.mkdir(exist_ok=True)
    man = Path(out_dir) / "batch-manifest.json"
    if man.is_file() and not (dest / man.name).exists():
        shutil.copy(str(man), str(dest / man.name))
    moved = []
    for p, name in moves:
        if p.is_file():
            p.rename(dest / name)
            moved.append(name)
    return moved


def normalize_tier_fast_types(v):
    """TIER_FAST_TYPES as it is compared, stamped and passed: lowercased, de-duplicated, sorted,
    comma-joined; empty string when unset. Matches PlayerControllerLLM.tierFastTypesLabel so the
    --tier-fast-types value, the manifest and the game line all name the same condition."""
    if not v:
        return ""
    return ",".join(sorted({p.strip().lower() for p in str(v).split(",") if p.strip()}))


def condition_diff_norm(m, k):
    """A condition field as compared on resume. A manifest written before native_tools existed ran
    without it; one written before a flag recorded its env key, if at all, as an --env override."""
    env = m.get("env_overrides") or {}
    if k in ("native_tools", "answer_tool", "answer_tool_strict", "one_tier", "no_coaching", "one_chat", "turn_chat",
             "propose_actions", "propose_audit", "propose_terse", "propose_notebook"):
        return bool(m.get(k))
    if k in ("ai_profile_a", "ai_profile_b"):
        return m.get(k) or ""        # a manifest from before the switch ran the compiled defaults
    if k == "match":
        return m.get(k) or "single"   # a manifest from before the flag played one game per seed and seating
    if k == "reasoning_effort":
        return m.get(k) or NO_EFFORT  # a manifest from before the flag sent none (a batch scrubbed the shell's)
    if k == "lookahead":
        return bool(m.get(k)) or env.get("LOOKAHEAD") == "1"
    if k == "plan_execute":
        return bool(m.get(k)) or env.get("PLAN_EXECUTE") == "1"
    if k == "tier_fast_types":
        return normalize_tier_fast_types(m.get(k)) or normalize_tier_fast_types(env.get("TIER_FAST_TYPES"))
    if k == "env_overrides":
        return {e: v for e, v in env.items() if e not in PROMOTED_ENV_KEYS}
    if k == "ambient_env":
        return m.get(k) or {}         # a manifest from before the field recorded none
    if k == "players":
        return m.get(k) or 2          # a manifest from before the field seated two
    if k == "seats_cd":
        # A manifest from before a seat C or D could be a model recorded no models there: none.
        return {i: dict({"smart": None, "fast": None}, **seat) for i, seat in (m.get(k) or {}).items()}
    if k == "launch":
        # A manifest from before the field: check_resume_condition reads build.json beside it as "build".
        return m.get(k) or "checkout"
    return m.get(k)


def condition_diff(old, new):
    """[(key, old_value, new_value)] over CONDITION_KEYS that differ."""
    return [(k, condition_diff_norm(old, k), condition_diff_norm(new, k)) for k in CONDITION_KEYS
            if condition_diff_norm(old, k) != condition_diff_norm(new, k)]


def load_manifest(out_dir):
    p = Path(out_dir) / MANIFEST_NAME
    if not p.is_file():
        return None
    try:
        m = json.loads(p.read_text(encoding="utf-8"))
    except (OSError, ValueError) as e:
        raise ManifestError("unreadable %s: %s" % (p, e))
    if not isinstance(m, dict) or m.get("schema") != MANIFEST_SCHEMA:
        raise ManifestError("%s is not a %s manifest" % (p, MANIFEST_SCHEMA))
    return m


class ManifestError(Exception):
    pass


def legacy_dir_condition(out_dir):
    """Condition fields recoverable from the game lines of a directory that
    predates the manifest, or None when there are no game lines. Fields the
    lines do not carry are omitted (unknowable, not 'matches')."""
    field_map = {
        "context_profile": "context_profile", "memory_tools": "memory_tools",
        "rules_tool": "rules_tool", "native_tools": "native_tools", "answer_tool": "answer_tool",
        "controller_a": "controller_a", "controller_b": "controller_b",
        "smart_a": "smart_a", "smart_b": "smart_b", "fast_a": "fast_a", "fast_b": "fast_b",
        "name_a": "deck_a", "name_b": "deck_b", "discipline": "discipline",
        "checkpoint_sha": "checkpoint_sha", "engine_sha": "engine_sha",
        "overlay_sha": "overlay_sha", "deck_sha": "deck_sha",
    }
    seen = {}
    n = 0
    for rec in iter_game_lines(out_dir):
        n += 1
        # A game line written before native_tools existed ran the text grammar (or no tools).
        # Without this a legacy directory of text-grammar games would accept native-tools games.
        rec = dict({"native_tools": False, "answer_tool": False}, **rec)
        for key, field in field_map.items():
            if field in rec:
                seen.setdefault(key, set()).add(json.dumps(rec[field], sort_keys=True))
    if not n:
        return None
    return {"n_game_lines": n,
            "fields": {k: [json.loads(v) for v in sorted(vals)] for k, vals in seen.items()}}


def unstamped_lookahead(manifest):
    """Whether a game line with no `lookahead` stamp ran with it on. Lines from before the stamp
    (2026-10-13) cannot say for themselves; a manifest from before --lookahead can (its
    --env LOOKAHEAD=1). Under a manifest that has the key, every line was written by a JVM that
    stamps it, so an unstamped one is off, as run_one judged it when it was written."""
    if manifest is None or "lookahead" in manifest.get("condition", {}):
        return False
    return condition_diff_norm(manifest.get("condition", {}), "lookahead")


def unstamped_play_switch(manifest, key, env_key):
    """The value a game line with no `<key>` stamp ran with, when a manifest from before that flag
    recorded it as an --env override (`--env PLAN_EXECUTE=1`, `--env TIER_FAST_TYPES=...`); None when
    the manifest already has the key (every line was written by a JVM that stamps it) or cannot say.
    Mirrors unstamped_lookahead: these two switches were settable by --env before they got flags."""
    if manifest is None or key in manifest.get("condition", {}):
        return None
    return condition_diff_norm(manifest.get("condition", {}), key)


def lookahead_problem(out_dir, unstamped, condition):
    """(key, recorded, requested) when the directory's games did not all run with the requested
    lookahead value, each line read by its own stamp or, unstamped, as `unstamped`; else None."""
    want = bool(condition.get("lookahead"))
    seen = {bool(rec.get("lookahead", unstamped)) for rec in iter_game_lines(out_dir)}
    return ("lookahead", sorted(seen), want) if seen and seen != {want} else None


def check_resume_condition(out_dir, condition, cited):
    """Refuse (return a message) when out_dir already holds games launched
    under a different condition; None when resuming is safe. Legacy dirs
    without a manifest are compared on whatever their game lines recorded;
    in cited mode an unverifiable legacy dir is refused outright."""
    manifest = load_manifest(out_dir)
    if manifest is not None:
        # A manifest older than --text-tools cannot say which protocol ran; its game lines can.
        recorded = manifest.get("condition", {})
        if "launch" not in recorded:
            # Isolated builds came before the field: build.json beside such a manifest marks a build-mode run.
            recorded = dict(recorded, launch="build" if (Path(out_dir) / "build.json").exists() else "checkout")
        lines = legacy_dir_condition(out_dir) if "native_tools" not in recorded else None
        # A manifest from before --lookahead that recorded nothing reads as off; every game line
        # stamped with the requested value proves otherwise.
        want_la = bool(condition.get("lookahead"))
        stamps = [rec.get("lookahead") for rec in iter_game_lines(out_dir)]
        proven = ("lookahead" not in recorded and not condition_diff_norm(recorded, "lookahead")
                  and stamps and all(s == want_la for s in stamps))
        diff = [d for d in condition_diff(recorded, condition)
                if not ((proven and d[0] == "lookahead") or (lines and d[0] == "native_tools")
                        or (d[0] == "game_format" and "game_format" not in recorded))]
        # A manifest from before the field did not record the format: each game line's stamp says it.
        if "game_format" not in recorded:
            seen = sorted({rec.get("game_format", "legacy") for rec in iter_game_lines(out_dir)})
            if seen and seen != [condition.get("game_format")]:
                diff.append(("game_format", seen, condition.get("game_format")))
        if lines and lines["fields"]["native_tools"] != [bool(condition.get("native_tools"))]:
            diff.append(("native_tools", lines["fields"]["native_tools"], bool(condition.get("native_tools"))))
        la = lookahead_problem(out_dir, unstamped_lookahead(manifest), condition)
        if la and not any(d[0] == "lookahead" for d in diff):
            diff.append(la)
        if diff:
            old = ("ambient_env" not in recorded and any(d[0] == "ambient_env" for d in diff))
            return ("%s already holds games under a different condition; a batch "
                    "directory is one experiment. Differences:\n           - "
                    % out_dir
                    + "\n           - ".join("%s: recorded %r, requested %r" % d for d in diff)
                    + ("\n           This manifest predates ambient_env, so the shell its games ran from is unknown; "
                       "to resume it, unset %s in this shell." % ", ".join(sorted(condition.get("ambient_env") or {}))
                       if old else "")
                    + "\n           Use a new --out for the new condition.")
        return None
    legacy = legacy_dir_condition(out_dir)
    if legacy is None:
        return None
    problems = []
    for key, vals in legacy["fields"].items():
        want = condition.get(key)
        if key == "context_profile" and want is None:
            want = DEFAULT_CONTEXT_PROFILE
        if key in ("memory_tools", "rules_tool", "native_tools", "answer_tool"):
            want = bool(want)
        if key in ("controller_a", "controller_b", "smart_a", "smart_b",
                   "fast_a", "fast_b") and want is None:
            continue  # runner left it to the JVM default; cannot compare
        if len(vals) > 1 or vals[0] != want:
            problems.append("%s: recorded %s, requested %r" % (key, vals, want))
    la = lookahead_problem(out_dir, False, condition)
    if la:
        problems.append("%s: recorded %s, requested %r" % la)
    unverifiable = [k for k in ("context_profile", "memory_tools", "rules_tool", "checkpoint_sha")
                    if k not in legacy["fields"]]
    if problems:
        return ("%s has no %s but its %d game line(s) record a different condition:"
                "\n           - " % (out_dir, MANIFEST_NAME, legacy["n_game_lines"])
                + "\n           - ".join(problems)
                + "\n           Use a new --out for the new condition.")
    if unverifiable and cited:
        return ("%s has no %s and its game lines do not record %s, so the "
                "condition of the games already there cannot be verified. Cited "
                "batches may not resume into it; use a new --out."
                % (out_dir, MANIFEST_NAME, ", ".join(unverifiable)))
    if unverifiable:
        log("[warn] %s predates the batch manifest and its game lines do not "
            "record %s; the condition of the existing games is unverified."
            % (out_dir, ", ".join(unverifiable)))
    return None


def write_manifest(out_dir, condition, seeds, pairs, jobs, argv=None):
    """Create or extend the batch manifest. The condition is written once;
    every invocation (initial or resume) is appended to `invocations`."""
    p = Path(out_dir) / MANIFEST_NAME
    existing = load_manifest(out_dir)
    entry = {"utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
             "seeds": seeds, "pairs": bool(pairs), "jobs": jobs,
             "argv": list(argv) if argv is not None else None}
    if existing is None:
        m = {"schema": MANIFEST_SCHEMA, "condition": condition, "invocations": [entry]}
    else:
        m = existing
        m.setdefault("invocations", []).append(entry)
    tmp = p.with_suffix(".tmp")
    tmp.write_text(json.dumps(m, indent=2, sort_keys=True), encoding="utf-8")
    os.replace(tmp, p)
    return m


# ----------------------------------------------------------- cited guards

def format_guard(args):
    """--format: every deck must be legal in it by the pinned engine's format data, or nothing launches."""
    if not getattr(args, "format", None):
        return
    if is_commander(args):
        # A Commander deck is a Forge .dck naming its commander; the engine checks the rest when it seats it.
        for d in {getattr(args, "deck_" + i, None) for i in ("a", "b") + EXTRA_SEATS} - {None}:
            try:
                text = Path(d).read_text(encoding="utf-8", errors="replace")
            except OSError as e:
                text = "(unreadable: %s)" % e
            if not d.lower().endswith(".dck") or "[Commander]" not in text:
                print("run_batch: REFUSING: %s is not a Commander deck: a Forge .dck with a [Commander] section (or a "
                      "precon's name)" % d, file=sys.stderr)
                sys.exit(2)
        return
    import deck_legality
    forge = deck_legality.forge_home()
    fmt = deck_legality.read_format(forge, args.format)
    printings = deck_legality.read_printings(forge)
    limits = deck_legality.read_copy_limits(forge)
    for d in {x for x in (args.deck_a, args.deck_b) if x}:
        bad = deck_legality.problems(deck_legality.read_deck(d), fmt, printings, limits)
        if bad:
            print("run_batch: REFUSING: %s is not legal in %s:\n  - %s" % (d, fmt["name"], "\n  - ".join(bad)),
                  file=sys.stderr)
            sys.exit(2)


def env_refusal(k):
    """Why `--env k=...` is refused in every mode, or None."""
    if k in CONDITION_ENV_KEYS:
        return ("--env %s is not allowed in any mode; use --context-profile / --memory-tools / --rules-tool / "
                "--text-tools / --text-answers / --answer-tool-strict / --lookahead / --one-tier / --two-tier / "
                "--no-coaching / --turn-chat / --tier-fast-types / --format / "
                "--ai-profile-a / --ai-profile-b / --reasoning-effort / --match so the condition is recorded and guarded." % k)
    if k in ("OPENROUTER_MAX_PRICE", "OPENROUTER_QUANTIZATIONS"):
        return ("--env %s is not allowed: a batch sends no price ceiling or precision filter (a puzzle run has "
                "puzzle_solve.py --max-price-at-list / --quantizations)" % k)
    if k == "OPENROUTER_BASE_URL":
        return "--env %s is not allowed: the key, consent and price checks read the shell's, so export it there" % k
    if k in RUN_DEFINING_KEYS:
        # The seats, models, decks, seed and provenance have flags (or the runner sets them): an --env value would
        # name a model the budget and key checks never see (they read the flags).
        return ("--env %s is not allowed in any mode: it defines the run; use its flag (--controller-a/-b, "
                "--smart-a/-b, --fast-a/-b, --deck/-a/-b, --name-a/-b, --seeds, --cap-minutes, --checkpoint) so the "
                "guards and the manifest see it." % k)
    return None


def cited_pre_guards(args):
    """Guards 1-3 (spec C). Pure — no forge-home, no dir creation. Runs
    FIRST so a misconfigured cited run refuses before anything launches."""
    # --- guard 0: no development lane in a cited number (owner, 2026-10-24) ---
    if has_cli_seat(args):
        _refuse("a seat on the Claude CLI (%s) is a development lane on the operator's own Claude subscription and is "
                "never part of a benchmark score; run it with --exploratory." % cost_report.CLI_PREFIX)
    # --- guard 1: mirror deck ---
    da, db = args.deck_a, args.deck_b
    if not da or not db:
        _refuse("a mirror deck is required — pass --deck PATH (sets both seats) "
                "or matching --deck-a/--deck-b.")
    pa = Path(da).expanduser().resolve()
    pb = Path(db).expanduser().resolve()
    # The one asymmetric matchup cited mode accepts: a cross-panel cell, whose deck pair is fixed by
    # the frozen panels file and whose two decklists still hash to the pins recorded there.
    pin = getattr(args, "cross_pin", None)
    if pa != pb and pin:
        if (_deck_sha(pa), _deck_sha(pb)) != tuple(pin):
            _refuse("cross-panel decks do not match their pins %s (got %s, %s)"
                    % (list(pin), _deck_sha(pa), _deck_sha(pb)))
    elif pa != pb:
        _refuse("mirror-only: DECK_A and DECK_B must resolve to the SAME file "
                "(got %s\n           vs %s)." % (pa, pb))
    if not pa.is_file():
        _refuse("deck file does not exist: %s" % pa)
    if pa.stat().st_size == 0:
        _refuse("deck file is empty: %s" % pa)
    args.deck_a = str(pa)
    args.deck_b = str(pb)

    na = args.name_a or "Identity-A"
    nb = args.name_b or "Identity-B"
    if na == nb:
        _refuse("DECK_A_NAME and DECK_B_NAME must differ for identity keying "
                "(both were %r) — use --name-a/--name-b." % na)
    args.name_a, args.name_b = na, nb

    # --- guard 2: forced heuristic switches, no user override ---
    for kv in args.env or []:
        k = kv.split("=", 1)[0]
        if k in CITED_FORCED_KEYS:
            _refuse("cited mode forces %s and forbids overriding it via --env." % k)
        if k in AMBIENT_CONDITION_KEYS:
            _refuse("cited mode forbids --env %s: it changes what the seat is given or how its calls go, and a "
                    "cited batch runs the defaults (the shell's value is scrubbed too)." % k)
        if k.startswith(CTX_OVERRIDE_PREFIX):
            _refuse("cited mode forbids per-knob context overrides (--env %s); a "
                    "cited condition is a named --context-profile, nothing else." % k)
    if args.plan_a or args.plan_b:
        _refuse("plans (PLAN_A/PLAN_B) are an expert-knowledge confound and are "
                "forbidden in cited mode.")

    # --- guard 3b: held-out seeds only ---
    cited_seed_guard(args)


def cited_seed_guard(args):
    """A cited win rate must be measured on seeds the model was not trained on.

    runs/stage1-student-eval and runs/stage2-student-eval both played seeds
    501-525 while 13 of those 25 seeds sat in datasets/stage1-v1 — the student
    was graded on shuffles whose winning lines it had been fine-tuned on. No
    amount of confidence interval fixes that, so the check belongs here, before
    the games run, not in the analysis afterwards.

    Refuses on either failure mode: a seed declared as training/harness/
    unregistered in eval/seed_registry.json, or a seed that is in a training
    corpus right now regardless of what the registry says."""
    try:
        registry = seed_registry.load_registry()
    except seed_registry.RegistryError as e:
        _refuse("seed registry is unusable (%s). Cited mode needs it to tell a "
                "held-out seed from a trained-on one." % e)

    problems = seed_registry.cited_seed_violations(registry, args.seeds)
    if problems:
        banks = ", ".join("%s %s" % (b["name"], seed_registry.fmt_ranges(b["ranges"]))
                          for b in registry.eval_only_banks) or "(none declared)"
        _refuse("these seeds cannot carry a cited eval:\n           - "
                + "\n           - ".join(problems)
                + "\n           eval-only bands: " + banks
                + "\n           (inspect with: python3 eval/seed_registry.py classify "
                  "<spec>)")


def finalize_provenance_and_cap(args, cited):
    """Guards 4-5 (spec C): derive the per-tier cap when --cap-minutes was
    omitted, compute provenance env, and (cited only) refuse on spike drift.
    Requires args.forge_home already resolved."""
    forced = {}
    if cited:
        forced["PLAN_A"] = ""
        forced["PLAN_B"] = ""
    if args.name_a:
        forced["DECK_A_NAME"] = args.name_a
    if args.name_b:
        forced["DECK_B_NAME"] = args.name_b

    # Drift check (cited refuses; exploratory only notes it). A game from an isolated build does not run the installed
    # overlay's classes (GameBuild has already refused a build of any other overlay than this worktree's), but it still
    # reads the card scripts an engine patch makes under the checkout's res/: those files are checked in both modes.
    build = getattr(args, "game_build", None)
    drift = _spike_drift(args.forge_home) if build is None else _spike_drift(args.forge_home, java=False)
    if drift:
        if cited and build is not None:
            _refuse("installed card script(s) differ from this worktree's forge-overlay: %s. A game from the build "
                    "has its card scripts read from the Forge checkout at run time (the compiled classes come from "
                    "the build): run `FORGE_HOME=%s bash install.sh` first." % (", ".join(drift), args.forge_home))
        elif cited:
            _refuse("installed overlay file(s) differ from this checkout's "
                    "forge-overlay: %s — run `bash install.sh` first."
                    % ", ".join(drift))
        else:
            log("[warn] overlay drift (%s) — installed %s != this overlay."
                % (", ".join(drift), "JVM code" if build is None else "card scripts"))

    forced["RUN_DISCIPLINE"] = "cited" if cited else "exploratory"
    forced["ENGINE_SHA"] = _engine_sha(args.forge_home)
    forced["OVERLAY_SHA"] = _overlay_sha(args.forge_home) if build is None else build.overlay_sha
    # A cross-panel cell stamps both decks, so its deck_sha names the whole matchup (panel_score.py
    # checks it per cell). Other runs keep the historical one-deck stamp: changing it would refuse
    # every resume into an existing asymmetric exploratory directory.
    forced["DECK_SHA"] = (panel_score.pair_deck_sha(_deck_sha(args.deck_a), _deck_sha(args.deck_b))
                          if getattr(args, "cross_pin", None) else _deck_sha(args.deck_a or args.deck_b))
    forced["CHECKPOINT_SHA"] = _checkpoint_sha(args.checkpoint)
    # Which declared band these seeds came from, stamped on every game line so
    # the artifact says whether it was held-out without re-deriving it later.
    try:
        forced["SEED_BANK"] = seed_registry.seed_bank_label(
            seed_registry.load_registry(), args.seeds)
    except seed_registry.RegistryError as e:
        # Exploratory runs must not be blocked by a registry problem; cited runs
        # already refused in cited_seed_guard.
        log("[warn] seed registry unusable (%s) -> seed_bank=unregistered" % e)
        forced["SEED_BANK"] = seed_registry.UNREGISTERED
    args.forced_env = forced

    # Guard 4: per-tier cap derivation (only when not explicitly given).
    if args.cap_minutes is None:
        args.cap_minutes = derive_cap_minutes(args)
        log("[cap] --cap-minutes not given; derived %g min from controllers/models."
            % args.cap_minutes)

    log("[provenance] engine=%s overlay=%s deck=%s discipline=%s"
        % (forced["ENGINE_SHA"], forced["OVERLAY_SHA"], forced["DECK_SHA"],
           forced["RUN_DISCIPLINE"]))
    log("[provenance] checkpoint=%s seed_bank=%s"
        % (forced["CHECKPOINT_SHA"], forced["SEED_BANK"]))
    log("[condition] context_profile=%s memory_tools=%s"
        % (args.context_profile or "(unset: default " + DEFAULT_CONTEXT_PROFILE + ")",
           "1" if args.memory_tools else "off"))
    ambient = ambient_condition_env()
    if ambient:
        log("[condition] %s from the shell: %s" % (
            "scrubbed (cited)" if cited else "inherited and recorded in the manifest",
            ", ".join("%s=%s" % kv for kv in sorted(ambient.items()))))
    if forced["CHECKPOINT_SHA"] == "unknown":
        log("[warn] no --checkpoint given: the game line will not say which weights "
            "played. The endpoint's served_* fields are then the only identity, and "
            "an alias spec (e.g. openrouter:default_model) may not resolve to one.")


def reasoning_effort_refusal(args):
    """Why --reasoning-effort cannot run on this batch's seats, or None: no openrouter: smart seat would send it, or a
    model's endpoint does not list the value (OpenRouterBridge.effortRefusal refuses it too, at the bridge)."""
    effort = getattr(args, "reasoning_effort", None)
    if effort is None:
        return None
    smart = [m for m in (getattr(args, "smart_" + i, None) for i in llm_seats(args))
             if m and m.startswith("openrouter:")]
    if not smart:
        return "--reasoning-effort %s needs an llm seat whose smart model is openrouter: (no other lane sends it)" % effort
    for spec in smart:
        ok = MODEL_EFFORTS.get(spec[len("openrouter:"):].lower())
        if ok is not None and effort not in ok:
            return "--reasoning-effort %s is not an effort %s accepts (it takes %s)" % (
                effort, spec[len("openrouter:"):], ", ".join(sorted(ok)))
    return None


def effective_llm_models(args):
    """The model specs the llm seats name (an unset tier is refused: unpinned_llm_tiers; the JVM has no default
    model). Empty list -> no llm seat. Every seat in play (llm_seats: A and B default to llm, C and D to ai)."""
    return [m for i in llm_seats(args) for m in (getattr(args, "smart_" + i, None), getattr(args, "fast_" + i, None))
            if m]


def cli_specs(args):
    """The llm seats' specs that run on the local Claude CLI (cost_report.is_cli_lane), sorted and distinct."""
    return sorted(set(m for m in effective_llm_models(args) if cost_report.is_cli_lane(m)))


def unpinned_llm_tiers(args):
    """Flags an llm seat leaves unset (issue #234). A seat with no controller is an llm seat. An unset tier used
    to fall through to the in-JVM default model (Opus), which no stamp flagged: a Luna mirror launched with only seat A
    pinned played Luna against Opus 5.5. The JVM now refuses such a seat too."""
    return ["--%s-%s" % (tier, ident) for ident in llm_seats(args) for tier in ("smart", "fast")
            if not getattr(args, "%s_%s" % (tier, ident), None)]


def warn_parallel_jobs(args):
    """Spec-aware --jobs advice (measured basis: docs/eval/CONCURRENCY.md §7).
    claude-cli: specs shell out to the local Claude CLI and contend
    with the user's own interactive sessions -> jobs=1 territory. openrouter:
    specs are network-bound (~1GB RSS, near-zero CPU per JVM) -> RAM is the
    limit; floor/random-only batches are CPU-burst-bound instead."""
    if args.jobs <= 1:
        return
    models = effective_llm_models(args)
    bare = cli_specs(args)
    if bare:
        log("WARNING: --jobs=%d with Claude CLI model spec(s) %s — "
            "parallel games starve the local claude CLI (decisions time out "
            "and fall back to auto/ai, polluting the eval). Use --jobs 1 or "
            "openrouter:-prefixed specs." % (args.jobs, bare))
    elif not models and args.jobs > 8:
        log("WARNING: --jobs=%d for a no-LLM (floor/random/ai/ai-log) batch — these "
            "are CPU-bound ~25s bursts; >8 concurrent JVMs oversubscribe "
            "cores (see docs/eval/CONCURRENCY.md §7)." % args.jobs)
    elif models and args.jobs > 10:
        log("WARNING: --jobs=%d — openrouter-routed games are RAM-bound "
            "(~1GB RSS/JVM on a 24GB machine); count JVMs across ALL "
            "concurrently running batches, not just this one (see "
            "docs/eval/CONCURRENCY.md §7)." % args.jobs)


# ------------------------------------------------------- seed governance
#
# docs/eval/EVAL-DESIGN.md §6.5 reserves seed blocks (frozen-legacy 501-525,
# puzzle-mining 20000-29999, certification-holdout 30000-30099) that must
# never feed SFT/training data — see eval/seed_policy.py, the shared guard.
# run_batch.py itself is NOT refused here: playing eval games on a reserved
# seed is exactly what those blocks are FOR (frozen anchors, mining runs,
# certification holdouts). This is a non-fatal heads-up only, so a batch
# aimed at a reserved block (deliberately) is not blocked, but a batch that
# reserved seeds slipped into BY ACCIDENT (e.g. a copy-pasted --seeds range)
# gets a loud reminder before the games it writes are later fed to
# mine_puzzles.py (which tags each mined puzzle with its seed block
# (seed_block) and does not refuse: whoever trains on mined puzzles must
# filter on that tag).

def warn_reserved_seeds(seeds):
    """Print a loud, non-fatal warning if any requested seed falls in a
    reserved eval block."""
    offenders = seed_policy.check_seeds(seeds)
    if not offenders:
        return
    bar = "=" * 72
    log(bar)
    log("  NOTE: some requested seed(s) are in RESERVED eval blocks (%s)."
        % seed_policy.DOC_POINTER)
    log("  That's fine if this run IS the frozen-anchor/mining/certification")
    log("  use those blocks exist for — but games on these seeds must NEVER")
    log("  be fed into mine_puzzles.py or any training data.")
    for block in sorted(offenders):
        log("  [%s] %s" % (block, ", ".join(str(s) for s in offenders[block])))
    log(bar)


def derive_cap_minutes(args):
    """Per-tier default cap (minutes): no llm seat -> 15; any opus -> 240; all-haiku llm -> 120; anything else
    llm -> 240 (conservative). The opus and haiku branches match any spec naming those models (a claude-cli: spec,
    or an openrouter: anthropic slug); every other model, Luna included, takes the 240 branch.

    A Commander or more-seat game is longer: 30 with no llm seat (four Forge AI seats played 56-77 turns in 37-84 s;
    a random seat among three, 72 turns in 46 s), else 120 + 90 a model seat. The study's estimate is 70-100 minutes
    for one model seat among three AI (330-450 decisions at 12.9 s) and 4.7-6.5 hours for four (audit/COMMANDER.md
    Part D, by the per-decision figures of 32 Luna games)."""
    models = effective_llm_models(args)
    if placed(args):
        return 30.0 if not models else 120.0 + 90.0 * len(llm_seats(args))
    if not models:
        return 15.0
    if any("opus" in m for m in models):
        return 240.0
    if all("haiku" in m for m in models):
        return 120.0
    # sonnet/other -> use the long cap.
    return 240.0


def default_out_label(args):
    """e.g. 'floor-vs-random' / 'llm-haiku-vs-random' from controllers/models,
    suffixed with the context condition when it departs from the baseline."""
    def side(ctrl, smart):
        ctrl = ctrl or "llm"
        if ctrl == "llm" and smart:
            return "llm-%s" % smart
        return ctrl
    label = "%s-vs-%s" % (side(args.controller_a, args.smart_a),
                          side(args.controller_b, args.smart_b))
    if getattr(args, "context_profile", None):
        label += "-ctx-%s" % re.sub(r"[^A-Za-z0-9._-]+", "_", args.context_profile)
    if getattr(args, "memory_tools", False):
        label += "-memtools"
    return label


# ------------------------------------------------------------------ main

def load_secrets():
    """Auto-load <repo>/secrets.env into the environment (setdefault — real env
    wins), same as tournament.py. run_batch.py historically
    lacked this, so a direct invocation from a fresh shell launched JVMs that
    all died at the egress-consent check (2026-07-21 stage0 relaunch: 7 games
    failed at startup before this fix)."""
    path = REPO_ROOT / "secrets.env"
    if not path.is_file():
        return
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        os.environ.setdefault(k.strip(), v.strip())


def preflight_openrouter(args):
    """Refuse up front, with one clear message, instead of spawning a batch of
    JVMs that each crash at LLMBridgeFactory.create()'s key/egress checks."""
    models = effective_llm_models(args)
    if not any(m.startswith(cost_report.API_PREFIXES) for m in models):
        return
    base_url = os.environ.get("OPENROUTER_BASE_URL", "")
    problem = cost_report.local_model_problem(models, base_url)
    if problem:
        sys.exit("run_batch: REFUSING: " + problem)
    if cost_report.is_loopback(base_url):
        return   # nothing leaves the machine: the JVM asks for neither the key nor the opt-in there
    if not os.environ.get("OPENROUTER_API_KEY"):
        sys.exit("OPENROUTER_API_KEY not set (secrets.env missing?) — an "
                 "openrouter: model spec is in play; refusing to launch JVMs "
                 "that would all crash at startup.")
    if os.environ.get("OPENROUTER_ALLOW_EGRESS") != "1":
        sys.exit("OPENROUTER_ALLOW_EGRESS=1 not set — egress consent required "
                 "for openrouter: specs (see secrets.env.example); refusing to "
                 "launch JVMs that would all crash at startup.")


def build_parser():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--seeds", type=parse_seeds, default=None,
                    help="'1..20' inclusive range, or '3,7,42' explicit list. Required, except "
                         "with --panel, where it defaults to the panel's published seeds and "
                         "must be a subset of them")
    ap.add_argument("--pairs", action="store_true",
                    help="play each seed twice with SWAP_SEATS flipped (paired design)")
    ap.add_argument("--exploratory", action="store_true",
                    help="opt out of cited-mode guards (mirror deck, forced "
                         "heuristics-off, held-out seeds, no Claude CLI seat). Numbers become NON-citable.")
    ap.add_argument("--jobs", type=int, default=1,
                    help="parallel game processes (each a separate JVM), in any mode; warn_parallel_jobs "
                         "advises a ceiling. default 1")
    ap.add_argument("--out",
                    help="output dir for JSONL + stdout logs. Optional: defaults "
                         "to runs/<UTC-timestamp>-<label> under the repo root.")
    ap.add_argument("--forge-home", default=puzzle_format.forge_checkout(),
                    help="the Forge checkout the games run from (default: $FORGE_HOME as given if set, else "
                         "~/code/forge or /root/forge; puzzle_format.forge_checkout)")
    ap.add_argument("--build", metavar="DIR",
                    help="the isolated build the games run from: an acceptance OUT holding classes/, classpath.txt and "
                         "overlay-sha.txt (STAGES=\"classpath compile\" builds one). Default: the newest one under "
                         "runs/harness-acceptance compiled from this worktree's overlay. A build of another overlay "
                         "is refused")
    ap.add_argument("--from-checkout", action="store_true",
                    help="run the games through run-llm-headless.sh in --forge-home instead, on the classes "
                         "install.sh and mvn install put there (the installed overlay must match this worktree's)")
    ap.add_argument("--cap-minutes", type=float, default=None,
                    help="per-game wall-clock cap in minutes; sets GAME_CAP_MS. "
                         "0 disables. Omitted -> derived per-tier (no-llm 15, "
                         "all-haiku 120, opus 240).")
    # deck selection
    ap.add_argument("--deck",
                    help="mirror decklist for BOTH seats (sets --deck-a and "
                         "--deck-b). The cited-mode convenience flag.")
    ap.add_argument("--format", default=None,
                    help="GAME_FORMAT the decks are built for (legacy, modern, standard, pauper). Told to the seat "
                         "and recorded on the game line; a deck that is not legal in it by the engine's own format "
                         "data (eval/deck_legality.py) is refused. commander plays Forge's Commander game: each "
                         "deck a .dck with a [Commander] section or a precon's name (res/quest/commanderprecons); "
                         "exploratory only.")
    ap.add_argument("--deck-a", help="DECK_A path")
    ap.add_argument("--deck-b", help="DECK_B path")
    ap.add_argument("--name-a", help="DECK_A_NAME (identity key; cited default Identity-A)")
    ap.add_argument("--name-b", help="DECK_B_NAME (identity key; cited default Identity-B)")
    # per-seat pass-through (only exported when given, so runner defaults apply)
    ap.add_argument("--smart-a", help="SMART_MODEL_A")
    ap.add_argument("--smart-b", help="SMART_MODEL_B")
    ap.add_argument("--fast-a", help="FAST_MODEL_A")
    ap.add_argument("--fast-b", help="FAST_MODEL_B")
    ap.add_argument("--controller-a", choices=["llm", "random", "floor", "ai", "ai-log"],
                    help="CONTROLLER_A")
    ap.add_argument("--controller-b", choices=["llm", "random", "floor", "ai", "ai-log"],
                    help="CONTROLLER_B")
    ap.add_argument("--players", type=int, default=None,
                    help="seats at the table, 2 (default) to 4: seats C and D take --deck-c/-d, --name-c/-d, "
                         "--controller-c/-d (default ai), --smart-c/-d, --fast-c/-d, --ai-profile-c/-d. Exploratory only.")
    for ident in EXTRA_SEATS:
        ap.add_argument("--deck-" + ident, help="DECK_%s path (with --format commander, a .dck or a precon's name)"
                        % ident.upper())
        ap.add_argument("--name-" + ident, help="DECK_%s_NAME (default: the deck file's name)" % ident.upper())
        ap.add_argument("--controller-" + ident, choices=["random", "floor", "ai", "ai-log", "llm"],
                        help="CONTROLLER_%s (default ai; llm needs --smart-%s and --fast-%s)"
                        % (ident.upper(), ident, ident))
        ap.add_argument("--smart-" + ident, help="SMART_MODEL_%s (a model seat %s)" % (ident.upper(), ident.upper()))
        ap.add_argument("--fast-" + ident, help="FAST_MODEL_%s (a model seat %s)" % (ident.upper(), ident.upper()))
    ap.add_argument("--plan-a", help="PLAN_A (forbidden in cited mode)")
    ap.add_argument("--plan-b", help="PLAN_B (forbidden in cited mode)")
    ap.add_argument("--checkpoint",
                    help="identity of the weights under test: a path (adapter dir "
                         "or file, hashed) or an opaque tag. Stamped as "
                         "CHECKPOINT_SHA on every game line. Strongly recommended "
                         "whenever the model spec is an alias the endpoint resolves.")
    ap.add_argument("--context-profile", metavar="NAME",
                    help="CONTEXT_PROFILE for every game (a registered name such "
                         "as v4-faithful, v1-compat, v3-compact; the JVM refuses an "
                         "unknown one at launch). Unset = v4-faithful, the faithful "
                         "seat; v1-compat is the historical baseline and only a named "
                         "arm. Stamped as context_profile/"
                         "context_sha on each game line and in the batch manifest.")
    ap.add_argument("--memory-tools", action="store_true",
                    help="MEMORY_TOOLS=1: give LLM seats the evidence-archive tools "
                         "(MEMORY SEARCH/READ/NOTE). Default off. Agent-plus-tools "
                         "results are a separate condition from unassisted play and "
                         "must live in their own --out.")
    ap.add_argument("--budget-usd", type=float, default=None, metavar="USD",
                    help="stop starting games once this directory's estimated spend (eval/cost_report.py) "
                         "reaches USD. Games in flight finish, so the overshoot is at most --jobs games (--jobs "
                         "matches under --match, each up to three games). "
                         "Rerun with a larger value to resume. Refuses a model with no price on file. Required "
                         "whenever a seat names a paid openrouter:/jev: model (free seats and claude-cli: need none).")
    ap.add_argument("--retries", type=int, default=1, metavar="N",
                    help="play a game again up to N times when its JVM crashes, writes no game line or hangs "
                         "(default 1). The failed attempt's files move to <out>/crashed/ (still priced, never "
                         "aggregated) and the batch log says [retry]. 0 turns it off.")
    ap.add_argument("--text-tools", action="store_true",
                    help="NATIVE_TOOLS=0: with --memory-tools, use the text tool grammar instead "
                         "of native function calling. Native calling is the standard and is what "
                         "--memory-tools means on openrouter: seats; this flag is the opt-out, for "
                         "reproducing pre-2026-10-13 runs or measuring the protocol. A separate "
                         "condition: its own --out.")
    ap.add_argument("--text-answers", action="store_true",
                    help="ANSWER_TOOL=0: LLM seats answer each decision with a text tag line (CHOICE:, PICKS:, "
                         "BLOCKS: ...) instead of calling the `answer` function. The answer tool is the standard "
                         "wherever a seat is on openrouter:; this flag is the opt-out, for reproducing older runs "
                         "or measuring the protocol. A separate condition (stamped answer_tool); its own --out.")
    ap.add_argument("--answer-tool-strict", action="store_true",
                    help="ANSWER_TOOL_STRICT=1: send `strict: true` with a strict-mode answer schema (support "
                         "varies per OpenRouter endpoint). A separate condition (answer_tool_version ends "
                         "+strict); its own --out.")
    ap.add_argument("--one-tier", action="store_true",
                    help="the default since 2026-10-15 (kept so older command lines still run): every decision "
                         "goes to the smart model with its reasoning and system prompt; no fast tier.")
    ap.add_argument("--two-tier", action="store_true",
                    help="ONE_TIER=0: route 'minor' decisions to the fast tier (no reasoning), as before "
                         "2026-10-15. The harness deciding which questions deserve thought is a shortcut; this "
                         "is for measuring it. A separate condition (stamped one_tier=false); its own --out.")
    ap.add_argument("--no-coaching", action="store_true",
                    help="NO_COACHING=1: the system prompt drops PRINCIPLES and the static reference "
                         "(snapshot legend, worked examples, glossary). A separate condition (stamped "
                         "no_coaching); its own --out.")
    ap.add_argument("--turn-chat", action="store_true",
                    help="TURN_CHAT=1: the seat's conversation holds this game turn's decisions (each kept "
                         "as its calls, results and reasoning) and starts over each turn, so a multi-step "
                         "line stays in one train of thought. A separate condition (stamped turn_chat); "
                         "its own --out.")
    ap.add_argument("--claude-cli-effort", choices=("low", "medium", "high", "xhigh", "max"), default=None,
                    help="a claude-cli: seat only: the CLI's --effort (CLAUDE_BRIDGE_EFFORT); unset is the CLI's "
                         "default. Pinned, never inherited from the shell")
    ap.add_argument("--match", choices=sorted(MATCH_GAMES), default=None,
                    help="MATCH=bo3: each seed and seating is a best-of-three match with sideboarding (one JVM, one "
                         "game file, the match line after the last game; MATCH_CAP_MS = three --cap-minutes). A "
                         "condition (stamped match): its own --out. Exploratory and two-seat only, and every model "
                         "seat's deck needs a sideboard. Default: one game")
    ap.add_argument("--reasoning-effort", choices=EFFORTS, default=None,
                    help="SMART_REASONING_EFFORT: the reasoning effort every openrouter: seat's smart tier sends; "
                         "unset sends none (the provider's default). A named condition (stamped "
                         "reasoning_effort_a/_b): its own --out; a value the model does not list is refused")
    ap.add_argument("--claude-cli-thinking-tokens", type=int, default=None, metavar="N",
                    help="a claude-cli: seat only: the CLI's MAX_THINKING_TOKENS; unset is the CLI's default. "
                         "Pinned, never inherited from the shell")
    ap.add_argument("--lookahead", action="store_true",
                    help="LOOKAHEAD=1: LLM seats may preview a play option (`simulate`) before "
                         "choosing. Default off; a separate condition from unassisted play and must "
                         "live in its own --out.")
    ap.add_argument("--propose-actions", action="store_true",
                    help="PROPOSE_ACTIONS=1: the hidden-menu measurement arm. The seat is not shown the legal "
                         "plays, attackers or blockers; it proposes each play, its attack and its blocks "
                         "(`answer.action`, `declare_attackers`, `declare_blockers`) and the rules engine checks them, "
                         "returning the rule a rejected proposal breaks (docs/harness/ARCHITECTURE.md, 'The propose condition'). "
                         "Exploratory only; needs the answer tool; refused with --lookahead (its preview takes menu "
                         "numbers). A separate condition that must live in its own --out.")
    ap.add_argument("--propose-terse", action="store_true",
                    help="PROPOSE_TERSE=1, with --propose-actions: a refused proposal is told only 'ILLEGAL: that play "
                         "is not legal now.', not the rule it breaks (the message-detail arm). A separate condition "
                         "that must live in its own --out.")
    ap.add_argument("--propose-notebook", action="store_true",
                    help="PROPOSE_NOTEBOOK=1, with --propose-actions: each play, attack and blocks decision lists the "
                         "game's earlier refused proposals the seat was told, as it was told them (REFUSED EARLIER). "
                         "A separate condition that must live in its own --out.")
    for ident in ("a", "b") + EXTRA_SEATS:
        ap.add_argument("--ai-profile-" + ident, metavar="NAME", default=None,
                        help="AI_PROFILE_%s=<name>: a shipped Forge AI profile (Cautious, Default, Experimental, "
                             "Reckless) for identity %s's ai seat. Default: the compiled AiProps, the STR-AI "
                             "opponent. Exploratory only; its own --out." % (ident.upper(), ident.upper()))
    ap.add_argument("--tier-fast-types", metavar="TYPES", default=None,
                    help="TIER_FAST_TYPES=<comma list>: route those decision types to the fast "
                         "(non-reasoning) tier instead of the smart one. Default empty (all smart); "
                         "a separate condition from the default routing and must live in its own "
                         "--out.")
    ap.add_argument("--rules-tool", action="store_true",
                    help="RULES_TOOL=1: give LLM seats the Comprehensive Rules lookup "
                         "(RULES SEARCH/READ/SECTION/TERM/TOC). Default off; a separate "
                         "condition from unassisted play and must live in its own --out.")
    ap.add_argument("--env", action="append", metavar="KEY=VALUE",
                    help="extra env var for the runner (repeatable)")
    ap.add_argument("--panel", choices=["mirror", "cross"],
                    help="launch every cell of an STR-AI panel from --panel-file: identity A is the "
                         "pilot given by --controller-a/--smart-a/--fast-a, identity B the panel's "
                         "opponent (the Forge AI), one directory per cell under --out. The cross "
                         "panel also plays its AI-vs-AI control per cell. Needs --budget-usd, which "
                         "then caps the whole panel. Score with eval/panel_score.py")
    ap.add_argument("--panel-file", default=str(PANEL_FILE),
                    help="panels definition (default eval/suites/panels-v1.json)")
    ap.add_argument("--open-heldout", action="store_true",
                    help="with --panel and eval/suites/panels-heldout-v1.json: play the STR-HELDOUT panel, whose "
                         "seeds are the final exam. Each launch that starts a game spends them and adds a line to "
                         "eval/suites/heldout-openings.jsonl (commit it)")
    ap.add_argument("--panel-cells", metavar="ID,ID",
                    help="with --panel: only these cell ids (a partial panel is not scored as valid)")
    ap.add_argument("--no-control", action="store_true",
                    help="with --panel cross: skip the AI-vs-AI control cells")
    ap.add_argument("--sanity-arms", action="store_true",
                    help="after the scored block (each panel cell), play the zero-cost sanity arms on "
                         "the same seeds and decks: identity A as floor, random, and the LLM seat on "
                         "the loopback fake model with --policy empty and --policy garbage. Each arm "
                         "is a sibling directory <out>__sanity-<arm>; eval/sanity_arms.py checks that "
                         "none of them beats the floor. Needs --budget-usd")
    return ap


def main(argv=None):
    ap = build_parser()
    args = ap.parse_args(argv)
    refusal = opt_in_refusal(args)
    if refusal:
        raise SystemExit("run_batch: " + refusal)
    if args.panel and has_cli_seat(args):
        raise SystemExit("run_batch: a seat on the Claude CLI (%s) is a development lane and never part of a benchmark "
                         "score: a panel is one (owner, 2026-10-24)" % cost_report.CLI_PREFIX)
    refusal = cost_report.cli_flag_refusal(effective_llm_models(args), args.claude_cli_effort,
                                           args.claude_cli_thinking_tokens)
    if refusal:
        raise SystemExit("run_batch: " + refusal)
    refusal = reasoning_effort_refusal(args) or match_refusal(args)
    if refusal:
        raise SystemExit("run_batch: " + refusal)
    refused = lane_refusals(args)
    if refused:
        raise SystemExit("run_batch: " + "; ".join(refused) + " (the JVM refuses it too)")
    if args.rules_tool and not args.memory_tools:
        raise SystemExit("run_batch: --rules-tool needs --memory-tools: the seat offers the rules lookup only with "
                         "the lookup tools on, so --rules-tool alone records rules_tool=1 for games that never had it")
    if args.one_tier and args.two_tier:
        raise SystemExit("run_batch: --one-tier and --two-tier contradict each other")
    refusal = (propose_refusal(args) or ai_profile_refusal(args) or multiplayer_refusal(args)
               or jev_search_refusal(args, os.environ))
    if refusal:
        raise SystemExit("run_batch: " + refusal)
    if args.open_heldout and not args.panel:
        raise SystemExit("run_batch: --open-heldout opens the held-out panel; it needs --panel mirror --panel-file "
                         "eval/suites/panels-heldout-v1.json")
    if args.panel and placed(args):
        raise SystemExit("run_batch: a panel is two-seat Constructed; --players and --format commander are not")
    for kv in args.env or []:
        refusal = env_refusal(kv.split("=", 1)[0])
        if refusal:
            raise SystemExit("run_batch: " + refusal)
    if args.seeds is None and not args.panel:
        ap.error("--seeds is required (except with --panel)")
    if (args.panel or args.sanity_arms) and args.budget_usd is None:
        # A panel is 16 cells: the cost rule (CLAUDE.md, docs/STANDARDS.md section 6) is a budget on
        # the whole thing, never an unbounded launch.
        print("run_batch: REFUSING: --panel and --sanity-arms launch many games; pass --budget-usd "
              "(it caps every paid game they start).", file=sys.stderr)
        sys.exit(2)
    load_secrets()
    if args.panel:
        return run_panel(args)
    rc, out_dir = run_block(args)
    if args.sanity_arms:
        rc = max(rc, run_sanity_arms(args, out_dir))
    return rc


def run_block(args):
    """Launch one block (one directory, one condition). Returns (exit code, out_dir)."""
    missing = unpinned_llm_tiers(args)
    if missing:
        # Every mode: an exploratory run on an unintended model is as wrong as a cited one.
        print("run_batch: REFUSING: an llm seat must name both of its models; unset: %s. A seat with no "
              "--controller-x is an llm seat, and there is no default model (issue #234; the JVM refuses it "
              "too). Pass the models, or --controller-x ai|random|floor." % ", ".join(missing),
              file=sys.stderr)
        sys.exit(2)
    unpriced = unpriced_api_specs(args)
    if unpriced:
        print("run_batch: REFUSING: %s has no row in eval/pricing/prices.json, so what it spends cannot be checked "
              "(docs/STANDARDS.md section 6: a model with no price entry is not run). A model you serve on this "
              "machine is named openrouter:local/<name> and needs no row (eval/rl/README.md)."
              % ", ".join(unpriced), file=sys.stderr)
        sys.exit(2)
    paid = paid_api_specs(args)
    if paid and getattr(args, "budget_usd", None) is None:
        print("run_batch: REFUSING: %s may spend money; pass --budget-usd X (games are not started past it)."
              % ", ".join(paid), file=sys.stderr)
        sys.exit(2)
    if not getattr(args, "opening", None):      # a held-out panel passed its gate (heldout_opening) and said more
        warn_reserved_seeds(args.seeds)
    if not getattr(args, "fake_policy", None):
        preflight_openrouter(args)

    cited = not args.exploratory

    # --deck is convenience for a mirror: it sets both seats.
    if args.deck:
        if args.deck_a or args.deck_b:
            _refuse("--deck sets both seats; do not also pass --deck-a/--deck-b.")
        args.deck_a = args.deck
        args.deck_b = args.deck

    args.native_tools = native_tools_requested(args)
    args.answer_tool = answer_tool_requested(args)
    # One tier is the default (owner, 2026-10-15: no harness shortcuts); --two-tier is the measured opt-out.
    args.one_tier = not args.two_tier
    if args.answer_tool_strict and not args.answer_tool:
        _refuse("--answer-tool-strict needs the answer tool (an openrouter: LLM seat, without --text-answers).")

    # Deck paths are made ABSOLUTE here. A game's working directory is the Forge tree
    # (run-llm-headless.sh cd's into forge-gui-desktop), so a relative path never resolves — and
    # because Forge's desktop code starts an AWT thread, the JVM does NOT exit when buildPlayers
    # throws: the game lingers and burns the entire --cap-minutes before timing out. Refuse a
    # missing file now instead of losing the cap (seen 2026-10-13).
    for _k in ("deck_a", "deck_b") + tuple("deck_" + i for i in EXTRA_SEATS):
        _v = getattr(args, _k, None)
        if not _v:
            continue
        if is_commander(args):
            # A Commander deck may be named: a Forge precon (commander_deck).
            _v, _why = commander_deck(_v, Path(args.forge_home).expanduser())
            if _why:
                _refuse("--%s: %s" % (_k.replace("_", "-"), _why))
        _ap = os.path.abspath(os.path.expanduser(_v))
        if not os.path.isfile(_ap):
            _refuse("--%s %s does not exist (paths must resolve; the game runs from the Forge tree)"
                    % (_k.replace("_", "-"), _v))
        setattr(args, _k, _ap)

    # Cited guards 1-3 run FIRST: before forge-home is touched and before any
    # directory is created, so a mirror-guard violation refuses cleanly.
    format_guard(args)
    if cited:
        cited_pre_guards(args)
    else:
        bar = "=" * 72
        log(bar)
        log("  EXPLORATORY MODE — numbers from this run are NOT citable.")
        log("  Mirror-deck / forced-heuristics-off / held-out-seed guards are DISABLED.")
        log("  Re-run without --exploratory (and a mirror deck) for a citable batch.")
        log(bar)
        # Default identity names so exploratory still keys cleanly, if unset.
        args.name_a = args.name_a or "Identity-A"
        args.name_b = args.name_b or "Identity-B"

    # forge-home + runner check
    args.forge_home = Path(args.forge_home).expanduser().resolve()
    if getattr(args, "from_checkout", False):
        if getattr(args, "build", None):
            print("run_batch: REFUSING: --build and --from-checkout name two ways to run a game: pass one.",
                  file=sys.stderr)
            sys.exit(2)
        runner = args.forge_home / "run-llm-headless.sh"
        if not runner.is_file():
            raise SystemExit("run-llm-headless.sh not found in --forge-home: %s"
                             % args.forge_home)
        args.game_build = None
    else:
        args.game_build = GameBuild(getattr(args, "build", None), args.forge_home)
        log("[build] games run from %s (overlay %s), Forge at %s"
            % (args.game_build.dir, args.game_build.overlay_sha, args.forge_home))

    # Guards 4-5: provenance env + drift refusal + cap derivation.
    finalize_provenance_and_cap(args, cited)

    # Guard 6: resolve the output dir (default runs/<ts>-<label>) and print it
    # first thing, before creating it or launching anything.
    if args.out:
        out_dir = Path(args.out).expanduser().resolve()
    else:
        ts = datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S")
        out_dir = REPO_ROOT / "runs" / ("%s-%s" % (ts, default_out_label(args)))
    log("[out] %s" % out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    # Guard 7: one directory, one condition. Refuse to resume into a dir whose
    # manifest (or, for a pre-manifest dir, whose game lines) records a
    # different condition; then record this invocation.
    condition = batch_condition(args, cited)
    try:
        manifest = load_manifest(out_dir)
        args.unstamped_lookahead = unstamped_lookahead(manifest)
        args.unstamped_plan_execute = unstamped_play_switch(manifest, "plan_execute", "PLAN_EXECUTE")
        args.unstamped_tier_fast_types = unstamped_play_switch(manifest, "tier_fast_types",
                                                               "TIER_FAST_TYPES")
        problem = check_resume_condition(out_dir, condition, cited)
    except ManifestError as e:
        problem = str(e)
    if problem:
        print("run_batch: REFUSING: " + problem, file=sys.stderr)
        sys.exit(2)
    write_manifest(out_dir, condition, seeds=list(args.seeds), pairs=args.pairs,
                   jobs=args.jobs, argv=sys.argv[1:])
    if args.game_build is not None:
        # Which build played, beside the games (puzzle_baselines.Build writes the same file for a puzzle run); written
        # only once the resume check has passed, so a refused run leaves another batch's directory as it was.
        (out_dir / "build.json").write_text(json.dumps(args.game_build.provenance()) + "\n")

    warn_parallel_jobs(args)

    swaps = [False, True] if args.pairs else [False]
    combos = [(seed, swap) for seed in args.seeds for swap in swaps]

    todo, skipped, foreign = plan_combos(out_dir, combos, resume_expectation(args))
    if skipped:
        log("Resuming: skipping %d/%d combos already complete: %s"
            % (len(skipped), len(combos),
               ", ".join("%d/swap%d" % (s, w) for s, w in skipped)))
    if foreign:
        log("[warn] %d combo(s) have a game line recorded under a DIFFERENT condition "
            "and will be replayed (aggregate.py keeps the two apart): %s"
            % (len(foreign), ", ".join("%d/swap%d" % (s, w) for s, w in foreign)))
    todo, held = hold_live(out_dir, todo)
    for seed, swap in todo:
        moved = set_aside_incomplete_match(out_dir, seed, swap, resume_expectation(args))
        if moved:
            log("[resume] seed=%d swap=%d: an interrupted match (game lines and no match line, or one counting other "
                "games); set aside %s and playing the match again" % (seed, swap, ", ".join(moved)))
        reason = dead_reason(out_dir, seed, swap, resume_expectation(args))
        moved = set_aside_dead_bridge(out_dir, seed, swap, resume_expectation(args))
        if moved:
            log("[%s] seed=%d swap=%d lost decisions to %s; set aside %s and playing it again"
                % (reason, seed, swap, DEAD_AS[reason], ", ".join(moved)))
        moved = set_aside_unfinished(out_dir, seed, swap)
        if moved:
            log("[resume] seed=%d swap=%d: an earlier attempt wrote no game line; set aside %s and playing it "
                "again" % (seed, swap, ", ".join(moved)))
    if not todo and not held:
        log("Nothing to do.")
        return 0, out_dir

    if todo:
        log("Running %d games (jobs=%d, out=%s, forge_home=%s)"
            % (len(todo), args.jobs, out_dir, args.forge_home))

    budget = block_budget(args)
    # A panel's budget covers every cell under its root, not one cell's directory.
    budget_root = getattr(args, "budget_root", None)
    spent = (lambda: spent_usd_tree(budget_root)) if budget_root else (lambda: spent_usd(out_dir))
    if budget is not None:
        log("[budget] %s may spend up to $%.2f (already $%.2f); a game is not started past that, "
            "so the overshoot is at most the %d %s in flight"
            % ("this panel" if budget_root else "this directory", budget, spent(), args.jobs,
               "matches (up to %d games each)" % MATCH_GAMES[args.match] if is_match(args) else "games"))
        stale = stale_price_line(args)
        if stale:
            log("[budget] " + stale)

    def over_budget(seed, swap):
        # Checked when a worker picks the game up, not when it is queued, and before every retry. A match must also
        # fit whole in what is left: up to three games at the measured cost per game started.
        if budget is not None and is_match(args):
            measured = spent_and_started_tree(budget_root) if budget_root else spent_and_started(out_dir)
            why = match_budget_refusal(budget, measured[0], measured[1], MATCH_GAMES[args.match])
            if why:
                log("[budget] match not started: seed=%d swap=%d (%s)" % (seed, swap, why))
                return True
            return False
        if budget is not None and spent() >= budget:
            log("[budget] not started: seed=%d swap=%d ($%.2f spent of $%.2f)" % (seed, swap, spent(), budget))
            return True
        return False

    def play(seed, swap):
        record_opening(getattr(args, "opening", None))
        return run_one(args, seed, swap, out_dir)

    def guarded(seed, swap):
        return play_with_retries(lambda: play(seed, swap), seed, swap, out_dir,
                                 max(0, getattr(args, "retries", 1)), lambda: over_budget(seed, swap))

    if args.jobs <= 1:
        results = [guarded(seed, swap) for seed, swap in todo]
    else:
        with ThreadPoolExecutor(max_workers=args.jobs) as pool:
            futs = [pool.submit(guarded, seed, swap) for seed, swap in todo]
            results = [fut.result() for fut in as_completed(futs)]

    ok = [r for r in results if r[2] == "ok"]
    unstarted = [r for r in results if r[2] == "budget"]
    bad = [r for r in results if r[2] not in ("ok", "budget")]
    log("")
    log("=== batch summary ===")
    log("completed: %d  skipped(resume): %d  problems: %d"
        % (len(ok), len(skipped), len(bad)))
    for seed, swap, status, code in sorted(bad):
        log("  seed=%d swap=%d status=%s exit=%d" % (seed, swap, status, code))
    if unstarted:
        log("not started (budget reached): %d; rerun with a larger --budget-usd to resume them" % len(unstarted))
    if held:
        log("held (may be live): %d: %s; rerun when those games have ended"
            % (len(held), " ".join("%d/swap%d" % (s_, w) for s_, w in held)))
    log("[cost] " + cost_report.fmt(cost_report.report_dir(str(out_dir), cost_report.load_prices())))
    crashed = out_dir / CRASHED_DIR
    if crashed.is_dir():
        log("[cost] crashed attempts (set aside, re-played): "
            + cost_report.fmt(cost_report.report_dir(str(crashed), cost_report.load_prices())))
    log("Aggregate with: python3 %s %s"
        % (Path(__file__).with_name("aggregate.py"), out_dir))
    return (1 if bad or held else 0), out_dir


# ----------------------------------------------------------- sanity arms

def sanity_arm_args(scored, arm, scored_out):
    """The namespace for one sanity arm of a scored block: identity A replaced, everything else
    (decks, seeds, opponent, cap, context flags) kept, so the arm differs only in who plays A."""
    a = copy.copy(scored)
    for k, v in sanity_arms.arm_overrides(arm).items():
        setattr(a, k, v)
    a.out = str(sanity_arms.arm_dir(scored_out, arm))
    a.checkpoint = None
    a.native_tools = native_tools_requested(a)
    a.loopback_env = None
    # No paid model plays identity A here (floor, random or the loopback stub), so the arm cannot
    # spend the budget; it still runs when the scored block used the budget up, which is exactly
    # when its check is needed. Identity B is the scored block's opponent, never a paid model in a
    # panel.
    a.budget_usd = None if not paid_identity(a, "b") else scored.budget_usd
    return a


def _spec_can_spend(prices, spec):
    """True when a model seat on `spec` can spend: an API spec priced above $0 at the bound a budget is checked at
    (cost_report.budget_prices: list or dearest endpoint, prompt or completion) or not priced, or a non-API model (a
    claude-cli: seat reports its own cost)."""
    if not cost_report.model_id(spec):
        return True
    p = cost_report.price_of(cost_report.budget_prices(prices), spec)
    return p is None or p.get("prompt", 0) > 0 or p.get("completion", 0) > 0


def paid_identity(a, ident):
    """True when seat `ident` ('a' to 'd') is a model seat that can spend (_spec_can_spend). A PvP block's
    sanity arms still spend on B, so they keep the budget."""
    if controller_of(a, ident) != "llm":
        return False
    prices = cost_report.load_prices()
    return any(_spec_can_spend(prices, getattr(a, "%s_%s" % (tier, ident), None)) for tier in ("smart", "fast"))


def block_budget(args):
    """The budget this block checks before each game: --budget-usd, or None when no seat can spend (an AI-vs-AI
    control, a floor or random block, the loopback fake model): such games are never stopped by the budget, as a free
    sanity arm's are not, and they do not re-read a panel's spend before every game."""
    budget = getattr(args, "budget_usd", None)
    if budget is not None and not any(paid_identity(args, i) for i in seat_ids(args)):
        log("[budget] no paid seat in this block: the budget is not checked here")
        return None
    return budget


def stale_price_line(a, prices=None, today=None):
    """The warning for this block's paid models whose price or budget bound was last checked too long ago
    (cost_report.stale_prices), or None: the budget trusts the price table, and a rise since it was checked is
    under-counted in silence."""
    prices = cost_report.load_prices() if prices is None else prices
    return cost_report.stale_warning(cost_report.stale_prices(
        prices, [cost_report.model_id(s) for s in paid_api_specs(a)], today=today))


def unpriced_api_specs(a):
    """The openrouter:/jev: specs of this block's model seats that have no price row: refused in every mode."""
    prices = cost_report.load_prices()
    return sorted({spec for ident in llm_seats(a)
                   for tier in ("smart", "fast") for spec in [getattr(a, "%s_%s" % (tier, ident), None)]
                   if cost_report.model_id(spec) and cost_report.price_of(prices, spec) is None})


def paid_api_specs(a):
    """The openrouter:/jev: specs of this block's model seats that can spend (_spec_can_spend): a block naming any
    needs --budget-usd. The loopback fake model is priced at $0; a claude-cli: seat is not an API spec (the
    operator's own subscription, a development lane)."""
    prices = cost_report.load_prices()
    return sorted({spec for ident in llm_seats(a)
                   for tier in ("smart", "fast") for spec in [getattr(a, "%s_%s" % (tier, ident), None)]
                   if cost_report.model_id(spec) and _spec_can_spend(prices, spec)})


def run_sanity_arms(scored, scored_out):
    """Play every sanity arm next to a finished scored block, then print the floor check."""
    rc = 0
    for arm in sanity_arms.ARMS:
        a = sanity_arm_args(scored, arm, scored_out)
        log("[sanity] arm %s -> %s" % (arm, a.out))
        server = None
        try:
            if a.fake_policy:
                # The request log lives outside the game directory, as in harness_acceptance.sh.
                server, port = sanity_arms.start_fake_server(
                    a.fake_policy, Path(a.out + ".server") / "fake_requests.jsonl")
                a.loopback_env = sanity_arms.loopback_env(port)
            rc = max(rc, run_block(a)[0])
        finally:
            if server is not None:
                sanity_arms.stop_fake_server(server)
    verdict = sanity_arms.check(scored_out, float(panel_anchor("random_max_margin_over_floor",
                                                                sanity_arms.DEFAULT_RANDOM_MARGIN,
                                                                getattr(scored, "panel_file", None))))
    sanity_arms.print_human(verdict)
    return max(rc, 1 if verdict["violations"] else 0)


# ----------------------------------------------------------------- panels

def panel_anchor(key, default, panel_file=None):
    try:
        doc = json.loads(Path(panel_file or PANEL_FILE).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return default
    return (doc.get("anchors") or {}).get(key, default)


def spent_usd_tree(root):
    """Estimated spend of every run directory under root (a panel's cells, controls and arms)."""
    root = Path(root)
    if not root.is_dir():
        return 0.0
    # A crashed/ directory is counted by spent_usd of the run directory that holds it, even when every
    # game file of that run directory was set aside.
    dirs = sorted({p.parent.parent if p.parent.name == CRASHED_DIR else p.parent for p in root.rglob("*.jsonl")})
    return sum(spent_usd(d) for d in dirs)


def spent_and_started_tree(root):
    """spent_and_started summed over every directory under root, as spent_usd_tree sums spend."""
    root = Path(root)
    dirs = sorted({p.parent.parent if p.parent.name == CRASHED_DIR else p.parent for p in root.rglob("*.jsonl")})
    parts = [spent_and_started(d) for d in dirs]
    return sum(p[0] for p in parts), sum(p[1] for p in parts)


def _panel_refuse(msg):
    """A panel that does not match its frozen definition: no mode bypasses this."""
    print("run_batch: REFUSING (--panel): " + msg, file=sys.stderr)
    sys.exit(2)


HELDOUT_LOCK = threading.Lock()


def heldout_gate(args, panel):
    """Whether this panel plays reserved seeds, behind the gate (EVAL-DESIGN.md §6.5): only the tracked STR-HELDOUT
    panel may, and only with --open-heldout. Refuses anything else; False for an ordinary panel."""
    reserved, flag = panel_score.reserved_seeds(panel), getattr(args, "open_heldout", False)
    exam = panel_score.HELDOUT_PANEL_FILE
    if not reserved:
        if flag:
            _panel_refuse("--open-heldout opens %s only; %s plays no reserved seed" % (exam.name, args.panel_file))
        return False
    if _read_bytes(args.panel_file) != _read_bytes(exam):
        _panel_refuse("%s plays seeds of a reserved block (%s): %s. Of all panels files only eval/suites/%s may"
                      % (args.panel_file, seed_policy.DOC_POINTER, reserved[:10], exam.name))
    if not flag:
        _panel_refuse("%s plays the certification-holdout seeds %s, the final exam (%s): each opening, a sanity arm's "
                      "too, spends them, and a pilot tuned on what it saw there has no held-out score left. To open "
                      "them pass --open-heldout; the launch is logged in eval/suites/%s"
                      % (exam.name, panel["seeds"], seed_policy.DOC_POINTER, panel_score.OPENINGS_LOG.name))
    return True


def opening_record(args, seeds, root):
    """One line of the openings log. The pilot is named as panel_score.py names it, so the report finds its lines."""
    seat = {"controller_a": controller_of(args, "a"), "smart_a": args.smart_a, "fast_a": args.fast_a}
    return {"date": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "pilot": panel_score.rating.player(seat, "a"), "git_head": _engine_sha(REPO_ROOT),
            "seeds": list(seeds), "out": str(root)}


def write_opening(rec):
    with open(panel_score.OPENINGS_LOG, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec) + "\n")


def record_opening(opening):
    """Log a held-out launch when its first game starts: once for all its cells and arms (they share `opening`), before
    the game, so a log that cannot be written stops it. A launch that starts no game (a refused build, a spent budget)
    showed nobody the seeds and logs nothing."""
    if opening is None:
        return
    with HELDOUT_LOCK:
        if not opening["logged"]:
            write_opening(opening["record"])
            opening["logged"] = True


def announce_opening(rec):
    try:
        log_ = panel_score.read_openings()
    except panel_score.PanelError as e:
        _panel_refuse(str(e))
    mine = sum(1 for o in log_ if o.get("pilot") == rec["pilot"])
    log("[heldout] OPENING THE FINAL EXAM for %s; earlier openings: %d by this pilot, %d by other pilots. This launch "
        "is logged in %s when its first game starts: commit that line."
        % (rec["pilot"], mine, len(log_) - mine, panel_score.OPENINGS_LOG))


def plan_panel(args):
    """[(kind, cell id, namespace)] for every block a panel launch plays, in order, or a refusal.
    kind is 'pilot' or 'control'. Pure: nothing is launched or created."""
    try:
        panel, pool, doc = panel_score.load_panel(args.panel_file, args.panel)
    except panel_score.PanelError as e:
        _panel_refuse(str(e))
    heldout = heldout_gate(args, panel)
    for flag in ("deck", "deck_a", "deck_b", "controller_b", "smart_b", "fast_b"):
        if getattr(args, flag, None):
            _panel_refuse("--panel fixes the decks and identity B; do not pass --%s" % flag.replace("_", "-"))
    drift = []
    for d in pool.values():
        actual = _deck_sha(REPO_ROOT / d["path"])
        if actual != d["sha12"]:
            drift.append("%s (file %s, pinned %s)" % (d["name"], actual, d["sha12"]))
    if drift:
        _panel_refuse("deck file(s) changed since %s was frozen: %s. A new deck pool is a new panels "
                "version." % (args.panel_file, ", ".join(drift)))
    if (args.controller_a or "llm") == "llm":
        # The pilot condition the panels file pins (review E2): the flags must produce exactly it.
        want = (doc.get("pilot_condition") or {}).get("fields") or {}
        r = copy.copy(args)
        r.native_tools, r.answer_tool = native_tools_requested(r), answer_tool_requested(r)
        r.one_tier = not getattr(r, "two_tier", False)
        expect = resume_expectation(r)
        off = ["%s=%s" % (f, json.dumps(v)) for f, v in want.items()
               if [x for x in expect.get(f, [v]) if x is not ABSENT] != [v]]
        if off:
            _panel_refuse("the pilot plays under the panel's pilot_condition (%s); these flags do not give %s"
                          % (args.panel_file, ", ".join(off)))
    if getattr(args, "exploratory", False):
        # The panel's smoke test (acceptance's scoring stage): allowed, never a score (audit 11 item 6).
        print("run_batch: --panel --exploratory is a smoke test: its games are stamped discipline=exploratory and "
              "panel_score.py scores them EXPLORATORY, never VALID", file=sys.stderr)
    published = panel_score.parse_seed_spec(panel["seeds"])
    seeds = args.seeds if args.seeds is not None else published
    stray = sorted(set(seeds) - set(published))
    if stray:
        _panel_refuse("--seeds must be a subset of the panel's published seeds %s (every pilot plays the "
                "same list, so deltas stay seed-paired); not in it: %s" % (panel["seeds"], stray[:10]))
    cells = panel["cells"]
    if args.panel_cells:
        wanted = [c.strip() for c in args.panel_cells.split(",") if c.strip()]
        unknown = sorted(set(wanted) - {c["id"] for c in cells})
        if unknown:
            _panel_refuse("unknown --panel-cells: %s" % ", ".join(unknown))
        cells = [c for c in cells if c["id"] in wanted]
    control = panel.get("control") if not getattr(args, "no_control", False) else None
    if control:
        cseeds = panel_score.parse_seed_spec(control["seeds"])
        # The control plays the same seeds as the pilot and more: a prefix of its list, four times
        # as long as the pilot's block (it is free, and its variance enters every margin).
        n = min(len(cseeds), 4 * len(seeds)) if args.seeds is not None else len(cseeds)
        cseeds = cseeds[:n]
    root = Path(args.out).expanduser().resolve() if args.out else (
        REPO_ROOT / "runs" / ("%s-panel-%s-%s" % (datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S"),
                                                   args.panel, default_out_label(args))))
    opening = {"record": opening_record(args, seeds, root), "logged": False} if heldout else None
    plan = []
    for c in cells:
        a = copy.copy(args)
        a.deck = None
        a.deck_a = str((REPO_ROOT / pool[c["deck_a"]]["path"]).resolve())
        a.deck_b = str((REPO_ROOT / pool[c["deck_b"]]["path"]).resolve())
        a.controller_b = panel.get("opponent", "ai")
        a.smart_b = a.fast_b = None
        a.seeds = list(seeds)
        a.pairs = bool(panel.get("pairs", True))
        a.out = str(root / c["id"])
        a.budget_root = str(root)
        a.opening = opening         # one object for every cell, control and sanity arm: record_opening logs it once
        a.cross_pin = ((pool[c["deck_a"]]["sha12"], pool[c["deck_b"]]["sha12"])
                       if c["deck_a"] != c["deck_b"] else None)
        plan.append(("pilot", c["id"], a))
        if control:
            k = copy.copy(a)
            k.controller_a = control.get("controller_a", "ai")
            k.controller_b = control.get("controller_b", "ai")
            k.smart_a = k.fast_a = None
            k.checkpoint = None
            k.seeds = list(cseeds)
            k.out = str(root / (c["id"] + panel_score.CONTROL_SUFFIX))
            plan.append(("control", c["id"], k))
    return root, plan


def run_panel(args):
    root, plan = plan_panel(args)
    log("[panel] %s: %d block(s) under %s, budget $%.2f for the whole panel"
        % (args.panel, len(plan), root, args.budget_usd))
    if plan and plan[0][2].opening:
        announce_opening(plan[0][2].opening["record"])
    rc = 0
    for kind, cid, a in plan:
        log("[panel] %s %s -> %s" % (kind, cid, a.out))
        code, out_dir = run_block(a)
        rc = max(rc, code)
        if kind == "pilot" and args.sanity_arms:
            rc = max(rc, run_sanity_arms(a, out_dir))
    log("[cost] panel total $%.2f" % spent_usd_tree(root))
    log("Score with: python3 %s %s --panel %s%s" % (
        Path(__file__).with_name("panel_score.py"), root, args.panel,
        "" if Path(args.panel_file) == PANEL_FILE else " --panel-file %s" % args.panel_file))
    return rc


if __name__ == "__main__":
    sys.exit(main())
