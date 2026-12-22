#!/usr/bin/env python3
"""Tests for run_batch.py's provenance, condition and resume logic.

Run: python3 eval/tests/test_run_batch.py

Covers the checkpoint-identity hash, the cited seed guard, the context
profile / memory-tools condition flags, the batch manifest, and
condition-aware resume. Nothing here launches a JVM or contacts a model.
"""

import argparse
import contextlib
import datetime
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import unittest
from contextlib import redirect_stderr
from pathlib import Path
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import run_batch  # noqa: E402

RUN_BATCH = evalpath.EVAL / "run_batch.py"


def make_args(**kw):
    """An argparse namespace with every attribute the pure helpers read."""
    base = dict(seeds=[7100], pairs=True, exploratory=True, jobs=1, out=None,
                forge_home="/nonexistent", cap_minutes=15.0,
                deck=None, deck_a="/tmp/deck.txt", deck_b="/tmp/deck.txt",
                name_a="Identity-A", name_b="Identity-B",
                smart_a="haiku", smart_b=None, fast_a="haiku", fast_b=None,
                controller_a="llm", controller_b="random",
                plan_a=None, plan_b=None, checkpoint=None,
                env=None, context_profile=None, memory_tools=False,
                forced_env={"ENGINE_SHA": "e" * 12, "OVERLAY_SHA": "o" * 12,
                            "DECK_SHA": "d" * 12, "CHECKPOINT_SHA": "unknown",
                            "RUN_DISCIPLINE": "exploratory", "SEED_BANK": "stage3-holdout"})
    base.update(kw)
    return argparse.Namespace(**base)


def game_line(seed, swap, **kw):
    g = {"t": "game", "seed": seed, "swap": swap, "winner": "A",
         "deck_a": "Identity-A", "deck_b": "Identity-B",
         "controller_a": "llm", "controller_b": "random",
         "smart_a": "haiku", "smart_b": None, "fast_a": "haiku", "fast_b": None,
         "context_profile": run_batch.DEFAULT_CONTEXT_PROFILE}
    g.update(kw)
    if g["context_profile"] is None:  # a pre-profile line
        del g["context_profile"]
    return g


def write_game(d, name, *lines):
    with open(Path(d) / name, "w", encoding="utf-8") as f:
        for ln in lines:
            f.write(json.dumps(ln) + "\n")


def match_line(seed, swap, winners=("A", "A"), **kw):
    """The {"t":"match"} line the JVM writes after a best-of-three match's last game (MatchMemory.matchLine)."""
    m = {"t": "match", "match": "bo3", "match_id": "%d-%d" % (seed, 1 if swap else 0), "seed": seed, "swap": swap,
         "games": len(winners), "game_winners": list(winners), "wins_a": list(winners).count("A"),
         "wins_b": list(winners).count("B"), "capped": False, "sideboarded_a": [0] * len(winners),
         "sideboarded_b": [0] * len(winners), "deck_a": "Identity-A", "deck_b": "Identity-B",
         "controller_a": "llm", "controller_b": "random",
         "context_profile": run_batch.DEFAULT_CONTEXT_PROFILE}
    m["winner"] = "A" if m["wins_a"] >= 2 else "B" if m["wins_b"] >= 2 else None
    m.update(kw)
    return m


def match_games(seed, swap, winners=("A", "A"), **kw):
    """The game lines of one best-of-three match, each with its match fields."""
    return [game_line(seed, swap, winner=w, match="bo3", match_id="%d-%d" % (seed, 1 if swap else 0), game_no=i + 1,
                      **kw) for i, w in enumerate(winners)]


class TestMatch(unittest.TestCase):
    """--match bo3 (a best-of-three match per seed and seating, MATCH=bo3) is a condition: set only by the flag,
    recorded in the manifest, never resumed into a single-game directory, complete only with its match line."""

    def side_deck(self, d, side=True):
        p = Path(d) / ("side.txt" if side else "plain.txt")
        p.write_text("20 Mountain\n40 Lightning Bolt\n" + ("\nSideboard\n3 Pyroblast\n" if side else ""))
        return str(p)

    def test_only_the_flag_sets_it_with_a_match_cap_three_times_the_game_cap(self):
        with mock.patch.dict(os.environ, {"MATCH": "bo3", "MATCH_CAP_MS": "5"}, clear=False), \
                tempfile.TemporaryDirectory() as d:
            single = run_batch.build_env(make_args(), 7100, False, Path(d))
            self.assertNotIn("MATCH", single)
            self.assertNotIn("MATCH_CAP_MS", single)
            bo3 = run_batch.build_env(make_args(match="bo3"), 7100, False, Path(d))
            self.assertEqual(bo3["MATCH"], "bo3")
            self.assertEqual(bo3["MATCH_CAP_MS"], str(3 * 15 * 60_000))
        self.assertEqual(run_batch.backstop_s(run_batch.process_cap_minutes(make_args(match="bo3"))),
                         3 * 15 * 60 + run_batch.GRACE_S + run_batch.STARTUP_SHUTDOWN_S)
        self.assertEqual(run_batch.process_cap_minutes(make_args()), 15.0)
        for key in ("MATCH", "MATCH_CAP_MS"):
            p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                                "--env", key + "=bo3", "--forge-home", "/nonexistent"], capture_output=True, text=True)
            self.assertNotEqual(p.returncode, 0)
            self.assertIn("--env %s is not allowed in any mode" % key, p.stderr)
            self.assertIn("--match", p.stderr)

    def test_the_manifest_keeps_matches_and_single_games_apart(self):
        base = run_batch.batch_condition(make_args(), cited=False)
        bo3 = run_batch.batch_condition(make_args(match="bo3"), cited=False)
        self.assertEqual(base["match"], "single")
        self.assertEqual(run_batch.condition_diff(base, bo3), [("match", "single", "bo3")])
        old = dict(base); del old["match"]                       # a manifest from before the flag: single games
        self.assertEqual(run_batch.condition_diff(old, base), [])
        with tempfile.TemporaryDirectory() as d, mock.patch.object(run_batch, "log"):
            run_batch.write_manifest(Path(d), old, [7100], True, 1)
            self.assertIn("match", run_batch.check_resume_condition(Path(d), bo3, cited=False) or "")
            self.assertIsNone(run_batch.check_resume_condition(Path(d), base, cited=False))

    def test_a_match_is_complete_only_with_its_match_line(self):
        on = run_batch.resume_expectation(make_args(match="bo3"))
        off = run_batch.resume_expectation(make_args())
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7100-a.jsonl", *match_games(7100, False, ("A", "B")))       # cut after game 2
            self.assertEqual(run_batch.combo_status(d, 7100, False, on), "incomplete")
            self.assertEqual(run_batch.plan_combos(d, [(7100, False)], on)[0], [(7100, False)])
            # A single-game batch never reads a match game as its own.
            self.assertEqual(run_batch.combo_status(d, 7100, False, off), "foreign")
            with mock.patch.object(run_batch, "log"):
                moved = run_batch.set_aside_incomplete_match(d, 7100, False, on)
            self.assertEqual(moved, ["incomplete-swap0-game-7100-a.jsonl"])
            self.assertEqual(run_batch.combo_status(d, 7100, False, on), "missing")
            write_game(d, "game-7100-b.jsonl", *match_games(7100, False, ("A", "B", "A")),
                       match_line(7100, False, ("A", "B", "A")))
            self.assertEqual(run_batch.combo_status(d, 7100, False, on), "ok")
            self.assertEqual(run_batch.combo_status(d, 7100, False, off), "foreign")
            # A single game is never a match's.
            write_game(d, "game-7101-a.jsonl", game_line(7101, False))
            self.assertEqual(run_batch.combo_status(d, 7101, False, on), "foreign")
            self.assertEqual(run_batch.combo_status(d, 7101, False, off), "ok")

    def test_a_match_whose_game_lines_fall_short_of_its_match_line_is_incomplete(self):
        # The match line says three games; the file holds two game lines (a cut write): set aside and replayed.
        on = run_batch.resume_expectation(make_args(match="bo3"))
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7100-a.jsonl", *match_games(7100, False, ("A", "B")),
                       match_line(7100, False, ("A", "B", "A")))
            self.assertEqual(run_batch.combo_status(d, 7100, False, on), "incomplete")
            with mock.patch.object(run_batch, "log"):
                moved = run_batch.set_aside_incomplete_match(d, 7100, False, on)
            self.assertEqual(moved, ["incomplete-swap0-game-7100-a.jsonl"])
            self.assertEqual(run_batch.combo_status(d, 7100, False, on), "missing")

    def test_the_refusals(self):
        with tempfile.TemporaryDirectory() as d:
            side, plain = self.side_deck(d), self.side_deck(d, side=False)
            self.assertIsNone(run_batch.match_refusal(make_args(match="bo3", deck_a=side, deck_b=plain)))
            self.assertIsNone(run_batch.match_refusal(make_args(deck_a=plain, deck_b=plain)))
            why = run_batch.match_refusal(make_args(match="bo3", exploratory=False, deck_a=side, deck_b=side))
            self.assertIn("--exploratory", why)
            self.assertIn("no frozen panel", why)
            self.assertIn("--players 2", run_batch.match_refusal(make_args(match="bo3", deck_a=side, players=3)))
            why = run_batch.match_refusal(make_args(match="bo3", deck_a=plain, deck_b=side))
            self.assertIn("no sideboard", why)
            self.assertIn("plain.txt", why)
            # Seat B is random: its deck needs none; a model seat B does.
            self.assertIn("seat B", run_batch.match_refusal(make_args(match="bo3", deck_a=side, deck_b=plain,
                                                                      controller_b="llm", smart_b="haiku",
                                                                      fast_b="haiku")))
            self.assertIn("panel", run_batch.match_refusal(make_args(match="bo3", deck_a=side, panel="mirror")))
            # A blank line after the first card starts the sideboard, as LlmSpikeGui.deckEntries reads it.
            blank = Path(d) / "blank.txt"
            blank.write_text("# c\n\n20 Mountain\n40 Lightning Bolt\n\n3 Pyroblast\n")
            self.assertIsNone(run_batch.match_refusal(make_args(match="bo3", deck_a=str(blank))))
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--match", "bo3", "--controller-a",
                            "random", "--controller-b", "random", "--forge-home", "/nonexistent"],
                           capture_output=True, text=True)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--match bo3", p.stderr)

    def test_a_deck_whose_sideboard_marker_is_followed_by_nothing_is_refused(self):
        with tempfile.TemporaryDirectory() as d:
            empty = Path(d) / "empty-side.txt"
            empty.write_text("20 Mountain\n40 Lightning Bolt\n\nSideboard\n")
            why = run_batch.match_refusal(make_args(match="bo3", deck_a=str(empty)))
            self.assertIn("no sideboard", why or "")
            self.assertIn("empty-side.txt", why or "")

    def test_resume_sets_an_incomplete_match_aside_and_plays_it_again_through_the_block(self):
        # End to end through run_block with the JVM stubbed (run_one), as TestUnfinishedSetAside._block does.
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            (tmp / "forge").mkdir()
            (tmp / "forge" / "run-llm-headless.sh").write_text("#!/bin/sh\n")
            out = tmp / "out"
            out.mkdir()
            argv = ["--seeds", "7100", "--exploratory", "--controller-a", "random", "--controller-b", "ai",
                    "--match", "bo3", "--forge-home", str(tmp / "forge"), "--out", str(out), "--from-checkout"]
            args = run_batch.build_parser().parse_args(argv)
            args.one_tier = not args.two_tier          # as run_block sets it before reading the directory
            expect = run_batch.resume_expectation(args)

            def fit(rec):
                # The line as this block records it: each field its expectation names takes an allowed value.
                for f, allowed in expect.items():
                    if not run_batch.game_line_matches({f: rec[f]} if f in rec else {}, {f: allowed}):
                        if run_batch.ABSENT in allowed:
                            rec.pop(f, None)
                        else:
                            rec[f] = next(v for v in allowed if v is not run_batch.ABSENT)
                return rec

            def match_file(name, winners, line):
                rows = [fit(g) for g in match_games(7100, False, winners)]
                write_game(out, name, *(rows + ([fit(match_line(7100, False, winners))] if line else [])))

            # A cut match: two game lines under a match line that says three (L1), and its log.
            match_file("game-7100-500.jsonl", ("A", "B", "A"), True)
            with open(out / "game-7100-500.jsonl") as f:
                kept = [r for r in f.read().splitlines() if '"game_no": 3' not in r]
            (out / "game-7100-500.jsonl").write_text("\n".join(kept) + "\n")
            (out / "game-7100-0.log").write_text("boot\n[EVAL] jsonl game-7100-500.jsonl\n")
            self.assertEqual(run_batch.combo_status(out, 7100, False, expect), "incomplete")
            old = time.time() - run_batch.LIVE_WRITE_S - 60
            for p in out.iterdir():
                os.utime(p, (old, old))
            played = []

            def play(a, seed, swap, out_dir):
                played.append((seed, swap))
                match_file("game-7100-900.jsonl", ("A", "A"), True)
                return seed, swap, "ok", 0

            def finalize(a, cited):
                a.forced_env = make_args().forced_env
            with mock.patch.object(run_batch, "finalize_provenance_and_cap", side_effect=finalize), \
                    mock.patch.object(run_batch, "run_one", side_effect=play), \
                    mock.patch.object(run_batch, "log") as logged:
                code, _ = run_batch.run_block(args)
            text = "\n".join(str(c.args[0]) for c in logged.call_args_list if c.args)
            self.assertEqual((code, played), (0, [(7100, False)]), text[-1500:])
            self.assertIn("[resume] seed=7100 swap=0", text, text[-1200:])
            self.assertTrue((out / "crashed" / "incomplete-swap0-game-7100-500.jsonl").is_file())
            self.assertFalse((out / "game-7100-500.jsonl").exists())
            self.assertEqual(run_batch.combo_status(out, 7100, False, expect), "ok")

    def test_the_run_reports_an_interrupted_match(self):
        on = make_args(match="bo3")
        with tempfile.TemporaryDirectory() as d, mock.patch.object(run_batch, "log"), \
                mock.patch.object(run_batch.subprocess, "run") as run:
            run.return_value = mock.Mock(returncode=0)
            write_game(d, "game-7100-a.jsonl", *match_games(7100, False, ("A",)))
            self.assertEqual(run_batch.run_one(on, 7100, False, Path(d))[2], "incomplete-match")
            self.assertEqual(run.call_args.kwargs["timeout"], run_batch.backstop_s(45.0))


class TestForgeHome(unittest.TestCase):
    def test_the_forge_checkout_comes_from_forge_home_as_the_launchers_take_it(self):
        # CLAUDE.md's paid-game command passes no --forge-home: the default must follow $FORGE_HOME (a checkout at
        # /root/forge was refused as "run-llm-headless.sh not found" under ~/code/forge).
        with tempfile.TemporaryDirectory() as d, mock.patch.dict(os.environ, {"FORGE_HOME": d}):
            (Path(d) / "forge-gui/res/puzzle").mkdir(parents=True)
            self.assertEqual(run_batch.build_parser().parse_args([]).forge_home, d)
        # pr-review of #328: a FORGE_HOME that is set but no checkout (a typo) is taken as given, so the run refuses
        # it ("run-llm-headless.sh not found") rather than playing on another checkout's installed overlay.
        with mock.patch.dict(os.environ, {"FORGE_HOME": "/nonexistent/typo-forge"}):
            self.assertEqual(str(run_batch.build_parser().parse_args([]).forge_home), "/nonexistent/typo-forge")


class TestOverlayIdentity(unittest.TestCase):
    """OVERLAY_SHA and the drift refusal covered only LlmSpikeGui/LlmSpikeHeadless (2026-10-16 review H3):
    a stale AnswerTool or engine patch was invisible. Every overlay source counts now, and an engine patch
    (engine-patches/) counts as the file it makes, so the hash is the one the whole-file copies had."""

    def test_an_installed_copy_hashes_like_the_checkout_and_drift_names_any_stale_file(self):
        import shutil
        import engine_patches
        forge = engine_patches.forge_home()
        if forge is None:
            self.skipTest("no Forge checkout: the engine patches cannot be applied")
        with tempfile.TemporaryDirectory() as home, mock.patch.dict(os.environ, {"FORGE_HOME": str(forge)}):
            shutil.copytree(run_batch.REPO_ROOT / "forge-overlay", home, dirs_exist_ok=True)
            os.symlink(forge / ".git", Path(home, ".git"))  # as the acceptance stand-in home does
            engine_patches.materialize(home, forge)
            self.assertEqual(run_batch._overlay_sha(home),
                             run_batch.benchmark_version.overlay_sha_of_checkout(run_batch.REPO_ROOT))
            self.assertNotEqual(run_batch._overlay_sha(home), "unknown")
            self.assertEqual(run_batch._spike_drift(home), [])
            patch = "forge-game/src/main/java/forge/game/player/Player.java"
            self.assertIn(patch, run_batch.benchmark_version.overlay_files())
            Path(home, patch).write_text("// stale\n")
            self.assertEqual(run_batch._spike_drift(home), [patch])
            self.assertNotEqual(run_batch._overlay_sha(home),
                                run_batch.benchmark_version.overlay_sha_of_checkout(run_batch.REPO_ROOT))
            os.remove(Path(home, patch))  # an engine patch never installed is drift too
            self.assertEqual(run_batch._spike_drift(home), [patch])


