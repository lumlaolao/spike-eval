fix(rl): two asks with identical messages are two decisions in the training env

## What

- **The training guide's first step runs to the end.** The demo replay of the training pool
  (`eval/rl/rollout.py --policy demo`, step 3 of `eval/rl/README.md`) stopped at board 365 of 988 on main.
- **Why it stopped:** a solution that splices two Glacial Rays onto one spell asks the same target question twice
  with nothing changed between. The env's server took the second request for a retry of the first, replied with
  the first answer and never showed it to the policy. A demo was then one step out of line (`DemoError`); for any
  other policy the episode was marked `valid=False`, so such a board could never train.
- **The fix:** the bridge numbers the seat's asks and sends the number in a header (`X-Harness-Ask`) to a
  loopback endpoint only; a provider is sent nothing new. The env's server keys a request on it: the same number
  is a retry, a new number is a new decision whatever its messages. A request with no number (an older build)
  keeps the old handling and marks the episode.

## Why

Found by running the guide's steps 2 to 4 on main after PR #515, on the whole pool:
`demos.DemoError: the demo answered `option`, the engine asks `options`` on `red_41fec2e6dc0b` (two Glacial Rays
spliced onto Lava Spike: three target answers recorded, two asked). The owner is about to train on this pool.

## Evidence

- acceptance @ @@SHA9@@: OUT=/tmp/claude-0/s/443346542116/scratchpad/acr/@@OUT@@ @@N@@/@@N@@ stages PASS, @@J@@ Java, @@P@@ Python
- The failing board replays all 44 steps of its demo on this build; on main it stops at step 14.
- @@FULL@@
- Two stub runs in `test_mtg_env.py`, both failing before the change: identical messages with new numbers reach
  the policy as two decisions (it saw one); the same number sent again after its answer is a retry and the episode
  stays valid (it was marked invalid).

## Provenance

none: nothing the seat is asked or shown changes and no answer is carried out differently, so HARNESS_EPOCH stays
121 and the v2 suites' floors stand. The overlay changes (one header on loopback), so builds differ from the one
the floors were measured on.

## Review

- review @ @@SHA9@@: @@REVIEW@@

## Not done

- The two identical target questions are not told apart in their wording (both read "Choose the TARGET for Lava
  Spike ... deals 2 damage"): the same effect twice, so either order is the same play.
- Branch `fix/effect-cast-costs` (harness epoch 122: costs and refusals of spells cast by an effect, targets
  chosen at random, numbers a cast announces) is not in this PR: it needs the suites measured again first.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
