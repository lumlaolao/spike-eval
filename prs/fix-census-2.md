fix(harness): the 88 catches that returned a default in silence are counted

## What

Census part 2. The first census (in #499) put `Swallow.note` in the 207 empty catch blocks. It did not see a catch
that returns a default. 88 of those logged nothing: 54 in `LlmSpikeGui`, 12 in `SeatObservation`, the rest in the
bridges and tools. Each now calls `Swallow.note("<Class>.<method>#r<n>", e)` first and returns what it returned
before. Twelve are tagged `(expected)`: eight catches of NumberFormatException or InterruptedException, and four
that fired only on a model's malformed input, where the caller already answers the model.

## Why

Several of these build the play menu and answer "not playable" on any exception (`canActivateNow`,
`payableSpliced`, `modesPayable`, `restrictionsAllow`, the mana-source checks), two answer "payable", and four in
`SeatObservation` drop part of what the seat reads. The owner's rule is that a legal action is never hidden. Nothing
showed whether any of them had ever fired.

## Evidence

- acceptance @ e2e15418: OUT=/tmp/claude-0/-home-user/22e726ee-e849-5da1-9e84-ae6ffd3be8fb/scratchpad/wt-census/f2 22/22 stages PASS, 1377 Java, 1754 Python
  (TIER=full; canaries at their pins, so no default changed: seed 42 floor A/108/1828, random A/55/365)
- keyword gauntlet: 29 games, every game line `"swallowed":0`
- seven sites fired, all in tests or fake-model games and all input-parsing probes: `NativeTools.arguments`,
  `NativeTools.integer`, `NativeTools.parseTurn`, `LlmSpikeGui.isLoopbackEndpoint`, `LlmSpikeGui.parseNumberReply`,
  `MultiSeat.players`, `RulesTool.offset`
- none of the menu or observation sites fired in any free run; the lister (`silent_catches.py`) prints nothing now

## Provenance

none (no stamp moved; the game line's existing `swallowed` and `swallowed_sites` now include the `#r` sites)

## Review

- review @ e2e15418: CLEAN by the author's session, mechanically: a script compared every hunk of the diff with its
  parent and all 88 are one inserted `Swallow.note` call and nothing else; the four hand-tagged sites were read

## Not done

- The other 81 sites never fired in free play. They are counted now, and the canaries fail if one fires; only a paid
  game or a wider card pool reaches them.
- The fake-model acceptance stages other than the canaries print a note without failing on it.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