class TestGameBuild(unittest.TestCase):
    """A game runs from an isolated build (an acceptance OUT's classes and classpath), never from a build of another
    overlay than the worktree's, with the launcher's JVM flags, and is counted only when its class-load log shows the
    harness loaded from that build."""

    SHA = "abc123def456"

    def make(self, tmp, sha=SHA):
        """(build dir, Forge dir, a stub java) under tmp. The stub records its arguments and working directory, writes
        the class-load line STUB_LOADED names and the game line, as a game JVM would."""
        tmp = Path(tmp)
        build, forge, jdk = tmp / "build", tmp / "forge", tmp / "jdk"
        (build / "classes/forge/spike").mkdir(parents=True)
        (build / "classes/forge/spike/LlmSpikeHeadless.class").write_text("")
        (build / "classpath.txt").write_text("/m2/a.jar:/m2/b.jar\n")
        if sha:
            (build / "overlay-sha.txt").write_text(sha + "\n")
        (forge / "forge-gui-desktop").mkdir(parents=True)
        (jdk / "bin").mkdir(parents=True)
        java = jdk / "bin" / "java"
        java.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$EVAL_OUT/argv"; pwd > "$EVAL_OUT/cwd"\n'
                        'for a in "$@"; do case "$a" in -Xlog:class+load=info:file=*) f="${a#*file=}";; esac; done\n'
                        'echo "[0.1s][info][class,load] forge.spike.LlmSpikeGui source: file:$STUB_LOADED/" > "$f"\n'
                        '[ -z "$STUB_EXTRA" ] || echo "$STUB_EXTRA" >> "$f"\n'
                        'printf \'{"t":"game","seed":%s,"swap":false,"winner":"A"}\\n\' "$GAME_SEED" '
                        '> "$EVAL_OUT/game-$GAME_SEED-1.jsonl"\n')
        java.chmod(0o755)
        return build, forge, jdk

    def env(self, jdk, loaded):
        return {"LAUNCH_JDK_DIRS": "", "JAVA_HOME": str(jdk), "STUB_LOADED": str(loaded)}

    def test_a_build_of_another_overlay_is_refused_and_there_is_no_override(self):
        with tempfile.TemporaryDirectory() as tmp:
            for sha in ("000000000000", None):
                build, forge, _ = self.make(tmp + "/" + str(sha), sha)
                with mock.patch("puzzle_baselines.checkout_overlay_sha", return_value=self.SHA), \
                        self.assertRaises(SystemExit) as e:
                    run_batch.GameBuild(build, forge)
                self.assertIn("REFUSING", str(e.exception))
                self.assertIn(self.SHA, str(e.exception))
            build, forge, _ = self.make(tmp + "/unknown")
            with mock.patch("puzzle_baselines.checkout_overlay_sha", return_value="unknown"), \
                    self.assertRaises(SystemExit) as e:
                run_batch.GameBuild(build, forge)                   # unknown never matches anything
            self.assertIn("REFUSING", str(e.exception))
            with mock.patch("puzzle_baselines.checkout_overlay_sha", return_value=self.SHA), \
                    self.assertRaises(SystemExit) as e:
                run_batch.GameBuild(Path(tmp) / "none", forge)
            self.assertIn("no compiled harness", str(e.exception))

    def test_a_forge_home_other_than_the_checkout_the_build_was_compiled_against_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            build, forge, _ = self.make(tmp)
            other = Path(tmp) / "other-forge"
            (other / "forge-gui-desktop").mkdir(parents=True)
            link = Path(tmp) / "forge-link"
            link.symlink_to(forge)
            with mock.patch("puzzle_baselines.checkout_overlay_sha", return_value=self.SHA):
                run_batch.GameBuild(build, other)                   # a build from before forge-home.txt: no check
                (build / "forge-home.txt").write_text("%s\n%s\n" % (forge.resolve(), "f" * 40))
                run_batch.GameBuild(build, forge)
                run_batch.GameBuild(build, link)                    # the same checkout by another name
                with self.assertRaises(SystemExit) as e:
                    run_batch.GameBuild(build, other)
            self.assertIn("REFUSING", str(e.exception))
            self.assertIn(str(forge.resolve()), str(e.exception))

    def test_a_game_runs_from_the_build_with_the_launchers_flags_and_the_build_is_stamped(self):
        with tempfile.TemporaryDirectory() as tmp:
            build, forge, jdk = self.make(tmp)
            out = Path(tmp) / "out"
            out.mkdir()
            with mock.patch("puzzle_baselines.checkout_overlay_sha", return_value=self.SHA):
                gb = run_batch.GameBuild(build, forge)
                args = make_args(game_build=gb, forge_home=str(forge), controller_a="random", smart_a=None,
                                 fast_a=None, pairs=False)
                # combo_status (the game line's condition) is tested on its own; here the line only has to exist.
                with mock.patch.dict(os.environ, self.env(jdk, build.resolve() / "classes")), \
                        mock.patch.object(run_batch, "combo_status", return_value="ok"), \
                        mock.patch.object(run_batch, "log"):
                    self.assertEqual(run_batch.run_one(args, 7100, False, out)[2], "ok")
                argv = (out / "argv").read_text().split("\n")
                self.assertEqual(argv[:len(run_batch.LAUNCHER_JVM_FLAGS)], list(run_batch.LAUNCHER_JVM_FLAGS))
                self.assertIn("%s:/m2/a.jar:/m2/b.jar" % (build.resolve() / "classes"), argv)
                self.assertEqual(argv[-2], "forge.spike.LlmSpikeHeadless")
                self.assertEqual((out / "cwd").read_text().strip(), str(forge / "forge-gui-desktop"))
                # The provenance stamp is the build's hash, and the installed overlay is not checked for drift.
                a = make_args(game_build=gb, forge_home=str(forge), name_a=None, name_b=None, seeds=[7100],
                              cap_minutes=15.0, checkpoint=None)
                with mock.patch.object(run_batch, "_spike_drift", return_value=[]) as drift, \
                        mock.patch.object(run_batch, "log"):
                    run_batch.finalize_provenance_and_cap(a, False)
                self.assertEqual(a.forced_env["OVERLAY_SHA"], self.SHA)
                drift.assert_called_once_with(a.forge_home, java=False)

    def test_card_scripts_in_the_checkout_are_checked_for_drift_from_a_build_too(self):
        """A build's classes come from the worktree, but the card scripts an engine patch makes are read from the
        checkout's res/: a stale one refuses a cited run and warns in an exploratory one, as the drift check does."""
        card = "forge-gui/res/cardsfolder/d/disciple_of_perdition.txt"
        java = "forge-game/src/main/java/forge/game/player/Player.java"
        with tempfile.TemporaryDirectory() as home:
            Path(home, card).parent.mkdir(parents=True)
            Path(home, card).write_text("stale\n")
            srcs = {card: b"new\n", java: b"also stale\n"}
            with mock.patch.object(run_batch.benchmark_version, "checkout_sources", return_value=srcs):
                self.assertEqual(run_batch._spike_drift(home, java=False), [card])
                self.assertEqual(sorted(run_batch._spike_drift(home)), sorted([card, java]))
        with tempfile.TemporaryDirectory() as tmp:
            build, forge, _ = self.make(tmp)
            with mock.patch("puzzle_baselines.checkout_overlay_sha", return_value=self.SHA):
                gb = run_batch.GameBuild(build, forge)
            a = make_args(game_build=gb, forge_home=str(forge), name_a=None, name_b=None, seeds=[7100],
                          cap_minutes=15.0, checkpoint=None)
            with mock.patch.object(run_batch, "_spike_drift", return_value=[card]), \
                    mock.patch.object(run_batch, "log") as log:
                run_batch.finalize_provenance_and_cap(a, False)
                self.assertIn(card, " ".join(str(c) for c in log.call_args_list))
                err = io.StringIO()
                with redirect_stderr(err), self.assertRaises(SystemExit):
                    run_batch.finalize_provenance_and_cap(a, True)
            self.assertIn(card, err.getvalue())
            # The build-mode refusal says what drifted and the exact command: the card scripts are read from the
            # checkout at run time while the compiled classes come from the build.
            msg = " ".join(err.getvalue().split())
            self.assertIn("card script(s) differ", msg)
            self.assertIn("read from the Forge checkout at run time", msg)
            self.assertIn("the compiled classes come from the build", msg)
            self.assertIn("FORGE_HOME=%s bash install.sh" % forge, msg)

    def test_a_game_that_did_not_load_the_build_or_whose_build_changed_is_set_aside(self):
        engine = "[0.2s][info][class,load] forge.game.Game source: file:%s/forge-game/target/classes/"
        with tempfile.TemporaryDirectory() as tmp:
            build, forge, jdk = self.make(tmp)
            out = Path(tmp) / "out"
            out.mkdir()
            with mock.patch("puzzle_baselines.checkout_overlay_sha", return_value=self.SHA):
                gb = run_batch.GameBuild(build, forge)
            args = make_args(game_build=gb, forge_home=str(forge), controller_a="random", smart_a=None, fast_a=None,
                             pairs=False)
            # The harness from the checkout's target/classes; then the harness from the build but one engine class from
            # the checkout: neither game is this build's, and neither is left where a reader would count it.
            for seed, loaded, extra in ((7100, forge / "forge-gui-desktop/target/classes", ""),
                                        (7102, build.resolve() / "classes", engine % forge.resolve())):
                env = dict(self.env(jdk, loaded), STUB_EXTRA=extra)
                with mock.patch.dict(os.environ, env), mock.patch.object(run_batch, "log"):
                    self.assertEqual(run_batch.run_one(args, seed, False, out)[2], "build-not-loaded")
                self.assertEqual(list(out.glob("game-%d-*.jsonl" % seed)), [], seed)
                self.assertTrue(list((out / run_batch.CRASHED_DIR).glob("unbuilt-swap0-game-%d-*.jsonl" % seed)))
                self.assertNotEqual(run_batch.combo_status(out, seed, False, run_batch.resume_expectation(args)), "ok")
            with mock.patch.dict(os.environ, self.env(jdk, build.resolve() / "classes")), \
                    mock.patch.object(run_batch, "log"):
                (build / "overlay-sha.txt").write_text("fedcba987654\n")         # compiled again meanwhile
                self.assertEqual(run_batch.run_one(args, 7101, False, out)[2], "build-changed")
            self.assertFalse((out / "game-7101-1.jsonl").exists())

    def test_the_class_load_log_is_read_by_source(self):
        b, f = Path("/o/acc"), Path("/root/forge")
        log = "\n".join([
            "[0.1s][info][class,load] java.lang.Object source: shared objects file",
            "[0.2s][info][class,load] forge.spike.LlmSpikeGui source: file:/o/acc/classes/",
            "[0.2s][info][class,load] forge.game.Game source: file:/o/acc/engine-classes/forge-game/",
            "[0.3s][info][class,load] forge.ai.AiPlayDecision source: file:/root/forge/forge-ai/target/classes/",
            "[0.4s][info][class,load] forge.spike.SeatObservation source: file:/root/forge/forge-gui-desktop/target/classes/",
            "[0.5s][info][class,load] com.google.Foo source: file:/root/.m2/repository/g.jar"])
        src = run_batch.class_sources(log, b, f)
        self.assertEqual((src["build"], src["checkout"], src["other"]), (2, 2, 2))
        self.assertEqual(src["checkout_first"], "forge.ai.AiPlayDecision")
        self.assertEqual(src["spike_elsewhere"], ["forge.spike.SeatObservation"])
        self.assertTrue(src["spike_gui"])
        self.assertEqual(run_batch.class_sources(log.split("\n")[1], b, f)["checkout"], 0)

    def test_the_launch_path_is_a_condition_and_build_json_is_written_only_after_the_resume_check(self):
        """One directory holds games launched one way: a manifest from before the field ran from the checkout, a
        resume from a build into it is refused, and the refused run leaves no build.json behind."""
        old = run_batch.batch_condition(make_args(), cited=False)
        self.assertEqual(old["launch"], "checkout")
        built = run_batch.batch_condition(make_args(game_build=object()), cited=False)
        self.assertEqual(built["launch"], "build")
        del old["launch"]                                           # a manifest from before the field
        with tempfile.TemporaryDirectory() as d:
            run_batch.write_manifest(d, old, seeds=[7100], pairs=True, jobs=1)
            self.assertIsNone(run_batch.check_resume_condition(d, run_batch.batch_condition(make_args(), False),
                                                               cited=False))
            self.assertIn("launch", run_batch.check_resume_condition(d, built, cited=False))
        # Isolated builds came before the field: a directory holding build.json under a manifest without `launch`
        # was a build-mode run, so a build resume is accepted there and a checkout resume refused.
        with tempfile.TemporaryDirectory() as d:
            run_batch.write_manifest(d, old, seeds=[7100], pairs=True, jobs=1)
            (Path(d) / "build.json").write_text("{}\n")
            self.assertIsNone(run_batch.check_resume_condition(d, built, cited=False))
            self.assertIn("launch", run_batch.check_resume_condition(d, run_batch.batch_condition(make_args(), False),
                                                                     cited=False))
        with tempfile.TemporaryDirectory() as tmp:
            build, forge, _ = self.make(tmp)
            out = Path(tmp) / "out"
            out.mkdir()
            argv = ["--seeds", "7100", "--exploratory", "--controller-a", "random", "--controller-b", "ai",
                    "--forge-home", str(forge), "--out", str(out), "--build", str(build), "--budget-usd", "0"]
            other = run_batch.batch_condition(make_args(), cited=False)
            run_batch.write_manifest(out, other, seeds=[7100], pairs=True, jobs=1)
            err = io.StringIO()
            with mock.patch("puzzle_baselines.checkout_overlay_sha", return_value=self.SHA), \
                    mock.patch.object(run_batch, "_spike_drift", return_value=[]), \
                    mock.patch.object(run_batch, "log"), redirect_stderr(err), self.assertRaises(SystemExit):
                run_batch.main(argv)
            self.assertIn("different condition", err.getvalue())
            self.assertFalse((out / "build.json").exists())

    def test_build_and_from_checkout_are_one_or_the_other(self):
        err = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp, redirect_stderr(err), self.assertRaises(SystemExit):
            (Path(tmp) / "run-llm-headless.sh").write_text("")
            run_batch.main(["--seeds", "7100", "--exploratory", "--controller-a", "random", "--controller-b", "ai",
                            "--forge-home", tmp, "--out", tmp + "/out", "--build", tmp, "--from-checkout"])
        self.assertIn("run_batch: REFUSING: --build and --from-checkout name two ways to run a game", err.getvalue())
        self.assertNotIn("cited mode", err.getvalue())


class TestBackstop(unittest.TestCase):
    """The process backstop kills only a wedged JVM: the cap plus a fixed grace that covers the start-up, the post-cap
    grace of an in-flight call and a clean shutdown. It was twice the cap plus that: 8.4 hours for the 240-minute
    default (engine-speed review, finding 13)."""

    def test_the_backstop_is_the_cap_plus_a_fixed_grace(self):
        self.assertEqual(run_batch.backstop_s(240), 240 * 60 + 1600)
        self.assertEqual(run_batch.backstop_s(120), 120 * 60 + 1600)
        self.assertEqual(run_batch.backstop_s(10), 600 + 1600)
        self.assertIsNone(run_batch.backstop_s(0))
        # The fixed part covers the JVM's own post-cap grace (pinned on the Java side by ContextProfileTest).
        self.assertGreaterEqual(run_batch.GRACE_S, 912)
        self.assertLess(run_batch.backstop_s(240), 5 * 3600)

    def test_run_one_kills_a_game_at_the_backstop(self):
        seen = {}

        def fake_run(cmd, **kw):
            seen["timeout"] = kw.get("timeout")
            raise subprocess.TimeoutExpired(cmd, kw.get("timeout"))
        with tempfile.TemporaryDirectory() as tmp:
            args = make_args(cap_minutes=120.0, game_build=None, forge_home=tmp)
            with mock.patch.object(run_batch.subprocess, "run", side_effect=fake_run), \
                    mock.patch.object(run_batch, "log"):
                self.assertEqual(run_batch.run_one(args, 7100, False, Path(tmp))[2], "timeout")
        self.assertEqual(seen["timeout"], 120 * 60 + 1600)

    def test_the_cap_defaults_are_unchanged(self):
        self.assertEqual(run_batch.derive_cap_minutes(make_args(controller_a="random", smart_a=None, fast_a=None)), 15.0)
        self.assertEqual(run_batch.derive_cap_minutes(make_args(smart_a="openrouter:openai/gpt-6-luna",
                                                                fast_a="openrouter:openai/gpt-6-luna")), 240.0)


class TestCheckpointSha(unittest.TestCase):
    def test_missing_spec_is_unknown(self):
        self.assertEqual(run_batch._checkpoint_sha(None), "unknown")
        self.assertEqual(run_batch._checkpoint_sha(""), "unknown")

    def test_nonexistent_path_passes_through_as_an_opaque_tag(self):
        """A tag or an externally-computed hash is recorded verbatim rather than
        being silently downgraded to 'unknown'."""
        self.assertEqual(run_batch._checkpoint_sha("stage2-dagger-r1"),
                         "stage2-dagger-r1")

    def test_file_is_hashed_by_content(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "adapter.safetensors"
            p.write_bytes(b"weights-v1")
            first = run_batch._checkpoint_sha(str(p))
            self.assertEqual(len(first), 12)
            p.write_bytes(b"weights-v2")
            self.assertNotEqual(run_batch._checkpoint_sha(str(p)), first)

    def test_directory_hash_changes_when_any_weight_changes(self):
        """The adapter-dir case: the stage1 -> stage2 swap that the old artifact
        could not see must move this hash."""
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp) / "adapters"
            d.mkdir()
            (d / "adapter_config.json").write_text("{}", encoding="utf-8")
            (d / "adapters.safetensors").write_bytes(b"stage1")
            stage1 = run_batch._checkpoint_sha(str(d))
            (d / "adapters.safetensors").write_bytes(b"stage2")
            stage2 = run_batch._checkpoint_sha(str(d))
            self.assertEqual(len(stage1), 12)
            self.assertNotEqual(stage1, stage2)

    def test_directory_hash_changes_when_a_file_is_renamed(self):
        """Names are hashed too, so a same-bytes rename is still a new identity."""
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp) / "adapters"
            d.mkdir()
            (d / "a.safetensors").write_bytes(b"same")
            before = run_batch._checkpoint_sha(str(d))
            (d / "a.safetensors").rename(d / "b.safetensors")
            self.assertNotEqual(run_batch._checkpoint_sha(str(d)), before)

    def test_directory_hash_is_stable_across_calls(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp) / "adapters"
            (d / "sub").mkdir(parents=True)
            (d / "sub" / "w.bin").write_bytes(b"x")
            self.assertEqual(run_batch._checkpoint_sha(str(d)),
                             run_batch._checkpoint_sha(str(d)))


class TestSeedGuardWiring(unittest.TestCase):
    """run_batch must consult the same registry seed_registry.py enforces --
    a second, drifting copy of the rule would be worse than none."""

    def test_contaminated_student_eval_seeds_are_refused(self):
        """501-525 carried both student evals. seed_policy.py reserves the block
        and calls it burned for held-out measurement, so the guard must refuse
        it — on the burn AND on the corpus scan, independently. No corpus is committed (the training track was
        removed, 2026-12-17), so the corpus is handed in, as for the DAgger seeds below."""
        registry = run_batch.seed_registry.load_registry()
        problems = run_batch.seed_registry.cited_seed_violations(registry, list(range(501, 526)))
        self.assertTrue(any("BURNED" in p for p in problems))
        problems = run_batch.seed_registry.cited_seed_violations(
            registry, list(range(501, 526)), seeds_by_corpus={"stage1-v0": set(range(501, 526))})
        self.assertTrue(any("training corpus" in p for p in problems),
                        "the corpus scan should also fire on 501-525")

    def test_the_claimed_holdout_band_is_accepted(self):
        """stage3-holdout (7000-7999), claimed from seed_policy's open lane and
        verified clean when claimed."""
        registry = run_batch.seed_registry.load_registry()
        self.assertEqual(
            run_batch.seed_registry.cited_seed_violations(
                registry, list(range(7100, 7125))), [])

    def test_dagger_territory_is_refused(self):
        registry = run_batch.seed_registry.load_registry()
        # The DAgger corpus that harvested these seeds is not committed, so on a fresh clone the
        # live scan finds nothing; hand the corpus in so the corpus check is tested everywhere.
        problems = run_batch.seed_registry.cited_seed_violations(
            registry, [9100, 9101, 9102],
            seeds_by_corpus={"dagger-r1": {9100, 9101, 9102}})
        self.assertTrue(any("not eval-only" in p for p in problems))
        self.assertTrue(any("training corpus" in p for p in problems))

    def test_seed_bank_labels(self):
        registry = run_batch.seed_registry.load_registry()
        self.assertEqual(
            run_batch.seed_registry.seed_bank_label(registry, [7100, 7500]),
            "stage3-holdout")
        # Derived straight from seed_policy.RESERVED_BLOCKS, not restated in JSON.
        self.assertEqual(
            run_batch.seed_registry.seed_bank_label(registry, [30000, 30099]),
            "certification-holdout")


