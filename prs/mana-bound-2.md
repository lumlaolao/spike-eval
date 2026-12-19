fix(menu): the mana bound holds when a trigger, a harmonize cast or a mana conversion does not apply

## What

Reading the three free gauntlet runs on the merged untested-plays fix (PR #502) showed the mana bound was still
given up far too often: 195 offered plays failed to pay and one paid. Four causes, each fixed with a test:

- **A "tapped for mana" trigger that adds no mana no longer lifts the bound.** C.A.M.P. (a counter), Manabarbs
  (damage) and 13 more of the 72 such cards add none. A trigger counts only if its ability, a sub-ability or an
  additional ability (a RepeatEach's, a Branch's) is a Mana or ManaReflected effect.
- **A harmonize cast is offered untested only if a creature could pay the difference.** Its generic part was left
  out of the bound; it is now lowered by at most the largest power among the seat's creatures that can tap.
- **A mana conversion widens only the cast it applies to.** Any "spend mana as though" static anywhere in the game,
  either player's library included, switched the colour bound off for every cast. The bound now mirrors the
  engine's `StaticAbilityManaConvert` (zones, conditions, player, card and spell) and widens each mana unit by the
  conversions that apply; a static it cannot evaluate makes every unit any colour. The mana-replacement scan looks
  only where the engine runs replacements.
- **No colour bound for an ability with its own conversion** or one granted by a static that has it (Grell
  Philosopher, Scheming Fence): the engine converts for those outside the static mode.

Harness epoch 111 (the menu a model seat sees).

## Why

In the three gauntlet arms on 31036a5d (first-option, random, random with lookups) 181 of the 195 failed untested
tries were one deck, kw11: with C.A.M.P. on the table a hand of red, green and blue cards was all offered beside
two lands. Eight more were Glacial Dragonhunt (harmonize) offered every turn with no creature to tap, and the last
two a black and a white card offered with no source of the colour after the opponent's Abstruse Appropriation had
resolved. In a paid game each false offer the model tries costs a call. The bound must stay sound (a legal action
is never hidden), so every change only narrows a give-up to the cases where mana can really come from elsewhere.

## Evidence

- acceptance @ 4bf260c6: OUT=evidence/mana-bound-2 23/23 stages PASS, 1465 Java, 1828 Python
- the whole gauntlet on the final code, three arms of 29 games (first-option, random seed s20261219, random with
  lookups seed s20261219t): 0 defect lines and 0 untested tries failed in each; the one untested play tried was
  paid (on 31036a5d: 80, 60 and 54 failed, 1 paid)
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- each test seen red first: the C.A.M.P. test, the harmonize test, the conversion test (31, 32 and 33 tests with one
  failure before each fix), and the nested-ability test (33 of 34 without the walk of additional abilities)
- puzzle lines replayed at epoch 111 on all five suites: rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3 68 with 0 failed; forge-builtin 30
  replayed, 11 failed, the same 11 as at every epoch since 101. They were replayed on the build of 96db9ed7;
  the commit after it changes only what a model seat is offered, and the arm that replays a line never has untested
  plays on its menu

## Provenance

`HARNESS_EPOCH` 110 to 111. No new field, flag or stage.

## Review

- review @ 96db9ed7: HIGH (a fresh reader, read-only): `addsMana` walked only the sub-ability chain, so Sasaya's
  Essence, which adds its mana from a RepeatSubAbility, kept a bound that would hide a payable cast. Fixed in
  75e2136b with a test; the same commit takes its first low note (the ability's own or its granting static's
  conversion). The other 71 trigger cards, the harmonize bound against the engine's and the conversion mirror
  against `StaticAbilityManaConvert` were checked clean.
- review @ 4bf260c6: CLEAN (a fresh reader, read-only, on the review-fix commit): every nested ability is built with
  the card and walked; the 72 trigger cards were walked by script

## Not done

- The conversion mirror checks the card and the spell as they are on the menu; the engine checks at payment, with
  the card on the stack. No card was found whose condition holds only on the stack; not every one was read.
- No unit test covers a conversion that applies but converts only colourless (the gauntlet's kw06 game does).
- A held play still makes every land-only window of that turn an ask (PR #502's note); not counted yet.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
