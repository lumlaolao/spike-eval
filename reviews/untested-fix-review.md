# Fix list for fix/untested-plays-bound (review of 080a6d24, 2026-12-19)

Line numbers are from 080a6d24 (PlayerControllerLLM.java unless said); re-find with grep. Test first, seen red.

1 MEDIUM. After an untested play fails it is taken off the menu until the seat's mana state changes, but what the
  seat reads says the opposite and gives no way back. (a) ~5244-5247: after the failure the seat is told "It stays on
  the menu, marked; ... fails again unless what pays for it changes": for an UNTESTED play give its own sentence, true
  to what happens: it is off the menu until your mana changes; to cast it, first make the mana yourself with a mana
  ability on this menu (it returns once mana is floating), or name the sources with `pay_with` when it is offered
  again. Put the sentence in one constant; not on a legacy profile. (b) The suppression log line says the same.
  (c) Prove the way back exists: a test that, in the suppressed state, the menu still offers the seat's mana
  abilities (the land's or the filter land's), that activating one puts the play back on the menu, and that the cast
  then succeeds (the Mystic Gate plus Plains plus Merfolk Looter board of MenuTruthTest is the real case: tap the
  Plains for {W}, feed the Gate, cast). If a mana ability the seat needs is NOT on the menu in that state, that is a
  finding: report it, and make suppression not apply in that case.
2 SOUNDNESS (pre-existing, found by the review). Neither `manaUnits` nor the engine's getAvailableManaEstimate counts
  mana added by "whenever a land is tapped for mana" triggers (K: TapsForMana triggers: Utopia Sprawl, Wild Growth,
  Overgrowth, Mana Flare, Heartbeat of Spring). Two Forests plus Utopia Sprawl make 3 mana, the bound says 2, and a
  cast the greedy test also misses is HIDDEN. The bound must never say impossible for a payable cost: return "no
  bound" when any permanent on the battlefield has a TapsForMana-style trigger (find how the engine marks them:
  `grep -rn "TapsForMana" /root/forge/forge-game/src/main/java/forge/game/trigger/TriggerType.java` and a card
  script, e.g. /root/forge/forge-gui/res/cardsfolder/u/utopia_sprawl.txt). Test: two Forests, Utopia Sprawl on one, a
  three-mana spell forced unpayable by the test seam: offered.
3 LOW. `coloursWithin` returns true for any `sa.getMayPlay() != null`. That skips the whole bound for every flash-
  granted or exile/graveyard may-play (K:MayFlashSac is a MayPlay static: this is why Grave Servitude {1}{B} was
  offered with no black source). Skip the bound only when the may-play static lets mana of any type or colour be
  spent (MayPlayIgnoreType / MayPlayIgnoreColor: check the engine's names in
  /root/forge/forge-game/src/main/java/forge/game/staticability/StaticAbilityContinuous.java or where MayPlay params
  are read). Test with Grave Servitude and no black source: not offered.
4 LOW. The suppression key (~255-258: card name, alternative cost, face, effect, mana state) has no zone or may-play
  part: a failed copy in hand suppresses a same-named copy castable from exile under another permission. Add the
  zone the card is in (and the may-play source if there is one) to the key. Test if cheap; else say so.
5 LOW. eval/gauntlet_scan.py: the per-game ceiling of 40 lets one stuck window (30 identical failures) pass. Make
  the check exact: the `untested play could not be paid` log line carries the mana-state signature (a short hash),
  and the scan fails on any (game, label, signature) seen more than once; keep a much higher ceiling only as a
  backstop or drop it. Update its test.
6 LOW. eval/harness_acceptance.sh, the `gauntlet` stage: it checks the gauntlet's exit code but not that the expected
  number of games ran. Require the count the stride implies (10 of the 29 at GAUNTLET_STRIDE=3: compute it, do not
  hard-code if the deck list can change) in the stage's PASS condition.
7 LOW. docs/STANDARDS.md ~26 still says "22 today" for the number of PASS lines of a full run; it is 23 now (find
  the sentence; make it agree with what test_pr_format pins).

Stamps: the seat note changes (item 1) inside the still-unreleased harness epoch 110: extend the epoch's dated comment,
do not move the number. No acceptance stage count changes. Do NOT run the full acceptance tier or the gauntlet while
another job uses the CPU: compile, run MenuTruthTest and the Python tests you touch, and one check-tier acceptance at
the end (`ACC_BASE=080a6d24`).