class TestConditionEnv(unittest.TestCase):
    """--context-profile / --memory-tools are the only route to
    CONTEXT_PROFILE / MEMORY_TOOLS; the ambient environment is scrubbed so
    the faithful seat (unset -> v4-faithful, tools off) is the default."""

    def test_flags_set_env_and_ambient_is_scrubbed(self):
        ambient = {"CONTEXT_PROFILE": "v3-compact", "MEMORY_TOOLS": "1",
                   "CTX_RECENT_EVENTS": "99", "OPENROUTER_ALLOW_EGRESS": "1"}
        with mock.patch.dict(os.environ, ambient, clear=False):
            with tempfile.TemporaryDirectory() as d:
                env = run_batch.build_env(make_args(), 7100, False, Path(d))
                # The runner PINS every condition key explicitly and never inherits the ambient
                # environment. Unset is the faithful seat (2026-10-16 review B1: v1-compat carries
                # coaching, a reasoning cap and a 25-decision turn cap, and is only a named arm).
                self.assertEqual(env["CONTEXT_PROFILE"], "v4-faithful")
                self.assertEqual(env["MEMORY_TOOLS"], "0")
                self.assertEqual(env["RULES_TOOL"], "0")
                self.assertNotIn("CTX_RECENT_EVENTS", env)
                # Egress consent is untouched: it is the user's, not the batch's.
                self.assertEqual(env.get("OPENROUTER_ALLOW_EGRESS"), "1")
                env = run_batch.build_env(make_args(context_profile="v2-memory",
                                                    memory_tools=True), 7100, True, Path(d))
                self.assertEqual(env["CONTEXT_PROFILE"], "v2-memory")
                self.assertEqual(env["MEMORY_TOOLS"], "1")
                self.assertEqual(env["SWAP_SEATS"], "1")
                self.assertEqual(env["GAME_CAP_MS"], str(15 * 60_000))
                self.assertEqual(env["RUN_DISCIPLINE"], "exploratory")

    def test_exploratory_ctx_override_via_env_is_honored_and_recorded(self):
        with tempfile.TemporaryDirectory() as d:
            args = make_args(env=["CTX_RECENT_EVENTS=5", "OPENROUTER_API_KEY=abc"])
            env = run_batch.build_env(args, 7100, False, Path(d))
            self.assertEqual(env["CTX_RECENT_EVENTS"], "5")
            cond = run_batch.batch_condition(args, cited=False)
            self.assertEqual(cond["ctx_overrides"], {"CTX_RECENT_EVENTS": "5"})
            self.assertEqual(cond["env_overrides"], {"OPENROUTER_API_KEY": "<redacted>"})

    def test_out_label_names_the_condition(self):
        self.assertEqual(run_batch.default_out_label(make_args()), "llm-haiku-vs-random")
        self.assertEqual(run_batch.default_out_label(make_args(context_profile="v2-memory",
                                                               memory_tools=True)),
                         "llm-haiku-vs-random-ctx-v2-memory-memtools")

    def test_cited_refuses_ctx_overrides_and_condition_env(self):
        with tempfile.TemporaryDirectory() as d:
            deck = Path(d) / "mirror.txt"
            deck.write_text("4 Lightning Bolt\n", encoding="utf-8")
            for bad in ("CTX_RECENT_EVENTS=5", "CONTEXT_PROFILE=v2-memory", "MEMORY_TOOLS=1"):
                args = make_args(deck_a=str(deck), deck_b=str(deck), env=[bad], exploratory=False)
                with self.subTest(env=bad), self.assertRaises(SystemExit) as cm:
                    with mock.patch("sys.stderr"):
                        run_batch.cited_pre_guards(args)
                self.assertEqual(cm.exception.code, 2)

    def test_cited_runs_in_parallel_only_off_the_claude_cli(self):
        with tempfile.TemporaryDirectory() as d:
            deck = Path(d) / "mirror.txt"
            deck.write_text("4 Lightning Bolt\n", encoding="utf-8")
            luna = "openrouter:openai/gpt-6-luna"
            for smart, fast, refused in (("haiku", "haiku", True), (luna, "haiku", True), (luna, luna, False)):
                args = make_args(deck_a=str(deck), deck_b=str(deck), exploratory=False, jobs=4,
                                 smart_a=smart, fast_a=fast, seeds=[30000])
                with self.subTest(smart=smart, fast=fast), mock.patch("sys.stderr"), \
                        mock.patch.object(run_batch, "cited_seed_guard"):
                    if refused:
                        with self.assertRaises(SystemExit):
                            run_batch.cited_pre_guards(args)
                    else:
                        run_batch.cited_pre_guards(args)

    def test_condition_env_is_refused_in_every_mode_before_anything_runs(self):
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100",
                            "--exploratory", "--env", "MEMORY_TOOLS=1",
                            "--forge-home", "/nonexistent"],
                           capture_output=True, text=True)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--memory-tools", p.stderr)
        self.assertNotIn("[out]", p.stdout)

    def test_the_endpoint_is_never_set_by_env(self):
        """The loopback, key and price checks read the shell's address, so --env could point the JVM elsewhere."""
        self.assertIn("export it", run_batch.env_refusal("OPENROUTER_BASE_URL"))

    def test_a_routing_filter_is_refused_in_env_and_scrubbed_from_the_shell(self):
        # pr-review of #327: the game line stamps the variable as set, so a ceiling naming no model in the game (or
        # mistyped) would read as capped while nothing was sent. A batch has no ceiling; puzzle_solve.py has the flag.
        for key, flag in (("OPENROUTER_MAX_PRICE", "--max-price-at-list"), ("OPENROUTER_QUANTIZATIONS", "--quantizations")):
            p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                                "--env", key + "={}", "--forge-home", "/nonexistent"], capture_output=True, text=True)
            self.assertNotEqual(p.returncode, 0, key)
            self.assertIn(flag, p.stderr)
            self.assertIn(key, run_batch.RUN_DEFINING_KEYS, "an ambient value is scrubbed")


class TestRulesToolNeedsMemoryTools(unittest.TestCase):
    """The seat wires the rules lookup only with MEMORY_TOOLS=1 (LlmSpikeGui, `MEMORY_TOOLS && RULES_TOOL`),
    so --rules-tool alone recorded rules_tool=1 for games that never offered it (benchmark pilot,
    runs/puzzles/bench-pilot/on, 2026-10-20: 0 rules_lookup calls, none possible)."""

    def test_rules_tool_without_memory_tools_is_refused(self):
        with self.assertRaises(SystemExit) as cm:
            run_batch.main(["--rules-tool", "--seeds", "1"])
        self.assertIn("--memory-tools", str(cm.exception.code))


class TestUnpinnedSeat(unittest.TestCase):
    """Issue #234: a seat with no controller is an llm seat, and an llm tier with no model spec fell through
    to the in-JVM default (Opus for the smart tier): a Luna mirror launched with only seat A pinned played
    Luna against Opus 5.5, every stamp healthy. Every llm tier must be named, in every mode."""

    def test_an_llm_seat_without_both_model_specs_is_refused(self):
        luna = "openrouter:openai/gpt-6-luna"
        for kw in ({"controller_b": None}, {"controller_b": "llm", "smart_b": luna},
                   {"controller_b": "llm", "fast_b": luna}, {"smart_a": None}):
            with self.subTest(**kw):
                self.assertTrue(run_batch.unpinned_llm_tiers(make_args(**kw)))
        for kw in ({}, {"controller_b": "llm", "smart_b": luna, "fast_b": luna},
                   {"controller_a": "floor", "smart_a": None, "fast_a": None}):
            with self.subTest(**kw):
                self.assertEqual(run_batch.unpinned_llm_tiers(make_args(**kw)), [])

    def test_the_launcher_refuses_before_anything_runs(self):
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                            "--deck", "/tmp/deck.txt", "--controller-a", "llm",
                            "--smart-a", "openrouter:openai/gpt-6-luna", "--fast-a", "openrouter:openai/gpt-6-luna",
                            "--forge-home", "/nonexistent"], capture_output=True, text=True)
        self.assertEqual(p.returncode, 2, p.stderr)
        self.assertIn("--smart-b", p.stderr)
        self.assertNotIn("[out]", p.stdout)


class TestOneTier(unittest.TestCase):
    """ONE_TIER (every decision on the smart bridge) changes how hard the model may think per
    decision, so it is a condition: set only by --one-tier, recorded, checked against `one_tier`."""

    def test_one_tier_and_two_tier_together_are_refused_by_name(self):
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                            "--deck", "/tmp/deck.txt", "--controller-a", "ai", "--controller-b", "ai",
                            "--one-tier", "--two-tier", "--forge-home", "/nonexistent"],
                           capture_output=True, text=True)
        self.assertEqual(p.returncode, 1)
        self.assertEqual(p.stderr.strip(), "run_batch: --one-tier and --two-tier contradict each other")

    def test_only_the_flag_sets_it_and_lines_keep_it_apart(self):
        with mock.patch.dict(os.environ, {"ONE_TIER": "1"}, clear=False), tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.build_env(make_args(), 7100, False, Path(d))["ONE_TIER"], "0")
            self.assertEqual(run_batch.build_env(make_args(one_tier=True), 7100, False, Path(d))["ONE_TIER"], "1")
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                            "--env", "ONE_TIER=1", "--forge-home", "/nonexistent"], capture_output=True, text=True)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--one-tier", p.stderr)
        off = run_batch.resume_expectation(make_args())
        on = run_batch.resume_expectation(make_args(one_tier=True))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))        # predates the stamp
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, one_tier=True), off))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, one_tier=True), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), on))
        base = run_batch.batch_condition(make_args(), cited=False)
        one = run_batch.batch_condition(make_args(one_tier=True), cited=False)
        self.assertEqual(run_batch.condition_diff(base, one), [("one_tier", False, True)])


class TestReasoningEffort(unittest.TestCase):
    """Reasoning effort is a named condition (owner, 2026-12-17): only --reasoning-effort sets it, the manifest records
    it and a resume or pool with another value is refused, and a value the model does not list is refused before any
    game starts."""
    LUNA = "openrouter:openai/gpt-6-luna"

    def test_only_the_flag_sets_it_and_the_manifest_keeps_directories_apart(self):
        with mock.patch.dict(os.environ, {"SMART_REASONING_EFFORT": "max"}, clear=False), tempfile.TemporaryDirectory() as d:
            unset = make_args(smart_a=self.LUNA, fast_a=self.LUNA, controller_b="ai")
            high = make_args(smart_a=self.LUNA, fast_a=self.LUNA, controller_b="ai", reasoning_effort="high")
            self.assertEqual(run_batch.build_env(unset, 7100, False, Path(d))["SMART_REASONING_EFFORT"], "")
            self.assertEqual(run_batch.build_env(high, 7100, False, Path(d))["SMART_REASONING_EFFORT"], "high")
        base = run_batch.batch_condition(unset, cited=False)
        self.assertEqual(base["reasoning_effort"], "provider-default")
        self.assertEqual(run_batch.condition_diff(base, run_batch.batch_condition(high, cited=False)),
                         [("reasoning_effort", "provider-default", "high")])
        old = dict(base); del old["reasoning_effort"]            # a manifest from before the flag sent none
        self.assertEqual(run_batch.condition_diff(old, base), [])
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                            "--env", "SMART_REASONING_EFFORT=high", "--forge-home", "/nonexistent"],
                           capture_output=True, text=True)
        self.assertNotEqual(p.returncode, 0)

    def test_the_env_refusal_of_the_effort_names_its_flag(self):
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                            "--env", "SMART_REASONING_EFFORT=high", "--forge-home", "/nonexistent"],
                           capture_output=True, text=True)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--env SMART_REASONING_EFFORT is not allowed in any mode", p.stderr)
        self.assertIn("--reasoning-effort", p.stderr)

    def test_a_game_line_under_another_effort_is_not_this_batchs(self):
        on = run_batch.resume_expectation(make_args(smart_a=self.LUNA, reasoning_effort="high"))
        off = run_batch.resume_expectation(make_args(smart_a=self.LUNA))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, smart_a=self.LUNA, reasoning_effort_a="high",
                                                              reasoning_effort_b="n/a"), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, smart_a=self.LUNA, reasoning_effort_a="provider-default"), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, smart_a=self.LUNA), on))          # predates the stamp: sent none
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, smart_a=self.LUNA), off))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, smart_a=self.LUNA, reasoning_effort_a="high"), off))

    def test_a_value_the_model_does_not_list_is_refused_before_anything_runs(self):
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory", "--budget-usd", "1",
                            "--deck", "/tmp/deck.txt", "--controller-b", "ai", "--smart-a", self.LUNA,
                            "--fast-a", self.LUNA, "--reasoning-effort", "minimal", "--forge-home", "/nonexistent"],
                           capture_output=True, text=True)
        self.assertEqual(p.returncode, 1, p.stderr)
        self.assertIn("--reasoning-effort minimal is not an effort openai/gpt-6-luna accepts", p.stderr)
        self.assertIsNone(run_batch.reasoning_effort_refusal(
            make_args(smart_a=self.LUNA, fast_a=self.LUNA, controller_b="ai", reasoning_effort="high")))

    def test_an_effort_with_no_openrouter_smart_seat_is_refused(self):
        why = run_batch.reasoning_effort_refusal(make_args(controller_a="ai", controller_b="ai", reasoning_effort="low"))
        self.assertIn("needs an llm seat", why)

    def test_the_effort_tables_match_the_bridge(self):
        src = (evalpath.REPO / "forge-overlay/forge-gui-desktop/src/main/java/forge/spike/OpenRouterBridge.java").read_text()
        efforts = re.search(r"Set<String> EFFORTS = java\.util\.Set\.of\(([^)]*)\)", src).group(1)
        self.assertEqual(sorted(re.findall(r'"([^"]+)"', efforts)), sorted(run_batch.EFFORTS))
        # The Java table, entry by entry: each model key and its allowed efforts, compared as sets with the mirror.
        table = re.search(r"MODEL_EFFORTS = Map\.of\((.*?)\);", src, re.S).group(1)
        java = {m: set(re.findall(r'"([^"]+)"', vals))
                for m, vals in re.findall(r'"([^"]+)",\s*java\.util\.Set\.of\(([^)]*)\)', table)}
        self.assertTrue(java, "no MODEL_EFFORTS entry parsed from the bridge")
        self.assertEqual(java, {m: set(v) for m, v in run_batch.MODEL_EFFORTS.items()})


class TestProposeActions(unittest.TestCase):
    """PROPOSE_ACTIONS hides the play menu (harness-epoch-74): a measurement arm, set only by --propose-actions,
    recorded, checked against `propose_actions`, and refused where it cannot mean what it says."""

    def test_only_the_flag_sets_it_and_lines_keep_it_apart(self):
        with mock.patch.dict(os.environ, {"PROPOSE_ACTIONS": "1"}, clear=False), tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.build_env(make_args(), 7100, False, Path(d))["PROPOSE_ACTIONS"], "0")
            self.assertEqual(run_batch.build_env(make_args(propose_actions=True), 7100, False, Path(d))["PROPOSE_ACTIONS"], "1")
        off = run_batch.resume_expectation(make_args())
        on = run_batch.resume_expectation(make_args(propose_actions=True))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))        # a menu game from before the arm
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, propose_actions=True), off))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, propose_actions=True), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), on))
        base = run_batch.batch_condition(make_args(), cited=False)
        arm = run_batch.batch_condition(make_args(propose_actions=True), cited=False)
        self.assertEqual(run_batch.condition_diff(base, arm), [("propose_actions", False, True)])

    def test_the_terse_refusal_is_its_own_condition_and_needs_the_arm(self):
        # PROPOSE_TERSE refuses an illegal proposal with "ILLEGAL: that play is not legal now." (no rule): set only by
        # --propose-terse, never from the shell, and a terse game never resumes into a detailed batch or the reverse.
        with mock.patch.dict(os.environ, {"PROPOSE_TERSE": "1"}, clear=False), tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.build_env(make_args(propose_actions=True), 7100, False, Path(d))["PROPOSE_TERSE"], "0")
            self.assertEqual(run_batch.build_env(make_args(propose_actions=True, propose_terse=True), 7100, False,
                                                 Path(d))["PROPOSE_TERSE"], "1")
        self.assertIn("PROPOSE_TERSE", run_batch.CONDITION_ENV_KEYS)
        detailed = run_batch.resume_expectation(make_args(propose_actions=True))
        terse = run_batch.resume_expectation(make_args(propose_actions=True, propose_terse=True))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, propose_actions=True), detailed))  # before it
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, propose_actions=True, propose_terse=True), detailed))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, propose_actions=True, propose_terse=True), terse))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, propose_actions=True), terse))
        base = run_batch.batch_condition(make_args(propose_actions=True), cited=False)
        arm = run_batch.batch_condition(make_args(propose_actions=True, propose_terse=True), cited=False)
        self.assertEqual(run_batch.condition_diff(base, arm), [("propose_terse", False, True)])
        self.assertIn("--propose-actions", run_batch.propose_refusal(make_args(propose_terse=True)))
        self.assertIsNone(run_batch.propose_refusal(make_args(propose_actions=True, propose_terse=True)))

    def test_the_forge_ai_profile_is_its_own_condition_and_empty_is_today_s_opponent(self):
        # Issue #381: AI_PROFILE_A/B pick Forge's shipped profile for an ai seat; unset is the compiled AiProps defaults,
        # the opponent every recorded STR-AI score met. Set only by --ai-profile-a/-b, never from the shell.
        self.assertIn("AI_PROFILE_A", run_batch.CONDITION_ENV_KEYS)
        self.assertIn("AI_PROFILE_B", run_batch.CONDITION_ENV_KEYS)
        with mock.patch.dict(os.environ, {"AI_PROFILE_A": "Reckless", "AI_PROFILE_B": "Cautious"}, clear=False), \
                tempfile.TemporaryDirectory() as d:
            env = run_batch.build_env(make_args(controller_a="ai", controller_b="ai"), 7100, False, Path(d))
            self.assertEqual((env["AI_PROFILE_A"], env["AI_PROFILE_B"]), ("", ""), "the shell's value is scrubbed")
            env = run_batch.build_env(make_args(controller_a="ai", controller_b="ai", ai_profile_b=" Default "),
                                      7100, False, Path(d))
            self.assertEqual((env["AI_PROFILE_A"], env["AI_PROFILE_B"]), ("", "Default"))
        # The flags exist and parse; they default to nothing.
        ns = run_batch.build_parser().parse_args(["--seeds", "1", "--ai-profile-b", "Default"])
        self.assertEqual((ns.ai_profile_a, ns.ai_profile_b), (None, "Default"))
        # A game line from before the stamp, and one that stamps it empty, are the default arm; a profile is another.
        default = run_batch.resume_expectation(make_args())
        named = run_batch.resume_expectation(make_args(ai_profile_b="Default"))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), default))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, ai_profile_a="", ai_profile_b=""), default))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, ai_profile_b="Default"), default))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, ai_profile_b="Default"), named))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), named))
        # A directory played under one never resumes under the other; a manifest from before the switch equals empty.
        base = run_batch.batch_condition(make_args(controller_a="ai"), cited=False)
        arm = run_batch.batch_condition(make_args(controller_a="ai", ai_profile_a="Reckless"), cited=False)
        self.assertEqual(run_batch.condition_diff(base, arm), [("ai_profile_a", "", "Reckless")])
        old = {k: v for k, v in base.items() if not k.startswith("ai_profile_")}
        self.assertEqual(run_batch.condition_diff(old, base), [])
        # A profile on a seat that is no Forge AI is refused before a game starts (the JVM refuses it too).
        self.assertIn("Forge AI seat", run_batch.ai_profile_refusal(make_args(controller_a="llm", ai_profile_a="Default")))
        self.assertIsNone(run_batch.ai_profile_refusal(make_args(controller_a="llm", controller_b="ai", ai_profile_b="Default")))
        self.assertIsNone(run_batch.ai_profile_refusal(make_args(controller_a="llm")))
        # The benchmark's opponent is the compiled defaults: a profile is never a panel or a cited run.
        for kw in ({"panel": "mirror"}, {"exploratory": False}):
            msg = run_batch.ai_profile_refusal(make_args(controller_b="ai", ai_profile_b="Default", **kw))
            self.assertIn("exploratory", msg or "", kw)
        self.assertIsNone(run_batch.ai_profile_refusal(make_args(controller_b="ai", exploratory=False)))

    def test_the_refusal_notebook_is_its_own_condition_and_needs_the_arm(self):
        # PROPOSE_NOTEBOOK lists a game's earlier refused proposals in each proposal decision: set only by
        # --propose-notebook, never from the shell; a notebook game never resumes into a batch without it, or the reverse.
        with mock.patch.dict(os.environ, {"PROPOSE_NOTEBOOK": "1"}, clear=False), tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.build_env(make_args(propose_actions=True), 7100, False, Path(d))["PROPOSE_NOTEBOOK"], "0")
            self.assertEqual(run_batch.build_env(make_args(propose_actions=True, propose_notebook=True), 7100, False,
                                                 Path(d))["PROPOSE_NOTEBOOK"], "1")
        self.assertIn("PROPOSE_NOTEBOOK", run_batch.CONDITION_ENV_KEYS)
        without = run_batch.resume_expectation(make_args(propose_actions=True))
        notebook = run_batch.resume_expectation(make_args(propose_actions=True, propose_notebook=True))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, propose_actions=True), without))  # before it
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, propose_actions=True, propose_notebook=True), without))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, propose_actions=True, propose_notebook=True), notebook))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, propose_actions=True), notebook))
        base = run_batch.batch_condition(make_args(propose_actions=True), cited=False)
        arm = run_batch.batch_condition(make_args(propose_actions=True, propose_notebook=True), cited=False)
        self.assertEqual(run_batch.condition_diff(base, arm), [("propose_notebook", False, True)])
        self.assertIn("--propose-actions", run_batch.propose_refusal(make_args(propose_notebook=True)))
        self.assertIsNone(run_batch.propose_refusal(make_args(propose_actions=True, propose_notebook=True)))
        self.assertIsNone(run_batch.propose_refusal(make_args(propose_actions=True, propose_terse=True, propose_notebook=True)))

    def test_the_checker_audit_is_pinned_off_and_an_audited_game_never_resumes_in(self):
        # PROPOSE_AUDIT registers handles early (a condition, pr-review of #342): a shell's value never reaches a game.
        with mock.patch.dict(os.environ, {"PROPOSE_AUDIT": "1"}, clear=False), tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.build_env(make_args(), 7100, False, Path(d))["PROPOSE_AUDIT"], "0")
        off = run_batch.resume_expectation(make_args())
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, propose_audit=False), off))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, propose_audit=True), off))

    def test_a_shadow_labelled_game_never_resumes_into_a_plain_batch(self):
        off = run_batch.resume_expectation(make_args())
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))   # a line from before the stamp
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, shadow_ai=False), off))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, shadow_ai=True), off))

    def test_refused_outside_an_exploratory_answer_tool_run_without_the_preview(self):
        self.assertIsNone(run_batch.propose_refusal(make_args(propose_actions=True)))
        self.assertIsNone(run_batch.propose_refusal(make_args(lookahead=True)))
        self.assertIn("exploratory", run_batch.propose_refusal(make_args(propose_actions=True, exploratory=False)))
        self.assertIn("--lookahead", run_batch.propose_refusal(make_args(propose_actions=True, lookahead=True)))
        self.assertIn("--text-answers", run_batch.propose_refusal(make_args(propose_actions=True, text_answers=True)))


