fix(menu): checks no longer read what a cast has not decided yet, and hidden cards stay hidden

## What

Three read-only audits of one fault class (a menu or pre-payment check reads something before the cast-time choice
it depends on) named sixteen suspects, each with a card and a board. Every one got a test first; eleven were real
and are fixed here, five were not and stay as pins.

- **Gift.** The gift version of a cast is judged with its gift (Into the Flood Maw was hidden when only the gifted
  cast was legal), and the target ask counts the targets the gift adds (Wear Down asked for one of two).
- **Cost reductions from the target** are priced on the menu (Ajani's Response at {1}{W} against a tapped creature
  was hidden), trying each candidate target and keeping the cheapest.
- **Pricing an emerge or offering cast leaves no mark** on the creature it would sacrifice (its abilities had
  dropped off later menus), and restores exactly the marks that were set before.
- **Convoke** is tested with a matching over all creatures, not the first few in battlefield order. **Waterbend**
  no longer lets a creature pay a coloured symbol (the rules forbid it).
- **Phyrexian mana** may be paid with all the life left (CR 119.4).
- **Cards the seat may play from another player's zones** are on the menu (Sen Triplets), and a card the seat may
  not see is neither offered nor named: a play permission that grants no zone access and no right to look (Fires
  of Invention, Grenzo, Aluren) lists nothing from an opponent's hand or library, lands included. The same filter
  covers the engine's own card list, which holds every library's top card.
- **A free cast with no legal target is declined for the seat** (logged), not asked and then refused by the stack;
  a cast an alternative cost makes possible is still asked.
- **Mana that may not pay for a cast is not counted toward it**, and mana restricted to a spell cast from a zone
  counts for that cast on both the tested and the untested list (a flashback paid by Altar of the Lost had been
  hidden).
- **The window loop guard counts failures since the last play made**, not across the whole phase; a mana ability
  does not reset it. **The turn cap writes a window row** when it fires; its value is unchanged.
- **The fake model** names a type, splits with the minimum, picks a cancel row alone and names a card of the kind
  asked: four ask kinds it used to lose in every free sweep. Its other answers are unchanged.

Harness epoch 113; observation v52 (the faithful profile's `context_sha` moves with it); answer tool stays v32.

## Why

Four of the last week's defects were one fault found four times by accident. Reading for the class found the rest
before a paid game did. The audits are on the notes branch (`reviews/early-read-audit*-2026-12-20.md`).

## Evidence

- acceptance @ b8bd1c49: OUT=evidence/early-reads 23/23 stages PASS, 1520 Java, 1839 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- the keyword gauntlet, three arms of 29 games: 0 defect lines and 0 untested tries failed in each
- the sweep, 8 blocks of 40 decks (seeds fz1 to fz8), random then first-option policy, defect lines on main at
  29e3de8a and on this head: main 1, 0, 0, 3, 5, 2, 3, 4, 5, 0, 14, 2, 3, 92, 6, 9; this head 0, 0, 0,
  1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 90, 0, 0 (640 games). The 1 is the game capped while the first-option policy answers
  yes to "repeat?"; the 90 are one game where that policy twice sends an invalid card pick for collect evidence, the
  cast goes unpaid and the play is offered again (Not done)
- each fix has a test seen red first (MenuTruthTest grew from 41 to 79); the five suspects that were not defects
  are pinned: a recast at a new X, a held untested play returning when the board changes, the gift parts counted
  after a prompt is built, a pump spell paid by the creature it targets, Black Lotus alone
- puzzle lines replayed at epoch 113 on all five suites: rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3
  68 with 0 failed; forge-builtin 30 replayed, 2 failed (forge-PS_WAR1 and forge-PS_GRND, as at epoch 112).
  rules-RP_475's random-arm tape is re-recorded: with the gift promised its target ask has no "No target" row, so
  it has two options where the old tape expected three; the suite hash is unchanged
- the first acceptance run of this line failed two older tests (1505 of 1507): they arranged a life payment to
  fail at exactly the life needed, which is now legal; they start one life lower and keep every assertion

## Provenance

`HARNESS_EPOCH` 112 to 113; observation-faithful v51 to v52 (one state line, only when the seat may play a card
from another player's zone). Additive: a `t:"window"` row with reason `turn-cap`.

## Review

- review @ f750ab4c: MEDIUM (not real: pinned) and two LOW, fixed in af09e89e and 54d0ad35
- review @ 0216feaf: HIGH: the may-play listing named cards the seat may not see; fixed in 973c6dfd with a test
- review @ 5a3e1124: LOW: the land list was not filtered (a red test showed it was a real path; fixed in 83601e7b)
- review @ 266bb39e: MEDIUM: restricted mana judged before the cast; three LOW; all fixed in e6e09041, 41ec939c,
  c0a28b50, 406575fe
- review @ 406575fe: LOW: in the fake model a single pick whose cancel row is listed first now picks the cancel row

## Not done

- Owner decisions, not changed: the seat's controller reports itself to the engine as an AI (the engine drops
  cards flagged unsuitable for AI from random pools for it, asks multi-card fetches one card at a time, and takes
  the AI's default order of costs); the turn cap of 500 play decisions.
- Not tested: mana restricted to kicked spells; a paid play effect with a transformed face; Whispersteel Dagger.
- A lost cost choice (the fake model twice sent invalid cards for collect evidence) leaves the cast unpaid and the
  play is offered again: 90 failed payments in one sweep game.
- forge-PS_GRND's line is not re-recorded; forge-PS_WAR1 still fails (the random arm's even damage split).

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
