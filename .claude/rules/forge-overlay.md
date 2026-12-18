---
paths:
  - "forge-overlay/**"
  - "engine-patches/**"
  - "install.sh"
---

# Working on the overlay (the harness's Java)

Acceptance compiles your worktree's overlay and the engine patches into its own OUT: iterate with
`FORGE_HOME=/root/forge bash eval/harness_acceptance.sh` alone (the check tier, about 90 s), no `install.sh` or `mvn`.
Those (`install.sh`, then `(cd /root/forge && mvn -q -pl forge-gui-desktop -am install -o -DskipTests
-DskipLaunch4j)`) are for the GUI and `play-vs-llm.sh`, and once per landing: checkstyle runs only there.

Never build the checkout while a game runs (`pgrep -f LlmSpikeHeadless`), and never run acceptance beside a paid game
(its load makes the game's timing no evidence; `docs/STANDARDS.md` section 6).

## Engine patches

Where the seat has no hook: a diff in `engine-patches/` (`docs/harness/ENGINE-PATCHES.md`); card scripts never.

## Gotchas that cost days

- Pass priority with `null`, never an empty list (it spins the engine's loop); set targets before returning a cast
  (`ensureTargetsSet`), or it fizzles.
- A failure takes a fixed legal option, never Forge's AI (every `[FALLBACK->AI]` is a bug). What is offered is what the
  engine allows (`legallyPayable`): every count, mode or target offered is payable, so no answer fails the cast.
- No model ask while pricing. A hook reached from a snapshot build or an affordability test returns a fixed answer
  (`PRICING_FOR_SNAPSHOT`); set it by saving and restoring, never by clearing.
- Fields read after `evalDec` are cleared by it (`lastPicks`): return locals.
- `GoldenChecksToolTest` reruns the golden checks with the game log on.

## When a change alters what the seat sees or how its answer is carried out

- Bump the stamp that covers it (`eval/versions.py` lists them; `docs/harness/VERSIONS.md` is generated). Move
  `HARNESS_EPOCH` once per landing that changes what the model sees, not once per PR, with a dated line in the
  constant's comment and `HARNESS_EPOCH_PIN` in `eval/harness_acceptance.sh` (the one place acceptance pins it).
- A canary that moves because an automatic path changed on purpose is re-pinned in `eval/harness_acceptance.expected`
  with a dated reason there; never to make a run pass. Update `docs/harness/ARCHITECTURE.md` in the same change.
- Write the test first, from the recorded row, and watch it fail (`GoldenChecksTest`, `LineFindingProbeTest`).