class TestNoCoaching(unittest.TestCase):
    """NO_COACHING drops PRINCIPLES and the static reference from the system prompt, an assistance
    condition: set only by --no-coaching, recorded, checked against `no_coaching`."""

    def test_only_the_flag_sets_it_and_lines_keep_it_apart(self):
        with mock.patch.dict(os.environ, {"NO_COACHING": "1"}, clear=False), tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.build_env(make_args(), 7100, False, Path(d))["NO_COACHING"], "0")
            self.assertEqual(run_batch.build_env(make_args(no_coaching=True), 7100, False, Path(d))["NO_COACHING"], "1")
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                            "--env", "NO_COACHING=1", "--forge-home", "/nonexistent"], capture_output=True, text=True)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--no-coaching", p.stderr)
        off = run_batch.resume_expectation(make_args())
        on = run_batch.resume_expectation(make_args(no_coaching=True))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))        # predates the stamp
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, no_coaching=True), off))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, no_coaching=True), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), on))
        base = run_batch.batch_condition(make_args(), cited=False)
        bare = run_batch.batch_condition(make_args(no_coaching=True), cited=False)
        self.assertEqual(run_batch.condition_diff(base, bare), [("no_coaching", False, True)])


class TestAnswerTool(unittest.TestCase):
    """The answer tool (every decision answered by a function call) is the default decision protocol on
    a backend with function calling, --text-answers is the opt-out, and the two never share a --out."""

    OR = "openrouter:deepseek/deepseek-v4.1-flash"

    def test_it_is_the_default_on_openrouter_and_the_flag_opts_out(self):
        self.assertTrue(run_batch.answer_tool_requested(make_args(smart_a=self.OR)))     # no --memory-tools needed
        self.assertFalse(run_batch.answer_tool_requested(make_args(smart_a=self.OR, text_answers=True)))
        self.assertFalse(run_batch.answer_tool_requested(make_args(smart_a=self.OR, text_tools=True)))
        self.assertFalse(run_batch.answer_tool_requested(make_args(smart_a="haiku")))   # the Claude CLI lane
        self.assertFalse(run_batch.answer_tool_requested(make_args(smart_a=self.OR, controller_a="floor")))
        self.assertTrue(run_batch.answer_tool_requested(make_args(smart_a="haiku", fast_a=self.OR)))

    def test_a_decision_model_seat_answers_through_the_tool(self):
        # A jev: seat's typed answer becomes the `answer` call (DecisionsBridge): the game line stamps it so.
        self.assertTrue(run_batch.answer_tool_requested(make_args(smart_a="jev:typesafe/jev-1.14")))
        self.assertFalse(run_batch.native_tools_requested(make_args(smart_a="jev:typesafe/jev-1.14", memory_tools=True)))

    def test_a_decision_model_seat_is_not_a_claude_cli_spec(self):
        # pr-review of #305: the cited --jobs guard, the parallel warning and the key preflight read jev: as a
        # bare claude-CLI spec.
        jev = "jev:typesafe/jev-1.14"
        self.assertEqual(run_batch.cli_specs(make_args(smart_a=jev, fast_a=jev, controller_b="ai")), [])
        self.assertEqual(run_batch.cli_specs(make_args(smart_a=jev, fast_a="haiku", controller_b="ai")), ["haiku"])
        with mock.patch.dict(os.environ, {"OPENROUTER_API_KEY": ""}, clear=False):
            with self.assertRaises(SystemExit) as cm:
                run_batch.preflight_openrouter(make_args(smart_a=jev, fast_a=jev, controller_b="ai"))
        self.assertIn("OPENROUTER_API_KEY", str(cm.exception.code))

    def test_a_decision_model_seat_refuses_lookups_and_text_answers(self):
        # --lookahead is not refused: it is the "Jev + previews" lane (test_lookahead_is_the_jev_previews_lane...).
        for flag, reason in (("--memory-tools", "cannot call a lookup"),
                             ("--text-answers", "only through the `answer` call"),
                             ("--text-tools", "only through the `answer` call")):
            with self.assertRaises(SystemExit) as cm:
                run_batch.main(["--seeds", "1", "--smart-a", "jev:typesafe/jev-1.14", "--fast-a", "jev:typesafe/jev-1.14",
                                "--controller-b", "ai", flag])
            self.assertIn(flag, str(cm.exception.code))
            self.assertIn("jev:", str(cm.exception.code))
            self.assertIn(reason, str(cm.exception.code))

    CLI = "claude-cli:claude-opus-5-5"

    def test_a_claude_cli_seat_answers_through_the_tool_on_the_local_cli(self):
        # Its structured output becomes the `answer` call (ClaudeCliBridge); it runs on the local CLI, so the cited
        # --jobs 1 rule and the parallel warning cover it, and it needs no OpenRouter key.
        self.assertTrue(run_batch.answer_tool_requested(make_args(smart_a=self.CLI, fast_a=self.CLI)))
        self.assertFalse(run_batch.native_tools_requested(make_args(smart_a=self.CLI, fast_a=self.CLI, memory_tools=True)))
        self.assertEqual(run_batch.cli_specs(make_args(smart_a=self.CLI, fast_a=self.CLI, controller_b="ai")), [self.CLI])
        with mock.patch.dict(os.environ, {"OPENROUTER_API_KEY": "", "OPENROUTER_ALLOW_EGRESS": ""}, clear=False):
            run_batch.preflight_openrouter(make_args(smart_a=self.CLI, fast_a=self.CLI, controller_b="ai"))

    def test_a_claude_cli_seat_refuses_lookups_text_answers_and_a_kept_conversation(self):
        for flag, reason in (("--memory-tools", "cannot call a lookup"), ("--lookahead", "cannot call a lookup"),
                             ("--text-answers", "only through the `answer` call"),
                             ("--text-tools", "only through the `answer` call"),
                             ("--turn-chat", "fresh process")):
            with self.assertRaises(SystemExit) as cm, mock.patch.dict(os.environ, {"CLAUDE_CLI_SEAT": "1"}):
                run_batch.main(["--seeds", "1", "--smart-a", self.CLI, "--fast-a", self.CLI, "--controller-b", "ai", flag])
            self.assertIn(flag, str(cm.exception.code))
            self.assertIn("claude-cli:", str(cm.exception.code))
            self.assertIn(reason, str(cm.exception.code))

    def test_a_claude_cli_seat_is_refused_without_its_explicit_opt_in(self):
        # Owner, 2026-10-24: the lane is local development on the owner's subscription, chosen explicitly.
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("CLAUDE_CLI_SEAT", None)
            with self.assertRaises(SystemExit) as cm:
                run_batch.main(["--seeds", "1", "--exploratory", "--smart-a", self.CLI, "--fast-a", self.CLI,
                                "--controller-b", "ai"])
        msg = str(cm.exception.code)
        self.assertIn("CLAUDE_CLI_SEAT=1", msg)
        self.assertIn("local development", msg)

    def test_the_lane_refusals_cover_every_lane_present(self):
        # A jev: seat and a claude-cli: seat in one batch: each lane's refusal is named, not only the first.
        with self.assertRaises(SystemExit) as cm, mock.patch.dict(os.environ, {"CLAUDE_CLI_SEAT": "1"}):
            run_batch.main(["--seeds", "1", "--smart-a", "jev:typesafe/jev-1.14", "--fast-a", "jev:typesafe/jev-1.14",
                            "--smart-b", self.CLI, "--fast-b", self.CLI, "--memory-tools", "--turn-chat"])
        msg = str(cm.exception.code)
        self.assertIn("jev:", msg)
        self.assertIn("claude-cli:", msg)
        self.assertIn("--turn-chat", msg)

    def test_lookahead_is_the_jev_previews_lane_and_still_refused_for_the_cli(self):
        jev = argparse.Namespace(smart_a="jev:typesafe/jev-1.14", fast_a="jev:typesafe/jev-1.14", smart_b=None, fast_b=None,
                                 memory_tools=False, lookahead=True, text_answers=False, text_tools=False,
                                 one_chat=False, turn_chat=False)
        self.assertEqual(run_batch.lane_refusals(jev), [])
        cli = argparse.Namespace(**dict(vars(jev), smart_a=self.CLI, fast_a=self.CLI))
        self.assertTrue(any("--lookahead" in r for r in run_batch.lane_refusals(cli)))

    def test_the_jev_search_lane_is_exploratory_with_lookahead_only(self):
        ns = lambda **k: argparse.Namespace(**dict(dict(panel=None, exploratory=True, lookahead=True), **k))  # noqa: E731
        on = {"JEV_SEARCH": "1"}
        self.assertIsNone(run_batch.jev_search_refusal(ns(exploratory=False), {}))
        self.assertIsNone(run_batch.jev_search_refusal(ns(), on))
        self.assertIn("--exploratory", run_batch.jev_search_refusal(ns(exploratory=False), on))
        self.assertIn("panel", run_batch.jev_search_refusal(ns(panel="mirror"), on))
        self.assertIn("--lookahead", run_batch.jev_search_refusal(ns(lookahead=False), on))

    def test_a_hybrid_arm_is_exploratory_with_an_openrouter_partner_and_no_lookahead(self):
        ns = lambda **k: argparse.Namespace(**dict(dict(panel=None, exploratory=True, lookahead=False), **k))  # noqa: E731
        on = {"JEV_HYBRID": "cascade", "JEV_PARTNER": "openrouter:fake/harness-model"}
        self.assertIsNone(run_batch.jev_search_refusal(ns(), on))
        self.assertIn("--exploratory", run_batch.jev_search_refusal(ns(exploratory=False), on))
        self.assertIn("JEV_PARTNER", run_batch.jev_search_refusal(ns(), dict(on, JEV_PARTNER="claude-cli:x")))
        self.assertIn("--lookahead", run_batch.jev_search_refusal(ns(lookahead=True), on))
        # "search + cascade": the cascade with the search lane at the play menus, which needs --lookahead.
        both = dict(on, JEV_SEARCH="1")
        self.assertIsNone(run_batch.jev_search_refusal(ns(lookahead=True), both))
        self.assertIn("--lookahead", run_batch.jev_search_refusal(ns(), both))
        self.assertIn("except", run_batch.jev_search_refusal(ns(lookahead=True), dict(both, JEV_HYBRID="planner")))

    def test_the_bare_cli_lane_is_retired(self):
        # A bare Claude name (opus, haiku) as a model seat: refused, opted in or not, saying what to use instead.
        for env in ({}, {"CLAUDE_CLI_SEAT": "1"}):
            with mock.patch.dict(os.environ, env, clear=False):
                if not env:
                    os.environ.pop("CLAUDE_CLI_SEAT", None)
                with self.assertRaises(SystemExit) as cm:
                    run_batch.main(["--seeds", "1", "--exploratory", "--smart-a", "opus", "--fast-a", "haiku",
                                    "--controller-b", "ai"])
            self.assertIn("retired", str(cm.exception.code))
            self.assertIn("claude-cli:<model>", str(cm.exception.code))
        with self.assertRaises(SystemExit) as cm, mock.patch.dict(os.environ, {"CLAUDE_CLI_SEAT": "1"}):
            run_batch.main(["--seeds", "1", "--exploratory", "--smart-a", "Claude-CLI:opus", "--fast-a", "Claude-CLI:opus",
                            "--controller-b", "ai"])
        self.assertIn("claude-cli:", str(cm.exception.code))
        # No default model stands in for an unset tier: the specs in play are the ones named.
        self.assertEqual(run_batch.effective_llm_models(make_args(smart_a=None, fast_a=None, controller_b="ai")), [])

    def test_only_a_model_seats_spec_needs_the_opt_in(self):
        # As in the JVM: a floor or random seat's model name starts nothing, so it needs no opt-in and is no dev lane.
        a = make_args(smart_a=self.CLI, fast_a=self.CLI, controller_a="floor", controller_b="random")
        self.assertEqual(run_batch.cli_specs(a), [])
        self.assertFalse(run_batch.has_cli_seat(a))
        self.assertEqual(run_batch.cli_specs(make_args(smart_a=self.CLI, fast_a=self.CLI, controller_b="ai")), [self.CLI])
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("CLAUDE_CLI_SEAT", None)
            self.assertIsNone(run_batch.opt_in_refusal(a))
            self.assertIn("CLAUDE_CLI_SEAT=1", run_batch.opt_in_refusal(make_args(smart_a=self.CLI, fast_a=self.CLI,
                                                                                   controller_b="ai")))

    def test_the_cli_settings_are_the_flags_alone(self):
        # Standards section 4: an --env override would run a value the manifest records as "cli-default".
        for k in ("CLAUDE_BRIDGE_EFFORT", "CLAUDE_BRIDGE_EFFORT_SMART", "CLAUDE_BRIDGE_EFFORT_FAST", "CLAUDE_CLI_THINKING_TOKENS"):
            self.assertIn(k, run_batch.CONDITION_ENV_KEYS)
            with self.assertRaises(SystemExit) as cm, mock.patch.dict(os.environ, {"CLAUDE_CLI_SEAT": "1"}):
                run_batch.main(["--seeds", "1", "--exploratory", "--smart-a", self.CLI, "--fast-a", self.CLI,
                                "--controller-b", "ai", "--env", "%s=7" % k])
            self.assertIn(k, str(cm.exception.code))
        # And the shell's value never reaches a batch, whatever its seats.
        with mock.patch.dict(os.environ, {"CLAUDE_BRIDGE_EFFORT_SMART": "low"}), tempfile.TemporaryDirectory() as d:
            self.assertNotIn("CLAUDE_BRIDGE_EFFORT_SMART", run_batch.build_env(make_args(smart_a=self.OR, fast_a=self.OR), 1, False,
                                                                              Path(d)))

    def test_a_claude_cli_seat_is_never_in_a_cited_run_or_a_panel(self):
        args = make_args(smart_a=self.CLI, fast_a=self.CLI, controller_b="ai", exploratory=False)
        err = io.StringIO()
        with self.assertRaises(SystemExit), redirect_stderr(err):
            run_batch.cited_pre_guards(args)
        self.assertIn("development lane", err.getvalue())
        with self.assertRaises(SystemExit) as cm, mock.patch.dict(os.environ, {"CLAUDE_CLI_SEAT": "1"}):
            run_batch.main(["--panel", "mirror", "--budget-usd", "1", "--smart-a", self.CLI, "--fast-a", self.CLI])
        self.assertIn("benchmark", str(cm.exception.code))

    def test_a_claude_cli_batch_pins_its_effort_and_thinking_budget_never_the_shells(self):
        shell = {"CLAUDE_BRIDGE_EFFORT": "max", "CLAUDE_BRIDGE_EFFORT_SMART": "low", "CLAUDE_CLI_THINKING_TOKENS": "999"}
        with mock.patch.dict(os.environ, shell), tempfile.TemporaryDirectory() as d:
            a = make_args(smart_a=self.CLI, fast_a=self.CLI, controller_b="ai", claude_cli_effort="high",
                          claude_cli_thinking_tokens=16000)
            env = run_batch.build_env(a, 1, False, Path(d))
            self.assertEqual((env["CLAUDE_BRIDGE_EFFORT"], env["CLAUDE_BRIDGE_EFFORT_SMART"], env["CLAUDE_BRIDGE_EFFORT_FAST"],
                              env["CLAUDE_CLI_THINKING_TOKENS"]), ("high", "", "", "16000"))
            unset = make_args(smart_a=self.CLI, fast_a=self.CLI, controller_b="ai")
            env = run_batch.build_env(unset, 1, False, Path(d))
            self.assertEqual((env["CLAUDE_BRIDGE_EFFORT"], env["CLAUDE_CLI_THINKING_TOKENS"]), ("", ""))
            cond = run_batch.batch_condition(a, cited=False)
            self.assertEqual((cond["claude_cli_effort"], cond["claude_cli_thinking_tokens"]), ("high", "16000"))
            self.assertEqual(run_batch.batch_condition(unset, cited=False)["claude_cli_thinking_tokens"], "cli-default")
            self.assertIn("claude_cli_effort", [k for k, _, _ in run_batch.condition_diff(cond,
                                                                                         run_batch.batch_condition(unset, False))])
            # Another model's batch has no claude-cli key in its condition.
            other = make_args(smart_a=self.OR, fast_a=self.OR, controller_b="ai")
            self.assertIsNone(run_batch.batch_condition(other, cited=False).get("claude_cli_effort"))

    def test_only_the_flags_set_it_and_lines_keep_it_apart(self):
        with mock.patch.dict(os.environ, {"ANSWER_TOOL": "1", "ANSWER_TOOL_STRICT": "1"}, clear=False), \
                tempfile.TemporaryDirectory() as d:
            off = run_batch.build_env(make_args(), 7100, False, Path(d))
            self.assertEqual((off["ANSWER_TOOL"], off["ANSWER_TOOL_STRICT"], off["NATIVE_TOOLS"]), ("0", "0", "0"))
            on = run_batch.build_env(make_args(answer_tool=True), 7100, False, Path(d))
            # Function calling stays on for the answer even without --memory-tools.
            self.assertEqual((on["ANSWER_TOOL"], on["ANSWER_TOOL_STRICT"], on["NATIVE_TOOLS"]), ("1", "0", "1"))
            strict = run_batch.build_env(make_args(answer_tool=True, answer_tool_strict=True), 7100, False, Path(d))
            self.assertEqual(strict["ANSWER_TOOL_STRICT"], "1")
        for key in ("ANSWER_TOOL", "ANSWER_TOOL_STRICT"):
            p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                                "--env", key + "=1", "--forge-home", "/nonexistent"], capture_output=True, text=True)
            self.assertNotEqual(p.returncode, 0)
            self.assertIn("--text-answers", p.stderr)
        off = run_batch.resume_expectation(make_args())
        on = run_batch.resume_expectation(make_args(answer_tool=True))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))        # predates the stamp
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, answer_tool=True), off))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, answer_tool=True), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), on))
        base = run_batch.batch_condition(make_args(), cited=False)
        tool = run_batch.batch_condition(make_args(answer_tool=True), cited=False)
        self.assertEqual(run_batch.condition_diff(base, tool), [("answer_tool", False, True)])

    def test_a_legacy_directory_of_text_answers_refuses_tool_answers(self):
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7100-1.jsonl", game_line(7100, False))
            legacy = run_batch.legacy_dir_condition(d)
            self.assertEqual(legacy["fields"]["answer_tool"], [False])


class TestOneChat(unittest.TestCase):
    """ONE_CHAT (one conversation per seat) was a measurement arm, deleted on 2026-12-17: no flag sets it, and a
    recorded one-chat game never resumes into a batch."""

    def test_the_flag_is_gone_and_old_lines_stay_apart(self):
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory", "--one-chat",
                            "--forge-home", "/nonexistent"], capture_output=True, text=True)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("unrecognized arguments: --one-chat", p.stderr)
        off = run_batch.resume_expectation(make_args())
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))        # predates the stamp
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, one_chat=False), off))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, one_chat=True), off))


class TestTurnChat(unittest.TestCase):
    """TURN_CHAT (the conversation bounded by the game turn) is its own condition: set only by --turn-chat,
    recorded, and never pooled with stateless or whole-game-chat games."""

    def test_only_the_flag_sets_it_and_lines_keep_it_apart(self):
        with mock.patch.dict(os.environ, {"TURN_CHAT": "1"}, clear=False), tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.build_env(make_args(), 7100, False, Path(d))["TURN_CHAT"], "0")
            self.assertEqual(run_batch.build_env(make_args(turn_chat=True), 7100, False, Path(d))["TURN_CHAT"], "1")
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                            "--env", "TURN_CHAT=1", "--forge-home", "/nonexistent"], capture_output=True, text=True)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("--turn-chat", p.stderr)
        off = run_batch.resume_expectation(make_args())
        on = run_batch.resume_expectation(make_args(turn_chat=True))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, turn_chat=True), off))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, turn_chat=True), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), on))
        base = run_batch.batch_condition(make_args(), cited=False)
        turn = run_batch.batch_condition(make_args(turn_chat=True), cited=False)
        self.assertEqual(run_batch.condition_diff(base, turn), [("turn_chat", False, True)])


class TestLookahead(unittest.TestCase):
    """LOOKAHEAD changes what the seat can do (the `simulate` preview), so it is a condition like
    --rules-tool: set only by --lookahead, scrubbed from the ambient environment, recorded in the
    manifest and checked against each game line's `lookahead` stamp."""

    def test_only_the_flag_sets_it(self):
        with mock.patch.dict(os.environ, {"LOOKAHEAD": "1"}, clear=False), tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.build_env(make_args(), 7100, False, Path(d))["LOOKAHEAD"], "0")
            self.assertEqual(run_batch.build_env(make_args(lookahead=True), 7100, False, Path(d))["LOOKAHEAD"], "1")
        for kv in ("LOOKAHEAD=1", "NATIVE_TOOLS=1"):
            p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                                "--env", kv, "--forge-home", "/nonexistent"],
                               capture_output=True, text=True)
            with self.subTest(env=kv):
                self.assertNotEqual(p.returncode, 0)
                self.assertIn("--lookahead", p.stderr)

    def test_game_lines_and_manifests_keep_it_apart(self):
        off = run_batch.resume_expectation(make_args())
        on = run_batch.resume_expectation(make_args(lookahead=True))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))       # predates the stamp
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, lookahead=True), off))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False, lookahead=True), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), on))
        base = run_batch.batch_condition(make_args(), cited=False)
        la = run_batch.batch_condition(make_args(lookahead=True), cited=False)
        self.assertEqual(run_batch.condition_diff(base, la), [("lookahead", False, True)])
        # A manifest from before the flag recorded it as `--env LOOKAHEAD=1`; resuming it with the
        # flag is the same condition, and without the flag it is not.
        old = dict(base, env_overrides={"LOOKAHEAD": "1"})
        del old["lookahead"]
        self.assertEqual(run_batch.condition_diff(old, la), [])
        self.assertEqual(run_batch.condition_diff(old, base), [("lookahead", True, False)])

    def test_resume_refuses_every_directory_that_mixes_or_contradicts_lookahead(self):
        # The rule: a line's lookahead is its stamp, or, unstamped (before 2026-10-13), what a
        # pre-flag manifest recorded (--env LOOKAHEAD=1), else off. A
        # directory resumes only when every line and the manifest agree with the request; a
        # pre-flag manifest that recorded nothing is overruled only by lines all stamped alike.
        base = run_batch.batch_condition(make_args(), cited=False)
        la = run_batch.batch_condition(make_args(lookahead=True), cited=False)
        pre = {k: v for k, v in base.items() if k != "lookahead"}
        manifests = {"none": None, "key=off": base, "key=on": la, "pre-flag": pre,
                     "pre-flag+env": dict(pre, env_overrides={"LOOKAHEAD": "1"})}
        U, T, F = {}, {"lookahead": True}, {"lookahead": False}
        lines = {"zero": [], "U": [U], "T": [T], "F": [F], "U+T": [U, T], "U+F": [U, F], "T+F": [T, F]}
        # (manifest, lines) -> (resumes off, resumes on)
        expect = {
            "none":         {"zero": (1, 1), "U": (1, 0), "T": (0, 1), "F": (1, 0), "U+T": (0, 0), "U+F": (1, 0), "T+F": (0, 0)},
            "key=off":      {"zero": (1, 0), "U": (1, 0), "T": (0, 0), "F": (1, 0), "U+T": (0, 0), "U+F": (1, 0), "T+F": (0, 0)},
            "key=on":       {"zero": (0, 1), "U": (0, 0), "T": (0, 1), "F": (0, 0), "U+T": (0, 0), "U+F": (0, 0), "T+F": (0, 0)},
            "pre-flag":     {"zero": (1, 0), "U": (1, 0), "T": (0, 1), "F": (1, 0), "U+T": (0, 0), "U+F": (1, 0), "T+F": (0, 0)},
            "pre-flag+env": {"zero": (0, 1), "U": (0, 1), "T": (0, 1), "F": (0, 0), "U+T": (0, 1), "U+F": (0, 0), "T+F": (0, 0)},
        }
        for mname, manifest in manifests.items():
            for lname, recs in lines.items():
                with tempfile.TemporaryDirectory() as d:
                    if manifest is not None:
                        run_batch.write_manifest(d, manifest, seeds=[7100], pairs=False, jobs=1)
                    for i, extra in enumerate(recs):
                        write_game(d, "game-%d-1000.jsonl" % (7100 + i), game_line(7100 + i, False, **extra))
                    got = tuple(int("lookahead" not in (run_batch.check_resume_condition(d, c, cited=False) or ""))
                                for c in (base, la))
                    with self.subTest(manifest=mname, lines=lname):
                        self.assertEqual(got, expect[mname][lname])

    def test_unstamped_lines_of_a_pre_flag_lookahead_batch_count_as_done(self):
        # A batch run with --env LOOKAHEAD=1 before the flag: its unstamped lines ran with the
        # preview on, so resuming under --lookahead must not replay them.
        args = make_args(lookahead=True)
        args.unstamped_lookahead = run_batch.unstamped_lookahead(
            {"condition": {"env_overrides": {"LOOKAHEAD": "1"}}})
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), run_batch.resume_expectation(args)))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), run_batch.resume_expectation(make_args(lookahead=True))))


class TestPlanExecuteAndTierFastTypes(unittest.TestCase):
    """PLAN_EXECUTE and TIER_FAST_TYPES change how the seat plays (issue #117): the harness plays a
    step of the plan, or a decision type moves off the reasoning tier. Both are conditions like
    --lookahead: set only by their flags, scrubbed from the ambient environment, recorded in the
    manifest and checked against each game line's own stamp."""

    def test_only_the_flags_set_them(self):
        with mock.patch.dict(os.environ, {"PLAN_EXECUTE": "1", "TIER_FAST_TYPES": "targets"},
                             clear=False), tempfile.TemporaryDirectory() as d:
            env = run_batch.build_env(make_args(), 7100, False, Path(d))
            self.assertEqual(env["TIER_FAST_TYPES"], "")   # ambient value scrubbed
            on = run_batch.build_env(make_args(tier_fast_types="targets,target"), 7100, False, Path(d))
            self.assertEqual(on["TIER_FAST_TYPES"], "target,targets")  # normalized
        for kv in ("TIER_FAST_TYPES=targets",):
            p = subprocess.run([sys.executable, str(RUN_BATCH), "--seeds", "7100", "--exploratory",
                                "--env", kv, "--forge-home", "/nonexistent"],
                               capture_output=True, text=True)
            with self.subTest(env=kv):
                self.assertNotEqual(p.returncode, 0)
                self.assertIn("--tier-fast-types", p.stderr)

    def test_game_lines_and_manifests_keep_them_apart(self):
        off = run_batch.resume_expectation(make_args())
        on = run_batch.resume_expectation(make_args(plan_execute=True, tier_fast_types="target,targets"))
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), off))            # pre-stamp line
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, plan_execute=True), off))
        self.assertTrue(run_batch.game_line_matches(
            game_line(1, False, plan_execute=True, tier_fast_types="target,targets"), on))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), on))
        self.assertFalse(run_batch.game_line_matches(
            game_line(1, False, tier_fast_types="target"), on))  # wrong type set
        base = run_batch.batch_condition(make_args(), cited=False)
        sw = run_batch.batch_condition(make_args(plan_execute=True, tier_fast_types="targets,target"),
                                       cited=False)
        self.assertEqual(run_batch.condition_diff(base, sw),
                         [("plan_execute", False, True),
                          ("tier_fast_types", "", "target,targets")])
        # A manifest from before the flags recorded them as `--env`; the same values under the flags
        # are the same condition, and without the flags they are not.
        old = dict(base, env_overrides={"PLAN_EXECUTE": "1", "TIER_FAST_TYPES": "Targets, target"})
        del old["plan_execute"]
        del old["tier_fast_types"]
        self.assertEqual(run_batch.condition_diff(old, sw), [])
        self.assertEqual(run_batch.condition_diff(old, base),
                         [("plan_execute", True, False),
                          ("tier_fast_types", "target,targets", "")])

    def test_unstamped_lines_of_a_pre_flag_batch_count_as_done(self):
        # A batch run with `--env PLAN_EXECUTE=1 TIER_FAST_TYPES=...` before the flags: its unstamped
        # lines ran with them on, so resuming under the flags must not replay its finished games.
        manifest = {"condition": {"env_overrides": {"PLAN_EXECUTE": "1", "TIER_FAST_TYPES": "targets"}}}
        args = make_args(plan_execute=True, tier_fast_types="targets")
        args.unstamped_plan_execute = run_batch.unstamped_play_switch(manifest, "plan_execute",
                                                                      "PLAN_EXECUTE")
        args.unstamped_tier_fast_types = run_batch.unstamped_play_switch(manifest, "tier_fast_types",
                                                                         "TIER_FAST_TYPES")
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), run_batch.resume_expectation(args)))
        # Without a pre-flag manifest that proves the value, an unstamped line is not this batch's.
        self.assertFalse(run_batch.game_line_matches(
            game_line(1, False), run_batch.resume_expectation(
                make_args(plan_execute=True, tier_fast_types="targets"))))

    def test_tier_fast_types_is_normalized(self):
        self.assertEqual(run_batch.normalize_tier_fast_types("Targets, target ,targets"), "target,targets")
        self.assertEqual(run_batch.normalize_tier_fast_types(None), "")
        self.assertEqual(run_batch.normalize_tier_fast_types("  "), "")


class TestResumeIdentity(unittest.TestCase):
    """A game line counts as 'already done' only under this batch's condition."""

    def test_expectation_matches_baseline_and_legacy_lines(self):
        exp = run_batch.resume_expectation(make_args())
        self.assertTrue(run_batch.game_line_matches(game_line(1, False), exp))
        # Unset is v4-faithful: a v1-compat line or a pre-profile line is a different condition.
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, context_profile=None), exp))
        self.assertFalse(run_batch.game_line_matches(
            game_line(1, False, context_profile="v1-compat", memory_tools=False), exp))
        v1 = run_batch.resume_expectation(make_args(context_profile="v1-compat"))
        self.assertTrue(run_batch.game_line_matches(
            game_line(1, False, context_profile="v1-compat", memory_tools=False), v1))
        self.assertFalse(run_batch.game_line_matches(
            game_line(1, False, context_profile="v2-memory", memory_tools=False), exp))
        self.assertFalse(run_batch.game_line_matches(
            game_line(1, False, context_profile="v1-compat", memory_tools=True), exp))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False, smart_a="opus"), exp))

    def test_native_tools_is_the_default_protocol_and_its_own_condition(self):
        OR = "openrouter:deepseek/deepseek-v4.1-flash"
        # Tools + a backend with function calling -> native, unless --text-tools opts out.
        self.assertTrue(run_batch.native_tools_requested(make_args(memory_tools=True, smart_a=OR)))
        self.assertFalse(run_batch.native_tools_requested(make_args(memory_tools=True, smart_a=OR, text_tools=True)))
        self.assertFalse(run_batch.native_tools_requested(make_args(memory_tools=False, smart_a=OR)))
        self.assertFalse(run_batch.native_tools_requested(make_args(memory_tools=True, smart_a="haiku")))
        self.assertFalse(run_batch.native_tools_requested(make_args(memory_tools=True, smart_a=OR, controller_a="floor")))
        self.assertTrue(run_batch.native_tools_requested(
            make_args(memory_tools=True, smart_a="haiku", controller_a="ai", smart_b=OR, controller_b="llm")))
        # Each tier decides alone: a CLI smart tier with an openrouter fast tier still calls natively.
        self.assertTrue(run_batch.native_tools_requested(make_args(memory_tools=True, smart_a="haiku", fast_a=OR)))

        text = run_batch.resume_expectation(make_args(context_profile="v4-faithful", memory_tools=True))
        native = run_batch.resume_expectation(make_args(context_profile="v4-faithful", memory_tools=True,
                                                        native_tools=True))
        text_line = game_line(1, False, context_profile="v4-faithful", memory_tools=True, native_tools=False)
        old_line = game_line(1, False, context_profile="v4-faithful", memory_tools=True)   # predates the field
        native_line = game_line(1, False, context_profile="v4-faithful", memory_tools=True, native_tools=True)
        self.assertTrue(run_batch.game_line_matches(text_line, text))
        self.assertTrue(run_batch.game_line_matches(old_line, text))
        self.assertFalse(run_batch.game_line_matches(native_line, text))
        self.assertTrue(run_batch.game_line_matches(native_line, native))
        self.assertFalse(run_batch.game_line_matches(old_line, native))
        self.assertEqual(run_batch.condition_diff({"memory_tools": True}, {"memory_tools": True, "native_tools": False}), [])
        self.assertEqual(run_batch.condition_diff({"memory_tools": True}, {"memory_tools": True, "native_tools": True}),
                         [("native_tools", False, True)])

    def test_expectation_under_memory_tools_rejects_baseline_lines(self):
        exp = run_batch.resume_expectation(make_args(context_profile="v2-memory", memory_tools=True))
        self.assertFalse(run_batch.game_line_matches(game_line(1, False), exp))
        self.assertFalse(run_batch.game_line_matches(
            game_line(1, False, context_profile="v2-memory", memory_tools=False), exp))
        self.assertTrue(run_batch.game_line_matches(
            game_line(1, False, context_profile="v2-memory", memory_tools=True), exp))

    def test_plan_combos_replays_foreign_condition_and_skips_own(self):
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7100-1000.jsonl",
                       game_line(7100, False, context_profile="v2-memory", memory_tools=True))
            write_game(d, "game-7100-1001.jsonl",
                       game_line(7100, True, context_profile="v4-faithful", memory_tools=False))
            write_game(d, "game-7101-1000.jsonl", {"t": "decision", "seat": "Identity-A"})
            combos = [(7100, False), (7100, True), (7101, False)]
            baseline = run_batch.resume_expectation(make_args())
            todo, skipped, foreign = run_batch.plan_combos(d, combos, baseline)
            self.assertEqual(skipped, [(7100, True)])
            self.assertEqual(foreign, [(7100, False)])
            self.assertEqual(todo, [(7100, False), (7101, False)])
            memtools = run_batch.resume_expectation(
                make_args(context_profile="v2-memory", memory_tools=True))
            todo, skipped, foreign = run_batch.plan_combos(d, combos, memtools)
            self.assertEqual(skipped, [(7100, False)])
            self.assertEqual(foreign, [(7100, True)])
            self.assertEqual(todo, [(7100, True), (7101, False)])
            # Legacy behaviour (no expectation) still skips any game line.
            self.assertTrue(run_batch.has_game_line(d, 7100, False))
            self.assertFalse(run_batch.has_game_line(d, 7101, False))


    def test_a_game_that_lost_decisions_to_a_dead_bridge_is_set_aside_and_replayed(self):
        # Issue #369: panel_score.py and rating.py refuse such a game and say "replay it"; a resume must do so,
        # for a line that carries the count and for one from before it whose log shows the 402s.
        log_402 = "".join("[OPENROUTER Seat/smart] HTTP 402: credits\n"
                          "[Seat] [BRIDGE Seat/smart] no reply (attempt %d/3) -> restarting session\n" % n
                          for n in (2, 3)) + "[OPENROUTER Seat/smart] HTTP 402: credits\n"
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7100-1000.jsonl", game_line(7100, False, bridge_down_decisions_a=3,
                                                            bridge_down_decisions_b=0))
            write_game(d, "game-7100-1001.jsonl", game_line(7100, True, bridge_down_decisions_a=0,
                                                            bridge_down_decisions_b=0))
            Path(d, "game-7100-0.log").write_text("the dead game's log\n")
            Path(d, "game-7100-1.log").write_text("[EVAL] jsonl game-7100-1001.jsonl\nthe healthy game's log\n")
            write_game(d, "game-7101-1000.jsonl", game_line(7101, False))         # before the field: the 402 run
            Path(d, "game-7101-0.log").write_text(log_402)
            write_game(d, "game-7101-1001.jsonl", game_line(7101, True))          # before it, model answered nothing
            Path(d, "game-7101-1.log").write_text(log_402.replace("HTTP 402: credits", "non-answer -> bridge-down"))
            combos = [(7100, False), (7100, True), (7101, False), (7101, True)]
            todo, skipped, foreign = run_batch.plan_combos(d, combos, run_batch.resume_expectation(make_args()))
            self.assertEqual((todo, skipped, foreign), ([(7100, False), (7101, False)], [(7100, True), (7101, True)], []))
            self.assertEqual(run_batch.set_aside_dead_bridge(d, 7100, True), [], "a healthy game stays")
            moved = run_batch.set_aside_dead_bridge(d, 7100, False)
            self.assertEqual(sorted(moved), ["bridgedown-swap0-game-7100-1000.jsonl", "bridgedown-swap0-game-7100-1000.log"])
            self.assertTrue(Path(d, run_batch.CRASHED_DIR, "bridgedown-swap0-game-7100-1000.jsonl").is_file(),
                            "kept, never deleted")
            self.assertTrue(Path(d, "game-7100-1001.jsonl").is_file())
            self.assertEqual(sorted(run_batch.set_aside_dead_bridge(d, 7101, False)),
                             ["bridgedown-swap0-game-7101-1000.jsonl", "bridgedown-swap0-game-7101-1000.log"])
            # The replay died the same way: its set-aside names do not collide with the first.
            write_game(d, "game-7100-2000.jsonl", game_line(7100, False, bridge_down_decisions_a=1,
                                                            bridge_down_decisions_b=0))
            Path(d, "game-7100-0.log").write_text("the replay's log\n")
            self.assertEqual(sorted(run_batch.set_aside_dead_bridge(d, 7100, False)),
                             ["bridgedown-swap0-game-7100-2000.jsonl", "bridgedown-swap0-game-7100-2000.log"])
            self.assertEqual(Path(d, run_batch.CRASHED_DIR, "bridgedown-swap0-game-7100-1000.log").read_text(),
                             "the dead game's log\n")

    def test_a_game_lost_to_the_context_limit_is_replayed_under_its_own_reason(self):
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7400-1000.jsonl", game_line(7400, False, context_limit_decisions_a=1,
                                                            context_limit_decisions_b=0))
            write_game(d, "game-7400-1001.jsonl", game_line(7400, True, context_limit_decisions_a=0))
            write_game(d, "game-7401-1000.jsonl", game_line(7401, False))
            expect = run_batch.resume_expectation(make_args())
            self.assertEqual(run_batch.combo_status(d, 7400, False, expect), "dead")
            self.assertEqual(run_batch.dead_reason(d, 7400, False, expect), "context-limit")
            self.assertEqual(run_batch.combo_status(d, 7400, True, expect), "ok")
            self.assertEqual(run_batch.combo_status(d, 7401, False, expect), "ok")

    def test_a_game_whose_log_failed_to_write_is_set_aside_and_replayed(self):
        # Issue #427: aggregate.unscorable refuses a cut-log game, so a resume plays it again like a dead-bridge one.
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7300-1000.jsonl", game_line(7300, False, eval_log_write_failed=True))
            write_game(d, "game-7300-1001.jsonl", game_line(7300, True, eval_log_write_failed=False))
            Path(d, "game-7300-0.log").write_text("the cut game's log\n")
            expect = run_batch.resume_expectation(make_args())
            self.assertEqual(run_batch.combo_status(d, 7300, False, expect), "dead")
            self.assertEqual(run_batch.combo_status(d, 7300, True, expect), "ok")
            todo, skipped, foreign = run_batch.plan_combos(d, [(7300, False), (7300, True)], expect)
            self.assertEqual((todo, skipped, foreign), ([(7300, False)], [(7300, True)], []))
            self.assertEqual(run_batch.set_aside_dead_bridge(d, 7300, True), [], "a whole log stays")
            self.assertEqual(sorted(run_batch.set_aside_dead_bridge(d, 7300, False)),
                             ["bridgedown-swap0-game-7300-1000.jsonl", "bridgedown-swap0-game-7300-1000.log"])

    def test_the_file_judged_dead_is_the_one_set_aside_and_its_status_is_under_the_runs_condition(self):
        # Round-4 review of #374: two old game files of one combo and one log naming the second; only the second is
        # dead and moved. A dead game under the run's condition beside a healthy one of another is bridge-down, not
        # a condition mismatch.
        log_402 = "[EVAL] jsonl game-7200-2000.jsonl\n" + "".join(
            "[OPENROUTER Seat/smart] HTTP 402: credits\n"
            "[Seat] [BRIDGE Seat/smart] no reply (attempt %d/3) -> restarting session\n" % n for n in (2, 3)) \
            + "[OPENROUTER Seat/smart] HTTP 402: credits\n"
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7200-1000.jsonl", game_line(7200, False))
            write_game(d, "game-7200-2000.jsonl", game_line(7200, False))
            Path(d, "game-7200-0.log").write_text(log_402)
            moved = run_batch.set_aside_dead_bridge(d, 7200, False)
            self.assertEqual(sorted(moved), ["bridgedown-swap0-game-7200-2000.jsonl", "bridgedown-swap0-game-7200-2000.log"])
            self.assertTrue(Path(d, "game-7200-1000.jsonl").is_file(), "the healthy file stays")
        with tempfile.TemporaryDirectory() as d:
            # A dead game with no log of its own: only its file moves, never the other seat order's log.
            write_game(d, "game-7201-1000.jsonl", game_line(7201, False, bridge_down_decisions_a=1,
                                                            bridge_down_decisions_b=0))
            Path(d, "game-7201-0.log").write_text("[EVAL] jsonl game-7201-5000.jsonl\nanother game's log\n")
            self.assertEqual(run_batch.set_aside_dead_bridge(d, 7201, False), ["bridgedown-swap0-game-7201-1000.jsonl"])
            self.assertTrue(Path(d, "game-7201-0.log").is_file(), "another game's log stays")
        with tempfile.TemporaryDirectory() as d:
            # A resume under one condition never moves another condition's dead game.
            write_game(d, "game-7202-1000.jsonl", game_line(7202, False, context_profile="v2-memory", memory_tools=True,
                                                            bridge_down_decisions_a=1, bridge_down_decisions_b=0))
            self.assertEqual(run_batch.set_aside_dead_bridge(d, 7202, False, run_batch.resume_expectation(make_args())),
                             [])
            self.assertTrue(Path(d, "game-7202-1000.jsonl").is_file())
        expect = run_batch.resume_expectation(make_args())
        with tempfile.TemporaryDirectory() as d:
            self.assertEqual(run_batch.combo_status(d, 7300, False, expect), "missing")
            write_game(d, "game-7300-1000.jsonl", game_line(7300, False, context_profile="v2-memory", memory_tools=True,
                                                            bridge_down_decisions_a=0, bridge_down_decisions_b=0))
            self.assertEqual(run_batch.combo_status(d, 7300, False, expect), "foreign")
            write_game(d, "game-7300-2000.jsonl", game_line(7300, False, bridge_down_decisions_a=2,
                                                            bridge_down_decisions_b=0))
            self.assertEqual(run_batch.combo_status(d, 7300, False, expect), "dead")
            write_game(d, "game-7300-3000.jsonl", game_line(7300, False, bridge_down_decisions_a=0,
                                                            bridge_down_decisions_b=0))
            self.assertEqual(run_batch.combo_status(d, 7300, False, expect), "ok")

class TestManifest(unittest.TestCase):

    def test_manifest_written_once_and_invocations_appended(self):
        with tempfile.TemporaryDirectory() as d:
            cond = run_batch.batch_condition(make_args(), cited=False)
            self.assertIsNone(run_batch.load_manifest(d))
            run_batch.write_manifest(d, cond, seeds=[7100, 7101], pairs=True, jobs=1, argv=["x"])
            run_batch.write_manifest(d, cond, seeds=[7102], pairs=True, jobs=1, argv=["y"])
            m = run_batch.load_manifest(d)
            self.assertEqual(m["schema"], run_batch.MANIFEST_SCHEMA)
            self.assertEqual(m["condition"], cond)
            self.assertEqual([i["seeds"] for i in m["invocations"]], [[7100, 7101], [7102]])
            self.assertEqual(set(run_batch.CONDITION_KEYS) - set(cond), set())

    def test_resume_same_condition_ok_different_condition_refused(self):
        with tempfile.TemporaryDirectory() as d:
            cond = run_batch.batch_condition(make_args(), cited=False)
            run_batch.write_manifest(d, cond, seeds=[7100], pairs=True, jobs=1)
            self.assertIsNone(run_batch.check_resume_condition(d, dict(cond), cited=False))
            for change in (dict(memory_tools=True), dict(context_profile="v2-memory"),
                           dict(smart_a="opus"), dict(controller_b="ai"),
                           dict(forced_env=dict(make_args().forced_env, CHECKPOINT_SHA="abc")),
                           dict(env=["CTX_RECENT_EVENTS=3"]), dict(cap_minutes=30.0)):
                other = run_batch.batch_condition(make_args(**change), cited=False)
                msg = run_batch.check_resume_condition(d, other, cited=False)
                with self.subTest(change=change):
                    self.assertIsNotNone(msg)
                    self.assertIn("different condition", msg)
                    key = next(k for k, _, _ in run_batch.condition_diff(cond, other))
                    self.assertIn(key, msg)
            # Extending the seed set is not a condition change.
            self.assertIsNone(run_batch.check_resume_condition(d, dict(cond), cited=True))
            # A cited invocation into an exploratory dir IS a condition change.
            cited_cond = run_batch.batch_condition(make_args(), cited=True)
            self.assertIn("discipline", run_batch.check_resume_condition(d, cited_cond, True))

    def test_corrupt_manifest_is_an_error_not_a_pass(self):
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / run_batch.MANIFEST_NAME).write_text("{not json", encoding="utf-8")
            with self.assertRaises(run_batch.ManifestError):
                run_batch.check_resume_condition(d, {}, cited=False)
            (Path(d) / run_batch.MANIFEST_NAME).write_text('{"schema": "other"}', encoding="utf-8")
            with self.assertRaises(run_batch.ManifestError):
                run_batch.check_resume_condition(d, {}, cited=False)

    def test_legacy_dir_without_manifest_is_compared_on_its_game_lines(self):
        with tempfile.TemporaryDirectory() as d:
            # Empty dir: nothing to contradict.
            self.assertIsNone(run_batch.check_resume_condition(
                d, run_batch.batch_condition(make_args(), False), cited=True))
            write_game(d, "game-7100-1000.jsonl",
                       game_line(7100, False, context_profile="v2-memory", memory_tools=True,
                                 checkpoint_sha="unknown", discipline="exploratory"))
            baseline = run_batch.batch_condition(make_args(), cited=False)
            msg = run_batch.check_resume_condition(d, baseline, cited=False)
            self.assertIsNotNone(msg)
            self.assertIn("context_profile", msg)
            self.assertIn("memory_tools", msg)
            same = run_batch.batch_condition(
                make_args(context_profile="v2-memory", memory_tools=True), cited=False)
            self.assertIsNone(run_batch.check_resume_condition(d, same, cited=False))

    def test_legacy_text_grammar_dir_refuses_native_games(self):
        OR = "openrouter:deepseek/deepseek-v4.1-flash"
        with tempfile.TemporaryDirectory() as d:
            # Written before native_tools existed: a memory-tools game that ran the text grammar.
            write_game(d, "game-7100-1000.jsonl",
                       game_line(7100, False, context_profile="v4-faithful", memory_tools=True, rules_tool=False,
                                 smart_a=OR, fast_a=OR, checkpoint_sha="unknown", discipline="exploratory"))
            kw = dict(context_profile="v4-faithful", memory_tools=True, smart_a=OR, fast_a=OR)
            native = make_args(**kw)
            native.native_tools = run_batch.native_tools_requested(native)
            self.assertTrue(native.native_tools)
            msg = run_batch.check_resume_condition(d, run_batch.batch_condition(native, cited=False), cited=False)
            self.assertIsNotNone(msg)
            self.assertIn("native_tools", msg)
            text = make_args(text_tools=True, **kw)
            text.native_tools = run_batch.native_tools_requested(text)
            self.assertIsNone(run_batch.check_resume_condition(d, run_batch.batch_condition(text, cited=False), cited=False))

    def test_unverifiable_legacy_dir_refused_for_cited_warned_for_exploratory(self):
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7100-1000.jsonl", game_line(7100, False))
            cond = run_batch.batch_condition(make_args(), cited=False)
            self.assertIsNone(run_batch.check_resume_condition(d, cond, cited=False))
            cited = run_batch.batch_condition(make_args(), cited=True)
            # discipline is not on legacy lines, so only verifiability blocks it.
            msg = run_batch.check_resume_condition(d, cited, cited=True)
            self.assertIsNotNone(msg)
            self.assertIn("cannot be verified", msg)


def panel_args(**kw):
    base = dict(panel="mirror", panel_file=str(run_batch.PANEL_FILE), panel_cells=None, no_control=False,
                sanity_arms=False, budget_usd=5.0, seeds=None, deck=None, deck_a=None, deck_b=None,
                controller_a="llm", controller_b=None, smart_a="openrouter:deepseek/deepseek-v4.1-flash",
                fast_a="openrouter:deepseek/deepseek-v4.1-flash", out="/tmp/panel-root", exploratory=False,
                memory_tools=True, lookahead=True)
    base.update(kw)
    return make_args(**base)


class TestPanelLaunch(unittest.TestCase):
    def test_the_mirror_panel_plans_one_pilot_block_per_deck_against_the_forge_ai(self):
        root, plan = run_batch.plan_panel(panel_args())
        self.assertEqual(len(plan), 16)
        self.assertTrue(all(kind == "pilot" for kind, _, _ in plan))
        for _, cid, a in plan:
            self.assertEqual(a.deck_a, a.deck_b)
            self.assertTrue(a.deck_a.endswith("/eval/decks/%s.txt" % cid))
            self.assertEqual((a.controller_b, a.smart_b, a.controller_a), ("ai", None, "llm"))
            self.assertEqual(a.seeds, list(range(7800, 7850)))
            self.assertTrue(a.pairs)
            self.assertEqual(a.out, str(root / cid))
            self.assertEqual(a.budget_root, str(root))
            self.assertIsNone(a.cross_pin)

    def test_an_exploratory_panel_is_the_smoke_test_and_says_it_never_scores_valid(self):
        # Audit 11 item 6: acceptance's scoring stage smoke-tests a panel with --exploratory, so it is not refused;
        # the launch says its games are stamped exploratory and panel_score scores them EXPLORATORY, never VALID.
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            root, plan = run_batch.plan_panel(panel_args(exploratory=True))
        self.assertEqual(len(plan), 16)
        self.assertIn("EXPLORATORY", err.getvalue())
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            run_batch.plan_panel(panel_args())
        self.assertNotIn("EXPLORATORY", err.getvalue())

    def test_the_cross_panel_adds_a_control_on_four_times_the_seeds(self):
        root, plan = run_batch.plan_panel(panel_args(panel="cross", seeds=[7800, 7801]))
        self.assertEqual([k for k, _, _ in plan[:2]], ["pilot", "control"])
        self.assertEqual(len(plan), 32)
        _, cid, pilot = plan[0]
        _, _, control = plan[1]
        self.assertEqual(cid, "ant-storm__vs__elves")
        self.assertEqual(pilot.cross_pin, tuple(d["sha12"] for d in json.loads(
            run_batch.PANEL_FILE.read_text())["deck_pool"] if d["name"] in ("ant-storm", "elves")))
        self.assertEqual((control.controller_a, control.controller_b, control.smart_a), ("ai", "ai", None))
        self.assertEqual(control.seeds, list(range(7800, 7808)))
        self.assertEqual(control.out, str(root / (cid + "__control")))
        self.assertEqual(len(run_batch.plan_panel(panel_args(panel="cross", no_control=True))[1]), 16)

    def test_seeds_outside_the_published_list_are_refused(self):
        with self.assertRaises(SystemExit):
            run_batch.plan_panel(panel_args(seeds=[7799, 7800]))

    def test_a_panel_fixes_the_decks_and_the_opponent(self):
        for kw in ({"deck": "/tmp/x.txt"}, {"controller_b": "random"}, {"smart_b": "haiku"}):
            with self.assertRaises(SystemExit):
                run_batch.plan_panel(panel_args(**kw))

    def test_an_llm_pilot_launches_only_under_the_pinned_pilot_condition(self):
        for kw in ({"memory_tools": False}, {"lookahead": False}, {"rules_tool": True}, {"two_tier": True},
                   {"turn_chat": True}, {"context_profile": "v2-memory"}, {"text_answers": True}):
            with self.subTest(**kw), self.assertRaises(SystemExit), mock.patch("sys.stderr"):
                run_batch.plan_panel(panel_args(**kw))
        # A sanity-arm pilot (no model) has no pilot condition to meet.
        self.assertEqual(len(run_batch.plan_panel(panel_args(controller_a="floor", memory_tools=False))[1]), 16)

    def test_a_subset_of_cells_can_be_launched(self):
        _, plan = run_batch.plan_panel(panel_args(panel_cells="burn,elves"))
        self.assertEqual([cid for _, cid, _ in plan], ["burn", "elves"])
        with self.assertRaises(SystemExit):
            run_batch.plan_panel(panel_args(panel_cells="burn,nope"))

    def test_panels_and_sanity_arms_refuse_to_launch_without_a_budget(self):
        for extra in (["--panel", "mirror"], ["--seeds", "7800", "--sanity-arms"]):
            p = subprocess.run([sys.executable, str(RUN_BATCH)] + extra + ["--forge-home", "/nonexistent"],
                               capture_output=True, text=True)
            self.assertEqual(p.returncode, 2, p.stderr)
            self.assertIn("--budget-usd", p.stderr)

    def test_seeds_stay_required_outside_a_panel(self):
        p = subprocess.run([sys.executable, str(RUN_BATCH), "--forge-home", "/nonexistent"],
                           capture_output=True, text=True)
        self.assertEqual(p.returncode, 2)
        self.assertIn("--seeds is required", p.stderr)


class TestHeldoutPanelLaunch(unittest.TestCase):
    """STR-HELDOUT's seeds are the final exam: only panels-heldout-v1.json opens them, only with --open-heldout, and
    every launch that starts a game leaves a line in the tracked log."""
    SPEC = "openrouter:deepseek/deepseek-v4.1-flash"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)
        self.log = self.dir / "openings.jsonl"
        self.log.write_text("")
        patch = mock.patch.object(run_batch.panel_score, "OPENINGS_LOG", self.log)
        patch.start()
        self.addCleanup(patch.stop)

    def args(self, **kw):
        kw.setdefault("panel_file", str(run_batch.panel_score.HELDOUT_PANEL_FILE))
        return panel_args(**dict({"out": str(self.dir / "run")}, **kw))

    def refusal(self, **kw):
        err = io.StringIO()
        with contextlib.redirect_stderr(err), self.assertRaises(SystemExit) as cm:
            run_batch.plan_panel(self.args(**kw))
        self.assertEqual(cm.exception.code, 2)
        return err.getvalue()

    def lines(self):
        return [json.loads(l) for l in self.log.read_text().splitlines()]

    def test_the_panel_is_refused_without_the_flag_for_the_pilot_and_for_a_sanity_arm_pilot(self):
        for kw in ({}, {"controller_a": "floor"}, {"controller_a": "random", "exploratory": True},
                   {"seeds": [30000], "panel_cells": "burn"}):
            with self.subTest(**kw):
                why = self.refusal(**kw)
                self.assertIn("final exam", why)
                self.assertIn("--open-heldout", why)

    def test_with_the_flag_it_plans_the_sixteen_mirror_cells_and_writes_no_log(self):
        _, plan = run_batch.plan_panel(self.args(open_heldout=True))
        self.assertEqual(len(plan), 16)
        for kind, cid, a in plan:
            self.assertEqual((kind, a.seeds, a.pairs, a.controller_b), ("pilot", list(range(30000, 30050)), True, "ai"))
            self.assertIs(run_batch.sanity_arm_args(a, "random", a.out).opening, plan[0][2].opening)   # one launch
        self.assertEqual(self.lines(), [])

    def test_no_other_panel_file_opens_reserved_seeds_even_with_the_flag(self):
        doc = json.loads(run_batch.panel_score.HELDOUT_PANEL_FILE.read_text())
        copy_ = self.dir / "mine.json"
        for name, seeds, control in (("other seeds", "30050..30099", None), ("mining seeds", "20000..20003", None),
                                     ("control only", "7800..7801", "30000..30003")):
            mirror = dict(doc["panels"]["mirror"], seeds=seeds)
            if control:
                mirror["control"] = {"seeds": control}
            copy_.write_text(json.dumps(dict(doc, panels={"mirror": mirror})))
            for flag in (False, True):
                with self.subTest(name, flag=flag):
                    self.assertIn("panels-heldout-v1.json", self.refusal(panel_file=str(copy_), open_heldout=flag))

    def test_the_flag_is_refused_where_there_is_nothing_to_open(self):
        self.assertIn("--open-heldout", self.refusal(panel_file=str(run_batch.PANEL_FILE), open_heldout=True))
        with self.assertRaises(SystemExit) as cm:
            run_batch.main(["--seeds", "30000", "--open-heldout", "--controller-a", "floor", "--controller-b", "ai"])
        self.assertIn("--open-heldout", str(cm.exception))

    def launch(self, out="run", **kw):
        """run_panel over two cells and one seed with the JVM stubbed: (games played, what was printed)."""
        (self.dir / "forge").mkdir(exist_ok=True)
        (self.dir / "forge" / "run-llm-headless.sh").write_text("#!/bin/sh\n")
        argv = ["--panel", "mirror", "--panel-file", str(run_batch.panel_score.HELDOUT_PANEL_FILE), "--open-heldout",
                "--panel-cells", "burn,elves", "--seeds", "30000", "--budget-usd", "1", "--from-checkout",
                "--forge-home", str(self.dir / "forge"), "--out", str(self.dir / out), "--memory-tools", "--lookahead",
                "--jobs", "2"]
        for k, v in dict({"controller-a": "llm", "smart-a": self.SPEC, "fast-a": self.SPEC}, **kw).items():
            argv += ["--" + k, v] if v else []
        played = []

        def play(a, seed, swap, out_dir):
            self.assertTrue(self.lines(), "the opening is on record before its first game starts")
            played.append((Path(out_dir).name, seed, swap))
            return seed, swap, "ok", 0

        def finalize(a, cited):
            a.forced_env = make_args().forced_env
        with mock.patch.object(run_batch, "finalize_provenance_and_cap", side_effect=finalize), \
                mock.patch.object(run_batch, "preflight_openrouter"), \
                mock.patch.object(run_batch, "run_one", side_effect=play), \
                mock.patch.object(run_batch, "log") as logged:
            run_batch.run_panel(run_batch.build_parser().parse_args(argv))
        return played, "\n".join(str(c.args[0]) for c in logged.call_args_list if c.args)

    def test_each_launch_appends_one_line_and_prints_the_earlier_openings(self):
        played, text = self.launch()
        self.assertEqual(len(played), 4)                                   # two cells, both seat orders, one line
        self.assertEqual(len(self.lines()), 1)
        rec = self.lines()[0]
        self.assertEqual(sorted(rec), ["date", "git_head", "out", "pilot", "seeds"])
        self.assertEqual((rec["pilot"], rec["seeds"], rec["out"]),
                         ("llm:" + self.SPEC, [30000], str((self.dir / "run").resolve())))
        self.assertRegex(rec["date"], r"^\d{4}-\d\d-\d\dT")
        self.assertRegex(rec["git_head"], r"^[0-9a-f]{40}$")
        self.assertIn("earlier openings: 0 by this pilot, 0 by other pilots", text)
        self.assertNotIn("RESERVED eval blocks", text)                     # the gate has already said it
        self.assertIn("--panel-file", text.split("Score with:")[-1])
        _, text = self.launch("random-run", **{"controller-a": "random", "smart-a": None, "fast-a": None})
        self.assertIn("earlier openings: 0 by this pilot, 1 by other pilots", text)
        _, text = self.launch()
        self.assertIn("earlier openings: 1 by this pilot, 1 by other pilots", text)
        self.assertEqual([r["pilot"] for r in self.lines()], ["llm:" + self.SPEC, "random", "llm:" + self.SPEC])

    def test_a_launch_that_starts_no_game_is_no_opening(self):
        with mock.patch.object(run_batch, "spent_usd_tree", return_value=5.0):
            played, _ = self.launch()                                      # the budget is already used up
        self.assertEqual((played, self.lines()), ([], []))

    def test_no_game_starts_when_the_opening_cannot_be_written(self):
        with mock.patch.object(run_batch, "write_opening", side_effect=OSError("read-only")), \
                self.assertRaises(OSError):
            self.launch()

    def test_the_line_names_the_pilot_as_the_scorer_does(self):
        rec = run_batch.opening_record(self.args(open_heldout=True), [30000], self.dir)
        game = game_line(30000, False, smart_a=self.SPEC, fast_a=self.SPEC)
        self.assertEqual(rec["pilot"], run_batch.panel_score.rating.player(game, "a"))

    def test_the_tracked_log_exists_and_every_line_of_it_reads(self):
        log = evalpath.EVAL / "suites" / "heldout-openings.jsonl"
        self.assertIsInstance(run_batch.panel_score.read_openings(log), list)

    def test_a_plain_block_on_the_reserved_seeds_still_only_warns(self):
        with mock.patch.object(run_batch, "log") as logged:
            run_batch.warn_reserved_seeds([30000])
        self.assertIn("RESERVED eval blocks", " ".join(str(c.args[0]) for c in logged.call_args_list))
        a = make_args(exploratory=False, seeds=[30000])
        run_batch.cited_seed_guard(a)


class TestCrossPin(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.da = Path(self.tmp.name) / "a.txt"
        self.db = Path(self.tmp.name) / "b.txt"
        self.da.write_text("4 Lightning Bolt\n")
        self.db.write_text("4 Brainstorm\n")

    def tearDown(self):
        self.tmp.cleanup()

    def cited(self, **kw):
        # A cited run's seat is never on the Claude CLI (a development lane): an openrouter: pilot.
        a = make_args(exploratory=False, deck_a=str(self.da), deck_b=str(self.db), seeds=[7800],
                      smart_a="openrouter:deepseek/deepseek-v4.1-flash", fast_a="openrouter:deepseek/deepseek-v4.1-flash", **kw)
        run_batch.cited_pre_guards(a)
        return a

    def test_cited_mode_accepts_asymmetric_decks_only_with_matching_pins(self):
        pin = (run_batch._deck_sha(self.da), run_batch._deck_sha(self.db))
        self.cited(cross_pin=pin)
        with self.assertRaises(SystemExit):
            self.cited(cross_pin=(pin[1], pin[0]))
        with self.assertRaises(SystemExit):
            self.cited()


class TestSanityArmLaunch(unittest.TestCase):
    def test_a_sanity_arm_changes_only_identity_a(self):
        scored = make_args(seeds=[7800, 7801], controller_b="ai", smart_a="openrouter:deepseek/deepseek-v4.1-flash",
                           fast_a="openrouter:deepseek/deepseek-v4.1-flash", checkpoint="tag", memory_tools=True)
        for arm in ("floor", "random", "empty", "garbage"):
            a = run_batch.sanity_arm_args(scored, arm, "/r/burn")
            self.assertEqual((a.deck_a, a.deck_b, a.seeds, a.controller_b, a.cap_minutes),
                             (scored.deck_a, scored.deck_b, scored.seeds, "ai", scored.cap_minutes))
            self.assertEqual(a.out, "/r/burn__sanity-" + arm)
            self.assertIsNone(a.checkpoint)
        self.assertEqual(run_batch.sanity_arm_args(scored, "floor", "/r/burn").controller_a, "floor")
        fake = run_batch.sanity_arm_args(scored, "empty", "/r/burn")
        self.assertEqual((fake.smart_a, fake.fake_policy), ("openrouter:fake/harness-model", "empty"))
        self.assertEqual(scored.controller_a, "llm")      # the scored namespace is untouched

    def test_free_arms_run_past_the_budget_but_arms_facing_a_paid_model_do_not(self):
        spec = "openrouter:deepseek/deepseek-v4.1-flash"
        vs_ai = make_args(controller_b="ai", budget_usd=1.0)
        self.assertIsNone(run_batch.sanity_arm_args(vs_ai, "empty", "/r/x").budget_usd)
        vs_model = make_args(controller_b="llm", smart_b=spec, fast_b=spec, budget_usd=1.0)
        self.assertEqual(run_batch.sanity_arm_args(vs_model, "floor", "/r/x").budget_usd, 1.0)
        vs_cli = make_args(controller_b="llm", smart_b="haiku", fast_b="haiku", budget_usd=1.0)
        self.assertEqual(run_batch.sanity_arm_args(vs_cli, "floor", "/r/x").budget_usd, 1.0)

    def test_the_loopback_endpoint_reaches_the_jvm_but_not_the_manifest(self):
        a = make_args(fake_policy="garbage", loopback_env={"OPENROUTER_BASE_URL": "http://127.0.0.1:5555/v1"})
        self.assertEqual(run_batch.build_env(a, 7800, False, "/tmp/o")["OPENROUTER_BASE_URL"],
                         "http://127.0.0.1:5555/v1")
        cond = run_batch.batch_condition(a, cited=False)
        self.assertEqual(cond["fake_policy"], "garbage")
        self.assertNotIn("5555", json.dumps(cond))

    def test_the_fake_model_is_priced_at_zero_so_a_budget_admits_it(self):
        prices = run_batch.cost_report.load_prices()
        self.assertEqual(run_batch.cost_report.price_of(prices, "openrouter:fake/harness-model")["prompt"], 0.0)

    def test_the_budget_charges_a_game_with_missing_usage_the_documented_mean(self):
        # Audit 11 item 8: a model row with no token fields priced $0, so the budget guard under-counted. A game with
        # such a row is charged at least the documented per-game mean (CLAUDE.md, cost section).
        with tempfile.TemporaryDirectory() as tmp:
            spec = "openrouter:deepseek/deepseek-v4.1-flash"
            write_game(Path(tmp), "game-1-1.jsonl", {"t": "decision", "seat": "Identity-A", "tier": "smart"},
                       game_line(1, False, smart_a=spec, fast_a=spec))
            spent, started = run_batch.spent_and_started(Path(tmp))
            self.assertEqual(started, 1)
            self.assertGreaterEqual(spent, run_batch.cost_report.MISSING_USAGE_GAME_USD)

    def test_a_panel_budget_counts_every_directory_under_its_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            spec = "openrouter:deepseek/deepseek-v4.1-flash"
            for sub in ("burn", "elves__sanity-random", "elves"):
                d = Path(tmp) / sub
                d.mkdir()
                write_game(d, "game-1-1.jsonl",
                           {"t": "decision", "seat": "Identity-A", "tier": "smart", "prompt_tokens": 1_000_000,
                            "completion_tokens": 0},
                           game_line(1, False, smart_a=spec, fast_a=spec))
            one = run_batch.spent_usd(Path(tmp) / "burn")
            self.assertGreater(one, 0)
            self.assertAlmostEqual(run_batch.spent_usd_tree(tmp), 3 * one)


class TestMatchBudget(unittest.TestCase):
    """--match bo3: a match of up to three games starts only when the remaining budget covers one whole match at the
    measured cost per game started (the plain spent-under-budget check until a game has been measured)."""

    def test_a_match_starts_only_when_the_rest_of_the_budget_covers_a_whole_match(self):
        self.assertIsNone(run_batch.match_budget_refusal(1.00, 0.0, 0, 3), "nothing measured: the plain check")
        self.assertIsNone(run_batch.match_budget_refusal(1.00, 0.30, 3, 3), "$0.70 left covers 3 x $0.10")
        why = run_batch.match_budget_refusal(1.00, 0.80, 4, 3)
        self.assertIn("$0.60", why)                 # the match estimate: 3 x $0.20 measured
        self.assertIn("$0.20 left", why)
        self.assertIn("spent of $1.00", run_batch.match_budget_refusal(1.00, 1.00, 4, 3))

    def test_the_block_does_not_start_a_match_the_rest_of_the_budget_cannot_cover(self):
        # End to end through run_block with the JVM stubbed (run_one): a match already recorded fixes the measured
        # cost per game; the budget is above the spend (the plain check would start a game) but its rest covers
        # less than one whole match, so match_budget_refusal must stop it before run_one.
        spec = "openrouter:deepseek/deepseek-v4.1-flash"
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            (tmp / "forge").mkdir()
            (tmp / "forge" / "run-llm-headless.sh").write_text("#!/bin/sh\n")
            out = tmp / "out"
            out.mkdir()
            # Set aside under crashed/ (its spend counts; the resume check reads only the directory's own lines).
            (out / run_batch.CRASHED_DIR).mkdir()
            write_game(out / run_batch.CRASHED_DIR, "game-7100-1.jsonl",
                       {"t": "decision", "seat": "Identity-A", "tier": "smart", "prompt_tokens": 1_000_000,
                        "completion_tokens": 0}, *match_games(7100, False, ("A", "A"), smart_a=spec, fast_a=spec),
                       match_line(7100, False))
            spent, started = run_batch.spent_and_started(out)
            self.assertEqual(started, 2)
            self.assertGreater(spent, 0)
            budget = spent * 1.2                       # $0.2x left; one match is 3 x spent/2 = $1.5x
            argv = ["--seeds", "7101", "--exploratory", "--controller-a", "random", "--controller-b", "ai",
                    "--match", "bo3", "--forge-home", str(tmp / "forge"), "--out", str(out), "--from-checkout"]
            args = run_batch.build_parser().parse_args(argv)
            played = []

            def play(a, seed, swap, out_dir):
                played.append((seed, swap))
                return seed, swap, "ok", 0

            def finalize(a, cited):
                a.forced_env = make_args().forced_env
            with mock.patch.object(run_batch, "finalize_provenance_and_cap", side_effect=finalize), \
                    mock.patch.object(run_batch, "block_budget", return_value=budget), \
                    mock.patch.object(run_batch, "run_one", side_effect=play), \
                    mock.patch.object(run_batch, "log") as logged:
                run_batch.run_block(args)
            text = "\n".join(str(c.args[0]) for c in logged.call_args_list if c.args)
            self.assertEqual(played, [], text[-1500:])
            self.assertIn("[budget] match not started: seed=7101 swap=0", text, text[-1500:])
            self.assertIn("does not cover one whole match", text)

    def test_spent_and_started_counts_a_match_s_games(self):
        spec = "openrouter:deepseek/deepseek-v4.1-flash"
        with tempfile.TemporaryDirectory() as d:
            write_game(d, "game-7100-1.jsonl",
                       {"t": "decision", "seat": "Identity-A", "tier": "smart", "prompt_tokens": 1_000_000,
                        "completion_tokens": 0}, *match_games(7100, False, ("A", "A"), smart_a=spec, fast_a=spec),
                       match_line(7100, False))
            usd, started = run_batch.spent_and_started(Path(d))
            self.assertEqual(started, 2)
            self.assertAlmostEqual(usd, run_batch.spent_usd(Path(d)))
            self.assertEqual(run_batch.spent_and_started_tree(d), (usd, 2))


class TestCrashRerun(unittest.TestCase):
    """A game whose JVM crashes, writes no game line or hangs is played again; the failed attempt's files
    are set aside under crashed/, still priced, never aggregated."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.out = Path(self.tmp.name)
        (self.out / "batch-manifest.json").write_text(json.dumps({"condition": {"smart_a": "openrouter:x/y"}}))

    def tearDown(self):
        self.tmp.cleanup()

    def crash(self, seed, swap, name):
        (self.out / ("game-%d-%d.log" % (seed, swap))).write_text("boot\n[EVAL] jsonl %s\nException\n" % name)
        (self.out / name).write_text(json.dumps({"t": "context_call", "tier": "smart", "prompt_tokens": 10}) + "\n")

    def test_only_the_crashed_attempts_files_are_set_aside(self):
        self.crash(7, 1, "game-7-200.jsonl")
        (self.out / "game-7-100.jsonl").write_text("{}\n")  # the other swap's game, running at the same time
        moved = run_batch.set_aside(self.out, 7, True, 1)
        self.assertEqual(sorted(moved), ["attempt1-swap1-game-7-1.log", "attempt1-swap1-game-7-200.jsonl"])
        self.assertTrue((self.out / "game-7-100.jsonl").is_file())
        self.assertTrue((self.out / "crashed" / "batch-manifest.json").is_file())
        self.assertFalse(list(self.out.glob("game-7-200*")))

    def test_a_retryable_failure_is_played_again_and_a_mismatch_is_not(self):
        calls = []

        def play(results):
            def f():
                calls.append(1)
                r = results[len(calls) - 1]
                if r != "ok":
                    self.crash(5, 0, "game-5-%d.jsonl" % len(calls))
                return (5, False, r, 1 if r != "ok" else 0)
            return f

        with mock.patch.object(run_batch, "log"):
            r = run_batch.play_with_retries(play(["no-game-line", "ok"]), 5, False, self.out, 1, lambda: False)
            self.assertEqual((r[2], len(calls)), ("ok", 2))
            self.assertEqual(len(list((self.out / "crashed").glob("attempt1-*"))), 2)
            calls.clear()
            r = run_batch.play_with_retries(play(["condition-mismatch", "ok"]), 5, False, self.out, 1, lambda: False)
            self.assertEqual((r[2], len(calls)), ("condition-mismatch", 1))
            calls.clear()
            r = run_batch.play_with_retries(play(["timeout", "timeout"]), 5, False, self.out, 1, lambda: False)
            self.assertEqual((r[2], len(calls)), ("timeout", 2))  # the last failure is reported, not hidden
            calls.clear()
            budget = iter([False, True])
            r = run_batch.play_with_retries(play(["nonzero-exit", "ok"]), 5, False, self.out, 1, lambda: next(budget))
            self.assertEqual((r[2], len(calls)), ("nonzero-exit", 1))  # the budget stops the retry
            self.assertEqual(run_batch.play_with_retries(play(["ok"]), 5, False, self.out, 1, lambda: True)[2], "budget")

    def test_a_game_played_on_a_dead_bridge_is_reported_as_such_and_not_played_again_at_once(self):
        # Round-3 review of #374: a dead-bridge game read as "exited 0 but wrote no game line", which is retryable,
        # so in a credit outage every game was set aside and played twice. It is its own status, not retried in the
        # run (an outage would only repeat); a later --resume replays it (set_aside_dead_bridge).
        line = game_line(5, False, bridge_down_decisions_a=4, bridge_down_decisions_b=0)

        def fake_run(*a, **kw):
            (self.out / "game-5-900.jsonl").write_text(json.dumps(line) + "\n")
            return mock.Mock(returncode=0)

        args = make_args()
        args.forge_home, args.cap_minutes = self.out, 0
        with mock.patch.object(run_batch, "log") as logged, mock.patch.object(run_batch, "build_env", return_value={}), \
                mock.patch.object(run_batch.subprocess, "run", side_effect=fake_run):
            r = run_batch.run_one(args, 5, False, self.out)
            self.assertEqual(r[2], "bridge-down")
            self.assertTrue(any("dead model bridge" in str(c) for c in logged.call_args_list), logged.call_args_list)
            self.assertNotIn("bridge-down", run_batch.RETRYABLE)
            calls = []
            r = run_batch.play_with_retries(lambda: calls.append(1) or (5, False, "bridge-down", 0), 5, False,
                                            self.out, 1, lambda: False)
            self.assertEqual((r[2], len(calls)), ("bridge-down", 1))
        self.assertTrue((self.out / "game-5-900.jsonl").is_file(), "kept for the resume to set aside")

    def test_a_set_aside_attempt_still_counts_against_the_budget_once(self):
        self.crash(3, 0, "game-3-1.jsonl")
        prices = {"x/y": {"prompt": 1.0, "completion": 1.0}}
        with mock.patch.object(run_batch.cost_report, "load_prices", return_value=prices):
            before = run_batch.spent_usd(self.out)
            run_batch.set_aside(self.out, 3, False, 1)
            self.assertAlmostEqual(run_batch.spent_usd(self.out), before)
            self.assertGreater(before, 0)
            self.assertAlmostEqual(run_batch.spent_usd_tree(self.out), before)
            self.assertEqual(run_batch.log_game_file(self.out / "crashed" / "attempt1-swap0-game-3-0.log"), "game-3-1.jsonl")


LUNA = "openrouter:openai/gpt-6-luna"


class TestBudgetRequired(unittest.TestCase):
    """CLAUDE.md: always pass --budget-usd. A block naming a paid openrouter:/jev: model is refused without one, in
    every mode; free seats (ai, random, floor, the loopback fake at $0) and a claude-cli: seat need none."""

    def test_only_a_paid_api_spec_needs_a_budget(self):
        fake = run_batch.sanity_arms.FAKE_SPEC
        cli = "claude-cli:claude-opus-5-5"
        for kw, paid in ((dict(smart_a=LUNA, fast_a=LUNA, controller_b="ai"), [LUNA]),
                         (dict(smart_a=fake, fast_a=fake, controller_b="ai"), []),
                         (dict(smart_a=cli, fast_a=cli, controller_b="ai"), []),
                         (dict(controller_a="random", smart_a=None, fast_a=None, controller_b="ai"), []),
                         (dict(controller_a="ai", smart_a=None, fast_a=None, controller_b="llm",
                               smart_b="openrouter:acme/unpriced", fast_b=fake), ["openrouter:acme/unpriced"])):
            with self.subTest(**kw):
                self.assertEqual(run_batch.paid_api_specs(make_args(**kw)), paid)

    def test_a_paid_block_without_a_budget_is_refused_before_anything_runs(self):
        with mock.patch.dict(os.environ, {"OPENROUTER_API_KEY": "", "OPENROUTER_ALLOW_EGRESS": ""}), \
                redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit) as cm, \
                mock.patch.object(run_batch, "load_secrets"):
            run_batch.main(["--seeds", "7100", "--exploratory", "--deck", "/tmp/deck.txt", "--smart-a", LUNA,
                            "--fast-a", LUNA, "--controller-b", "ai", "--forge-home", "/nonexistent"])
        self.assertEqual(cm.exception.code, 2)
        self.assertIn("--budget-usd", err.getvalue())

    def test_a_model_served_on_this_machine_needs_no_price_key_or_opt_in(self):
        mine = make_args(smart_a="openrouter:local/mine", fast_a="openrouter:local/mine", controller_b="ai")
        self.assertEqual((run_batch.unpriced_api_specs(mine), run_batch.paid_api_specs(mine)), ([], []))
        bare = {"OPENROUTER_API_KEY": "", "OPENROUTER_ALLOW_EGRESS": ""}
        with mock.patch.dict(os.environ, dict(bare, OPENROUTER_BASE_URL="http://127.0.0.1:8000/v1")):
            run_batch.preflight_openrouter(mine)
        with mock.patch.dict(os.environ, dict(bare, OPENROUTER_BASE_URL="")), self.assertRaises(SystemExit) as cm:
            run_batch.preflight_openrouter(mine)
        self.assertIn("loopback", str(cm.exception.code))
        paid = make_args(smart_a=LUNA, fast_a=LUNA, controller_b="ai")
        with mock.patch.dict(os.environ, dict(bare, OPENROUTER_BASE_URL="")), self.assertRaises(SystemExit) as cm:
            run_batch.preflight_openrouter(paid)
        self.assertIn("OPENROUTER_API_KEY", str(cm.exception.code))

    def test_a_block_with_no_paid_seat_does_not_check_the_budget(self):
        with mock.patch.object(run_batch, "log"):
            self.assertIsNone(run_batch.block_budget(make_args(controller_a="ai", smart_a=None, fast_a=None,
                                                               controller_b="ai", budget_usd=5.0)))
            self.assertEqual(run_batch.block_budget(make_args(smart_a=LUNA, fast_a=LUNA, controller_b="ai",
                                                              budget_usd=5.0)), 5.0)

    def test_the_budget_says_when_a_price_it_trusts_is_stale(self):
        # cost_report.stale_prices: a price checked more than PRICE_MAX_AGE_DAYS ago; only the block's paid models.
        prices = {"openai/gpt-6-luna": {"prompt": 1e-7, "completion": 5e-7, "checked": "2026-09-01"},
                  "acme/fresh": {"prompt": 1e-7, "completion": 5e-7, "checked": "2026-11-10"},
                  "acme/other": {"prompt": 1e-7, "completion": 5e-7, "checked": "2020-01-01"}}
        today = datetime.date(2026, 11, 14)
        with mock.patch.object(run_batch.cost_report, "load_prices", return_value=prices):
            line = run_batch.stale_price_line(make_args(smart_a=LUNA, fast_a=LUNA, controller_b="ai"), today=today)
            self.assertIn("openai/gpt-6-luna (checked 2026-09-01, 74 days ago)", line)
            self.assertNotIn("acme/other", line, "a model the block does not play is not named")
            fresh = "openrouter:acme/fresh"
            self.assertIsNone(run_batch.stale_price_line(make_args(smart_a=fresh, fast_a=fresh, controller_b="ai"),
                                                         today=today))
            self.assertIsNone(run_batch.stale_price_line(make_args(controller_a="ai", smart_a=None, fast_a=None,
                                                                   controller_b="ai"), today=today))

    def test_a_seat_or_model_named_through_env_is_refused_in_every_mode(self):
        # --env CONTROLLER_A=llm --env SMART_MODEL_A=<paid> would name a paid model the budget check never sees.
        for kv in ("CONTROLLER_A=llm", "SMART_MODEL_A=" + LUNA, "FAST_MODEL_B=" + LUNA, "DECK_A=/tmp/x.txt"):
            with self.subTest(kv=kv), self.assertRaises(SystemExit) as cm, mock.patch.object(run_batch, "load_secrets"):
                run_batch.main(["--seeds", "7100", "--exploratory", "--controller-a", "random", "--controller-b",
                                "ai", "--budget-usd", "1", "--env", kv, "--forge-home", "/nonexistent"])
            self.assertIn("it defines the run", str(cm.exception.code))

    def test_a_model_with_no_price_row_is_refused_with_one_message_saying_what_to_do(self):
        spec = "openrouter:my-checkpoint"
        for budget in (None, 5.0):
            args = make_args(smart_a=spec, fast_a=spec, controller_b="ai", budget_usd=budget)
            with self.subTest(budget=budget), self.assertRaises(SystemExit) as cm, \
                    redirect_stderr(io.StringIO()) as err:
                run_batch.run_block(args)
            self.assertEqual(cm.exception.code, 2)
            self.assertIn("openrouter:my-checkpoint has no row in eval/pricing/prices.json", err.getvalue())
            self.assertIn("openrouter:local/<name>", err.getvalue())

    def test_can_spend_is_read_at_the_budget_bound(self):
        # A row at $0 list whose dearest endpoint costs something can spend: the budget is checked at that bound.
        prices = {"acme/m": {"prompt": 0.0, "completion": 0.0, "max": {"prompt": 0.0, "completion": 1.0}}}
        self.assertTrue(run_batch._spec_can_spend(prices, "openrouter:acme/m"))
        self.assertFalse(run_batch._spec_can_spend({"acme/m": {"prompt": 0.0, "completion": 0.0}}, "openrouter:acme/m"))

    def test_a_seat_priced_only_for_its_output_needs_and_is_checked_against_a_budget(self):
        # One predicate (_spec_can_spend) for both: a row with prompt 0 and completion > 0 is paid.
        prices = dict(run_batch.cost_report.load_prices(), **{"acme/out-only": {"prompt": 0.0, "completion": 2.0}})
        spec = "openrouter:acme/out-only"
        args = make_args(controller_a="ai", smart_a=None, fast_a=None, controller_b="llm", smart_b=spec, fast_b=spec,
                         budget_usd=5.0)
        with mock.patch.object(run_batch.cost_report, "load_prices", return_value=prices), \
                mock.patch.object(run_batch, "log"):
            self.assertEqual(run_batch.paid_api_specs(args), [spec])
            self.assertTrue(run_batch.paid_identity(args, "b"))
            self.assertEqual(run_batch.block_budget(args), 5.0)


class TestSpendCache(unittest.TestCase):
    """The budget is checked before every game over every directory of a panel: an unchanged directory is not parsed
    again, and a file that grew is."""

    def test_an_unchanged_tree_is_not_parsed_again_and_a_grown_file_is(self):
        spec = "openrouter:deepseek/deepseek-v4.1-flash"
        row = {"t": "decision", "seat": "Identity-A", "tier": "smart", "prompt_tokens": 1_000_000,
               "completion_tokens": 0}
        with tempfile.TemporaryDirectory() as tmp:
            for sub in ("burn", "elves"):
                (Path(tmp) / sub).mkdir()
                write_game(Path(tmp) / sub, "game-1-1.jsonl", row, game_line(1, False, smart_a=spec, fast_a=spec))
            with mock.patch.object(run_batch.cost_report, "game_usage",
                                   wraps=run_batch.cost_report.game_usage) as usage:
                first = run_batch.spent_usd_tree(tmp)
                n = usage.call_count
                self.assertEqual(run_batch.spent_usd_tree(tmp), first)
                self.assertEqual(usage.call_count, n, "an unchanged tree is not parsed again")
                with open(Path(tmp) / "burn" / "game-1-1.jsonl", "a") as f:
                    f.write(json.dumps(row) + "\n")
                grown = run_batch.spent_usd_tree(tmp)
            self.assertGreater(grown, first, "spend in a file that grew is caught")
            self.assertEqual(usage.call_count, n + 1, "only the directory that changed is read again")


class TestUnfinishedSetAside(unittest.TestCase):
    """The last failed attempt of a run (or a game cut by Ctrl-C) is left with no game line; a later resume plays the
    seed again and must not keep the dead file beside the replay, where it counted as a crash forever."""

    def test_the_unfinished_file_the_log_names_is_set_aside_before_the_replay(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "game-3-0.log").write_text("boot\n[EVAL] jsonl game-3-111.jsonl\nkilled\n")
            (out / "game-3-111.jsonl").write_text(json.dumps({"t": "context_call", "tier": "smart"}) + "\n")
            write_game(out, "game-3-222.jsonl", game_line(3, True))          # the other seat order, finished
            (out / "game-3-1.log").write_text("[EVAL] jsonl game-3-222.jsonl\n")
            self.assertEqual(sorted(run_batch.set_aside_unfinished(out, 3, False)),
                             ["unfinished-swap0-game-3-111.jsonl", "unfinished-swap0-game-3-111.log"])
            self.assertEqual(run_batch.set_aside_unfinished(out, 3, True), [], "a finished game stays")
            self.assertEqual(sorted(p.name for p in out.glob("game-3-*.jsonl")), ["game-3-222.jsonl"])
            self.assertTrue((out / "crashed" / "unfinished-swap0-game-3-111.jsonl").is_file(), "still priced")

    def test_a_combo_a_jvm_may_still_be_writing_is_neither_moved_nor_replayed(self):
        # A launcher killed while its JVM plays on, or a second run_batch on the same --out: the file is live.
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "game-3-0.log").write_text("[EVAL] jsonl game-3-111.jsonl\n")
            (out / "game-3-111.jsonl").write_text(json.dumps({"t": "context_call", "tier": "smart"}) + "\n")
            with mock.patch.object(run_batch, "log") as logged:
                self.assertEqual(run_batch.hold_live(out, [(3, False), (4, False)]), ([(4, False)], [(3, False)]))
            self.assertIn("in flight", str(logged.call_args_list))
            self.assertTrue((out / "game-3-111.jsonl").is_file())
            old = time.time() - run_batch.LIVE_WRITE_S - 60
            for p in out.iterdir():
                os.utime(p, (old, old))
            with mock.patch.object(run_batch, "log"):
                self.assertEqual(run_batch.hold_live(out, [(3, False)]), ([(3, False)], []), "quiet long enough")
            ahead = time.time() + run_batch.FUTURE_SKEW_S + 60
            for p in out.iterdir():
                os.utime(p, (ahead, ahead))
            with mock.patch.object(run_batch, "log"):
                self.assertEqual(run_batch.hold_live(out, [(3, False)]), ([(3, False)], []), "a clock that moved")

    def test_the_newer_file_decides_and_one_dated_in_the_future_is_left_out(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            log_path, game = out / "game-3-0.log", out / "game-3-111.jsonl"
            log_path.write_text("[EVAL] jsonl game-3-111.jsonl\n")
            game.write_text("{}\n")
            now = time.time()
            os.utime(log_path, (now - 30, now - 30))
            os.utime(game, (now - run_batch.LIVE_WRITE_S - 60,) * 2)
            self.assertEqual(run_batch.recently_written(out, 3, False, now=now), 30, "the newer of the two decides")
            os.utime(game, (now + run_batch.FUTURE_SKEW_S + 60,) * 2)
            self.assertEqual(run_batch.recently_written(out, 3, False, now=now), 30,
                             "a file dated in the future is left out; the other still counts")
            os.utime(log_path, (now - run_batch.LIVE_WRITE_S - 60,) * 2)
            self.assertIsNone(run_batch.recently_written(out, 3, False, now=now), "quiet, and the future file ignored")

    def test_the_live_window_is_twice_the_default_model_call_deadline(self):
        src = (evalpath.REPO / "forge-overlay/forge-gui-desktop/src/main/java/forge/spike/ModelCfg.java").read_text()
        deadline_ms = int(re.search(r"ModelCfg uniform = new ModelCfg\(\d+, (\d+),", src).group(1))
        self.assertEqual(run_batch.LIVE_WRITE_S, 2 * deadline_ms // 1000)

    def _block(self, tmp, seeds, written):
        """run_block on a free exploratory block whose combos in `written` have a log written just now (by a game
        that may be in flight). Returns (exit code, combos played, log text)."""
        tmp = Path(tmp)
        (tmp / "forge").mkdir()
        (tmp / "forge" / "run-llm-headless.sh").write_text("#!/bin/sh\n")
        out = tmp / "out"
        out.mkdir()
        for seed, swap in written:
            (out / ("game-%d-%d.log" % (seed, 1 if swap else 0))).write_text("boot\n")
        argv = ["--seeds", ",".join(str(x) for x in seeds), "--exploratory", "--controller-a", "random",
                "--controller-b", "ai", "--forge-home", str(tmp / "forge"), "--out", str(out), "--from-checkout"]
        args = run_batch.build_parser().parse_args(argv)
        played = []

        def play(args, seed, swap, out_dir):
            played.append((seed, swap))
            return seed, swap, "ok", 0

        def finalize(a, cited):
            a.forced_env = make_args().forced_env
        with mock.patch.object(run_batch, "finalize_provenance_and_cap", side_effect=finalize), \
                mock.patch.object(run_batch, "run_one", side_effect=play), \
                mock.patch.object(run_batch, "log") as logged:
            code, _ = run_batch.run_block(args)
        return code, played, "\n".join(str(c.args[0]) for c in logged.call_args_list if c.args)

    def test_a_held_combo_is_listed_in_the_summary_and_fails_the_batch(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, played, text = self._block(tmp, [7100, 7101], [(7100, False)])
        self.assertEqual((code, played), (1, [(7101, False)]))
        self.assertIn("held (may be live): 1", text)
        self.assertIn("7100/swap0", text.split("held (may be live)")[1])

    def test_a_batch_whose_only_combo_is_held_is_not_nothing_to_do(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, played, text = self._block(tmp, [7100], [(7100, False)])
        self.assertEqual((code, played), (1, []))
        self.assertNotIn("Nothing to do.", text)
        self.assertNotIn("Running 0 games", text)
        self.assertIn("held (may be live): 1: 7100/swap0", text)

    def test_a_held_combo_is_never_played_by_this_batch_even_when_it_finishes_or_goes_quiet(self):
        # The other JVM may finish it (a paid game) while this batch plays the rest: replaying it would truncate it.
        def other_games_play(args, seed, swap, out_dir):
            out = Path(out_dir)
            (out / "game-7100-999.jsonl").write_text(json.dumps(game_line(7100, False)) + "\n")
            old = time.time() - run_batch.LIVE_WRITE_S - 60
            for p in out.glob("game-7100-*"):
                os.utime(p, (old, old))
            return seed, swap, "ok", 0
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(run_batch, "play_with_retries", side_effect=lambda play, seed, swap, *a: (
                    other_games_play(None, seed, swap, Path(tmp) / "out"), play())[1]):
            code, played, text = self._block(tmp, [7100, 7101], [(7100, False)])
        self.assertEqual((code, played), (1, [(7101, False)]))
        self.assertIn("held (may be live): 1: 7100/swap0; rerun when those games have ended", text)

class TestAmbientConditions(unittest.TestCase):
    """Settings the JVM reads that change the seat or its calls and that no flag sets (the model config, loop guards,
    deadlines, routing, prompt cache, run-mode switches): a cited batch scrubs them and refuses them in
    --env; an exploratory one keeps the shell's and records them in the manifest, so a resume from another shell is
    refused."""

    AMBIENT = {"OPENROUTER_MODEL_CFG": "x:1", "OPENROUTER_PROVIDER_SORT": "price", "PROMPT_CACHE": "0",
               "PUZZLE": "p.pzl"}

    def test_a_cited_batch_scrubs_them_and_an_exploratory_one_records_them(self):
        with mock.patch.dict(os.environ, self.AMBIENT):
            cited = run_batch.build_env(make_args(exploratory=False), 7100, False, "/tmp/o")
            self.assertEqual(sorted(k for k in self.AMBIENT if k in cited), [])
            explo = run_batch.build_env(make_args(), 7100, False, "/tmp/o")
            self.assertEqual({k: explo[k] for k in self.AMBIENT}, self.AMBIENT)
            self.assertEqual(run_batch.batch_condition(make_args(), cited=False)["ambient_env"], self.AMBIENT)
            self.assertEqual(run_batch.batch_condition(make_args(exploratory=False), cited=True)["ambient_env"], {})

    def test_a_resume_from_a_shell_with_other_values_is_a_different_condition(self):
        old = run_batch.batch_condition(make_args(), cited=False)
        old.pop("ambient_env")                                   # a manifest from before the field
        with mock.patch.dict(os.environ, {"PROMPT_CACHE": "0"}):
            new = run_batch.batch_condition(make_args(), cited=False)
        self.assertEqual([d[0] for d in run_batch.condition_diff(old, new)], ["ambient_env"])
        clean = {k: v for k, v in os.environ.items() if k not in run_batch.AMBIENT_CONDITION_KEYS}
        with mock.patch.dict(os.environ, clean, clear=True):
            self.assertEqual(run_batch.condition_diff(old, run_batch.batch_condition(make_args(), cited=False)), [])

    def test_an_old_manifest_refuses_a_shell_with_these_names_and_says_why(self):
        old = run_batch.batch_condition(make_args(), cited=False)
        old.pop("ambient_env")                                   # a manifest from before the field
        with tempfile.TemporaryDirectory() as d:
            run_batch.write_manifest(d, old, seeds=[7100], pairs=True, jobs=1)
            with mock.patch.dict(os.environ, {"PROMPT_CACHE": "0"}):
                msg = run_batch.check_resume_condition(d, run_batch.batch_condition(make_args(), cited=False), False)
        self.assertIn("predates ambient_env", msg)
        self.assertIn("unset PROMPT_CACHE", msg)

    def test_a_cited_batch_passes_the_shells_endpoint_through_unchanged(self):
        # A self-hosted checkpoint or a loopback model is reached this way in every mode; the game line stamps it.
        url = {"OPENROUTER_BASE_URL": "http://127.0.0.1:9/v1"}
        with tempfile.TemporaryDirectory() as d, mock.patch.dict(os.environ, url):
            deck = Path(d) / "mirror.txt"
            deck.write_text("4 Lightning Bolt\n", encoding="utf-8")
            args = make_args(deck_a=str(deck), deck_b=str(deck), exploratory=False, smart_a=LUNA, fast_a=LUNA)
            with redirect_stderr(io.StringIO()) as err, mock.patch.object(run_batch, "cited_seed_guard"):
                run_batch.cited_pre_guards(args)
            self.assertEqual(err.getvalue(), "")
            self.assertEqual(run_batch.build_env(make_args(exploratory=False), 1, False, d)["OPENROUTER_BASE_URL"],
                             url["OPENROUTER_BASE_URL"])
            arm = make_args(exploratory=False, loopback_env={"OPENROUTER_BASE_URL": "http://127.0.0.1:5/v1"})
            self.assertEqual(run_batch.build_env(arm, 1, False, d)["OPENROUTER_BASE_URL"], "http://127.0.0.1:5/v1",
                             "a sanity arm's loopback endpoint still wins")

    def test_the_settings_page_lists_exactly_these_names(self):
        row = next(ln for ln in (evalpath.REPO / "docs/harness/SETTINGS.md").read_text().splitlines()
                   if ln.startswith("| `run_batch.AMBIENT_CONDITION_KEYS`"))
        listed = re.findall(r"`([A-Z][A-Z_]+)`", row.split("|")[3].split(":")[0])
        self.assertEqual(listed, list(run_batch.AMBIENT_CONDITION_KEYS))

    def test_cited_mode_refuses_them_in_env(self):
        with tempfile.TemporaryDirectory() as d:
            deck = Path(d) / "mirror.txt"
            deck.write_text("4 Lightning Bolt\n", encoding="utf-8")
            for k in ("OPENROUTER_PROVIDER_SORT", "PROMPT_CACHE", "OPENROUTER_MODEL_CFG"):
                args = make_args(deck_a=str(deck), deck_b=str(deck), env=[k + "=1"], exploratory=False,
                                 smart_a=LUNA, fast_a=LUNA)
                with self.subTest(k=k), self.assertRaises(SystemExit) as cm, \
                        redirect_stderr(io.StringIO()) as err, mock.patch.object(run_batch, "cited_seed_guard"):
                    run_batch.cited_pre_guards(args)
                self.assertEqual(cm.exception.code, 2)
                self.assertIn("cited mode forbids --env %s: it changes what the seat is given" % k, err.getvalue())


if __name__ == "__main__":
    unittest.main(verbosity=2)
