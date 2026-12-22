# eval/rl: the harness as an RL environment

`MtgEnv` (`mtg_env.py`) exposes a Forge puzzle or game as `reset` / `step` with the engine's own verdict as the
reward. `rollout.py` plays episodes with a policy and writes trajectories for GRPO-style training and for
rejection-sampling SFT. `eval_only.py` keeps eval data out of the training data. Stdlib only, no model call, no
egress. Tests (stub JVM, no engine): `eval/tests/test_mtg_env.py`, `test_rollout.py`, `test_eval_only.py`.
Design and limits:
`eval/research/2026-11-06-rlvr-env-feasibility.md`; measurements: `eval/research/2026-11-07-rl-play-env.md`.

## Training your own model, start to finish

Everything here is free: no paid model, nothing leaves the machine. You bring the trainer and the GPU.

```bash
export FORGE_HOME=/root/forge
OUT=/tmp/build STAGES="classpath compile" bash eval/harness_acceptance.sh           # 1. a build (once per overlay)
python3 eval/rl/train_pool.py write --name train-v1 --boards runs/rl/pools/train-v1  # 2. the training boards
python3 eval/rl/demos.py --puzzles runs/rl/pools/train-v1 --build /tmp/build --jobs 3 \
    --out runs/rl/demos.jsonl                                                       # 3. their solutions, as steps
python3 eval/rl/rollout.py --puzzle runs/rl/pools/train-v1 --demos runs/rl/demos.jsonl --policy demo \
    --build /tmp/build --jobs 3 --out runs/rl/demo-rollouts.jsonl
python3 eval/rl/export.py sft runs/rl/demo-rollouts.jsonl --val 0.05 --out runs/rl/sft.jsonl   # 4. SFT data
# 5. fine-tune on sft.jsonl with your trainer, serve the checkpoint on 127.0.0.1:8000 (vLLM, SGLang)
#    as local/my-model, or reach a remote GPU with: ssh -L 8000:127.0.0.1:8000 box
RL_BASE_URL=http://127.0.0.1:8000/v1 RL_MODEL=local/my-model python3 eval/rl/rollout.py \
    --puzzle runs/rl/pools/train-v1 --demos runs/rl/demos.jsonl --from-end 4 --policy endpoint_policy:policy \
    --group-size 8 --build /tmp/build --jobs 3 --out runs/rl/r1.jsonl                # 6. attempts with rewards
python3 eval/rl/export.py rl runs/rl/r1.jsonl --val 0.05 --out runs/rl/rl1.jsonl    # 7. RL data; train; go to 6
```

Measured on the whole pool (988 boards, four cores, `--jobs 3`, 2026-12-22): step 2 takes half a minute, the
solutions of step 3 five minutes, and their replay through the seat (`rollout.py --policy demo`) an hour: 988
episodes, every one solved, 32,197 decisions. `sft.jsonl` is about 600 MB (30,727 examples, 1,470 held back for
validation with `--val 0.05`): each example carries the whole prompt and the tool list. The run's status lines
are on the `notes/session` branch (`evidence/rl-identical-asks/`); its 1 GB of output was not kept.

Then benchmark the checkpoint on puzzles it never saw:

```bash
OPENROUTER_BASE_URL=http://127.0.0.1:8000/v1 python3 eval/puzzles/puzzle_solve.py \
    --suite eval/suites/puzzles-hard-gen3-v2.json --split heldout --model openrouter:local/my-model \
    --budget-usd 1 --max-tokens 2048 --build /tmp/build --out runs/puzzles/my-model
python3 eval/puzzles/puzzle_score.py --suite eval/suites/puzzles-hard-gen3-v2.json --split heldout runs/puzzles/my-model
```

- `openrouter:local/<name>` is the spec of a model you serve yourself: the lane speaks the OpenAI chat protocol, sends
  no key to loopback, needs no egress opt-in and costs $0. It is refused when `OPENROUTER_BASE_URL` is not loopback.
  `run_batch.py` takes it too, for whole games against Forge's AI. The server must serve that name and parse tool calls; for vLLM and a
  Qwen model: `vllm serve <checkpoint> --served-model-name local/my-model --enable-auto-tool-choice
  --tool-call-parser hermes --max-model-len 16384`.
- The training prompt is the benchmark's: the same seat code writes both. On one puzzle played both ways every
  request had equal `messages` (8 of 8) and the rollout keeps the harness's own `tools` (`answer` and `set_plan`),
  because a chat template writes them into the prompt. That holds for `puzzle_solve.py` without `--memory-tools`;
  `run_batch.py --memory-tools --lookahead` offers lookups this environment never trains.
- `--max-tokens`: the harness asks for 32,000 by default, which a server with a smaller context refuses. A prompt on
  the generated boards is 5,000 to 6,200 tokens with its tool list.
- Score both the untrained and the trained checkpoint, and report the floors beside them
  (`.claude/rules/eval.md`). Compare on the test families (`eval_only.TEST_FAMILIES`), which no training board uses.

## Demonstrations and the curriculum

A random policy solves almost none of these boards from the start, so a group's rewards are all 0 and teach nothing.
`demos.py` plays each board's proven line through the engine once and stores the answers; `--from-end K` plays the
demo up to K decisions before its end and hands the policy the rest. Steps the demo played are not in the trajectory
(`prefix_steps` on the episode record). Raise K as the solve rate rises (`demos.Curriculum`: up by 2 at a 50% solve
rate).

Solved by the random policy, 6 boards x 10 attempts each (harness epoch 118, 2026-12-21; the floor to beat):

| start | drain | drain | red | red | splice | storm | all |
|---|---|---|---|---|---|---|---|
| 2 from the end | 8/10 | 7/10 | 4/10 | 5/10 | 2/10 | 3/10 | 29/60 |
| 4 from the end | 9/10 | 9/10 | 1/10 | 4/10 | 4/10 | 0/10 | 27/60 |
| 8 from the end | 1/10 | 3/10 | 0/10 | 1/10 | 0/10 | 0/10 | 5/60 |
| the beginning | 0/10 | 0/10 | 0/10 | 0/10 | 0/10 | 0/10 | 0/60 |

A demo belongs to the interface it was recorded on. A step whose question wants another field, or whose picked options
now read otherwise, is refused (`mtg_env.prefix_mismatch`); a changed number, keep or split question is not noticed.
Record the demos again after a rebuild.

## The training pool

`eval/rl/pools/<name>.json` lists fresh boards from the puzzle generator by hash. `train_pool.py draw` makes
candidates, `seal` keeps those whose line solved in the engine and writes the manifest, `write` draws the same files
again from it. The guard lets a generated board train only if a manifest lists its bytes.
A board is refused, when drawn, sealed and written, if any suite board, open or held out, has all its nonbasic cards
but one (whatever their zones) or all the steps of its solution but two (whatever their order). The families of the third hard suite (`equip`, `infect`,
`landfall`, `tokens`) are never drawn and never train, their open boards included: a trained model meets them for the
first time in the benchmark. Solving new boards of a trained family shows it learned the family; only the test
families show more than that.

- `train-v1`: 988 boards (red 450, storm 257, ping 200, elf 25, grave 25, splice 20, copy 6, fling 5), 32,197 decisions
  in their lines. It has no `drain` board: that generator picks from so few cards that every fresh board was a near-copy of a
  suite one. So `drain` is unseen too, when only this pool trains.
- **The suites' generated boards do not train, `open` ones included**: 106 of the 240 are less than 2 cards from a
  held-out one. They stay a development set. Forge's own open puzzles and the rules boards may train.

## From rollouts to a training file

`export.py sft` writes one line a decision of each solved episode, `{"messages", "tools"}`, the chat format trainers
read. A call's arguments are an object, as TRL and the Hugging Face chat templates want; `--string-arguments` writes
the JSON string OpenAI's protocol uses. Load the file so that the keys one row lacks are not filled with nulls
(TRL, "Dataset formats", tool calling; `datasets` 4.7 or newer):

```python
rows = [json.loads(l) for l in open("runs/rl/sft.jsonl")]
data = Dataset.from_list(rows, on_mixed_types="use_json")      # then SFTTrainer(train_dataset=data, ...)
```

Train on the last assistant message only: the rest of each line is the prompt. Checked on 2026-12-21 with 180 decisions
of 4 pool boards: `datasets` gave every row back equal, and under the Qwen2.5 and Qwen3 chat templates the prompt is a
prefix of the full text and the answer a `<tool_call>` block. A decision is 5,000 to 6,200 tokens, median 5,200. The
Qwen3 template writes an empty `<think>` block before the call, so that model learns to answer without thinking.

`export.py rl` writes every trainable episode's decisions with
`group`, `reward` and the group-relative `advantage`. `--val F` holds out whole puzzles. Each episode is judged by
the guard again before it is written.

## How it works

The game JVM (`LlmSpikeHeadless`, the real seat code, nothing in `forge-overlay/` changed) is told its model is a
loopback endpoint (`OPENROUTER_BASE_URL=http://127.0.0.1:<port>/v1`, `openrouter:rl/policy`; loopback needs neither
the egress opt-in nor a key, and the env removes both from the JVM's environment). Every decision the engine asks of
the seat is one blocking chat-completions request. The env's server parks it:

- **observation** = the request: `messages` (resent in full each time), the parsed legal set `legal` (via
  `fake_model_server.Policy.decision_props`, plus each option's text) and the `answer` tool `schema`.
- **action** = the `answer` call written back as the reply.
- **done** = the JVM exits; the reward is read from the puzzle result row (`solved` = 1) or the game line
  (`winner == "A"` = 1).

Settings are pinned so that every request is a decision (`mtg_env.DECISION_ONLY`): `MEMORY_TOOLS=0 RULES_TOOL=0
LOOKAHEAD=0`, `ANSWER_TOOL=1`, and `NATIVE_TOOLS=1` (the `answer` function travels with the native tools; with 0 the
seat is on the text lane and the env's tool-call reply is never read). The env replies only with `answer`, so the
lookup functions the request also offers are never called. The JVM's environment is the shell's minus every
`OPENROUTER*`, `PZL_*`, `FORK_*`, `CLAUDE_*` name and `run_batch.PINNED_ENV_KEYS` / `RUN_DEFINING_KEYS`
(`scrubbed_environ` raises if `run_batch` cannot be imported). The server accepts only loopback, and refuses a
request that carries an `Authorization` header.

A retried request is the same decision: it joins the parked ask, or is replied with the answer that ask got
(`info["deduped"]`). The bridge numbers its requests on a loopback endpoint (`X-Harness-Ask`: one number a model
request, kept by its retries), so two requests whose messages are byte-identical are two decisions: a solution that
splices two Glacial Rays onto one spell asks the same target question twice with nothing changed between. A request
with no number (a build from before 2026-12-22) that repeats the one just answered cannot be told from such a
decision; it is replied with that answer, counted in `info["deduped_after_answer"]`, and the episode is
`valid=False`.

```python
import sys; sys.path.insert(0, "eval/rl")
from mtg_env import MtgEnv
import mtg_env                         # the build: an acceptance run's OUT directory
env = MtgEnv(launcher=mtg_env.JvmLauncher("/tmp/build", "/root/forge"))
obs = env.reset(puzzle="eval/puzzles/hard/gen/drain_08bba3eb8d53.pzl", seed=1)   # seed = the attempt seed
done = False
while not done:
    obs_next, reward, done, info = env.step({"option": 2})   # or 2, [1, 3], True, {"blocks": []}
    obs = obs_next
env.close()
```

`obs = {"episode", "step", "messages", "legal", "schema", "tools", "kind"}`.
`legal` is `{"field": "option", "options": [{"n": 1, "text": "PASS"}, ...]}`; `field` is one of `option`, `options`
(with `min`, `max`; `alone` lists a row that is picked by itself, never as one of the N: the cancel row of a cost or
target ask; `repeat` is true when a row may be named more than once), `number` (`min`, `max`), `amounts` (`count`,
`total`), `keep`, `blocks`, `card` (the last three have no closed list). `kind` is `"correction"` when the engine
refused the previous answer and re-asks (the message list ends with the error). An action is the `answer` call's
arguments (a dict), or an int (`option` / `number`), a list (`options` / `amounts`), a bool (`keep`). An illegal
action is not filtered by the env: the engine refuses it and the next observation is a correction, which is itself a
step.

A non-final `step` returns `info = {"step", "args", "accepted"}`: `accepted` is False when the next observation is a
correction, i.e. the engine refused `args`. The engine takes a second refusal of the same decision as lost and
decides with a fixed legal option (`AnswerTool.converse`, "two invalid replies").

On `done`, `step` returns `(None, reward, True, info)`. The reward is 1.0 for a **valid** solved puzzle / won game
(identity A), else 0.0. `info["valid"]` is False, and the episode must not be trained on, for: a capped game or a
draw, a missing result row or game line, a step timeout, a solve tainted by a deck-out, a decision lost to a dead
bridge (`bridge_down_decisions` in the puzzle row, `bridge_down_decisions_a` in the game line) or a routing filter
(`routing_refusals`, the puzzle row only: the game line has no such field), a decision the harness took with its fixed option after two refused answers
(`info["lost_decisions"]`, counted from the game's own decision rows, `answer_via == "lost"`), and a JVM that did
not exit 0 (a finished puzzle or game exits 0: `LlmSpikePuzzle`, `LlmSpikeHeadless`; the code is `info["jvm_rc"]`).
Also in `info`: `stamps` (the row's or game line's `engine_sha`, `overlay_sha`, `harness_epoch`,
`observation_version`, `pzl_sha256`, whichever it carries), `status`, `solver_actions`, `decisions`, `deduped`, `deduped_after_answer`, `corrections` (refused
steps), `step_ms_median`, `step_ms_max`, `startup_s`, `episode_s`.

## Eval-only data

`MtgEnv.reset` calls `eval_only.reasons` for every episode and raises `EnvError` unless `allow_eval_only=True`, in
which case the episode's `info["eval_only"]` lists the reasons and `rollout` writes them on the episode record; no
reader trains on such an episode. So a trainer's own loop hits the guard, not only the command line. It refuses:

- a **seed** in `eval/seed_policy.py`'s reserved blocks or in any bank `eval/seed_registry.py` marks eval-only (the
  STR-AI panel seeds 7800-7999 are in the registry only); a puzzle's attempt seed counts;
- a **deck** declared `held-out` in `eval/holdouts.json` (painter, sneak-and-show), by slug or by **content**: the
  sha256 of the deck's sorted, stripped, non-blank, non-comment lines, so a renamed, reordered or re-spaced copy is
  refused too (an unreadable deck file is refused). The match is an exact multiset of card lines: a deck with one
  card changed, or in another format, escapes it;
- a **game with no deck**: it would play the launcher's default decks, which the guard cannot see, so a game episode
  without `deck=` is refused (`allow_eval_only` marks it instead);
- a **puzzle** by its bytes: the file's sha256 is looked up among every suite record's `pzl_sha256`, so a renamed
  copy keeps its split; it is heldout if any record with those bytes says heldout, and a puzzle no record lists is
  refused too (its split is unknown). Every suite file with a `puzzles` list counts, and only `split: "open"` passes
  (another split, or none, is refused).

The readers do not trust the `eval_only` key. Each episode record carries `guard` (the version), `seed`, the puzzle's
`puzzle_sha256` (or `stamps.pzl_sha256`) and a game's `deck` / `deck_sha256`; `load_episodes` drops an episode with no
`guard` field (counted on stderr; `rollout.py --append` refuses a file that holds only such episodes), and `trainable` (so `sft_examples` and `grpo_groups`, also for a list built by hand) runs
`eval_only.episode_reasons` on those fields again: an unmarked panel-seed, held-out-deck or heldout-puzzle episode
trains nothing. The recorded hashes are cross-checked where possible: `puzzle_sha256` and `stamps.pzl_sha256` are
both judged (and a reason is added when they differ), and when the recorded puzzle or deck path can be read, its hash is
computed again and a disagreement is a reason (a missing file falls back to the recorded hash). This stops accidents,
not a deliberate forgery of a whole line: someone who rewrites the seed, the hashes and the file can pass.
`extra_env` is checked once, at construction; a later edit of `env.extra_env` skips that check (the same class as a
forged episode line: it stops accidents, not a deliberate edit).
`MtgEnv` has no constructor argument that turns the guard off and no attribute to replace (a test patches
`eval_only.reasons`); `extra_env` cannot set `PUZZLE`, `PZL_SEEDS`, `GAME_SEED`, `DECK_A`, `DECK_B`, `DECK_A_NAME` or
`DECK_B_NAME` (`ValueError`), so it cannot change the start the guard judged.

`reset(seed=<n>, deck=<file>)` runs a full game against Forge's AI with the same machinery. It has run once against
a JVM (G1 in the research note: one game, a loss, 38 decisions) and otherwise against the stub.

`MtgEnv(attempts=G)` plays a puzzle's G attempts (seeds s..s+G-1) in one JVM: an attempt is then about 1.5 s instead of
the 15 to 25 s a fresh JVM takes on a loaded machine, and its log is the fresh JVM's, byte for byte (two seeds
compared). `rollout.py` does this for each group and plays `--jobs` groups at once, about 1 GB each. Run the JVM only under the shared lock on a shared machine
(`~/.forge-agent-lock`); `rollout.py` does not take it.

## Trajectory format (`rollout.py`)

```
python3 eval/rl/rollout.py --puzzle P.pzl [--puzzle Q.pzl] --group-size 8 --policy random --out runs/rl/r.jsonl
```

One JSON object per line; an episode's step lines come first, then its episode line (stream-friendly):

```
{"type":"step","episode_id":"3f9a1c2e:drain_08bb#3","group":"drain_08bb","step":2,"kind":"decision",
 "messages":[...],"legal":{...},"action":2,"args":{"option":2},"accepted":true}
{"type":"episode","episode_id":"3f9a1c2e:drain_08bb#3","run_id":"3f9a1c2e","group":"drain_08bb","puzzle":"...pzl",
 "seed":4,"puzzle_id":"drain_08bb","puzzle_sha256":"...","reward":0.0,"valid":true,"n_steps":9,
 "stamps":{"engine_sha":"...","overlay_sha":"...","harness_epoch":"...","pzl_sha256":"..."},"guard":3,"info":{...}}
```

A game episode has `seed` and, when a deck was given, `deck` and `deck_sha256` instead of the puzzle fields. `guard` is
`eval_only.GUARD_VERSION` and is on every episode. `eval_only` (a list of reasons) appears **only** on an episode played
with `--allow-eval-only` whose start was eval data; a clean episode has no such key.

`group` is the puzzle (one group = `--group-size` episodes of the same puzzle with attempt seeds 1..G); in game mode
a group is G **different** games (seeds s..s+G-1, `group` = `game-<s>`), not G attempts at one start, so its
advantage compares different positions. A run refuses a group it would play twice (a puzzle given twice, game seeds
that overlap). The episode record carries `stamps`; `--append` refuses to add to a file whose episodes ran on other
stamps (a rebuilt engine, another interface epoch), and to a file that already mixes them. `args` is the
exact `answer` call made; `accepted` is False for a step the engine refused. The episode id starts with a run id (a
uuid per `rollout.py` invocation), and `--out` must be empty unless `--append`, so a crashed run's orphan step lines
cannot be glued to a later episode; `load_episodes` also drops pending step lines when a step 1 arrives, and an
episode whose steps are not numbered 1..`n_steps`. An episode is written whole when it ends, and `--append` starts a
new line if the file does not end in one (a crashed run's cut line). `rollout.py` refuses eval-only data (above);
`--allow-eval-only` plays it for a floor measurement. Readers in `rollout.py`:

- `load_episodes(path)` -> episode records with their `steps`.
- `grpo_groups(episodes)` -> `{"<run_id>:<group>": [{episode_id, reward, advantage, steps}]}` (one run's episodes: another
  run may have played another policy) over trainable episodes (valid, no
  lost decision, not `eval_only`, and clean when `eval_only.episode_reasons` judges it again), with the group-relative advantage `(r - mean) / (std + 1e-6)`
  (`normalize=False`: `r - mean`). 4 solved of 40 gives +3.0 and -0.33. A group with equal rewards (every hard puzzle
  under the random policy) has advantage 0 everywhere: no signal. So has a group left with **one** valid episode
  after the others were dropped (a lost decision, a dead bridge): its mean is its own reward. Pick puzzles with
  a random-policy solve rate strictly between 0 and 1 (`baselines.random` in `eval/suites/*.json`) and watch the
  count of dropped episodes: dropping the unlucky ones biases a group. `steps` holds only the steps the engine
  took (a step with `accepted: false` is dropped, as in `sft_examples`).
  Train on each step's `(messages, args)` weighted by the episode's advantage (the policy's per-step log-prob of
  the `answer` call given `messages`).
- `sft_examples(episodes)` -> rejection sampling: for every trainable solved episode, one chat example per
  **accepted** step, `messages` plus the assistant `answer` tool call. A step the engine refused is never an example.

The floor to report beside any trained policy's solve rate is the random policy's on the same puzzles (and `first`,
`pass`): `eval/rl` numbers without it are not scores (`.claude/rules/eval.md`). Train on `open` puzzles only (the suites' `split`) and on seeds
outside every eval-only block ("Eval-only data").

## Plugging in a trained policy

`--policy endpoint_policy:policy` asks an OpenAI-compatible server on this machine (above). Anything else is a function:

A policy is any callable `obs -> action`. For a model behind vLLM or HF transformers, turn the observation into the
prompt (`obs["messages"]`, tool schema `obs["schema"]`), sample, and map the output to an action. Constrained
decoding to `obs["legal"]` gives the mask:

```python
# my_policy.py
def policy(obs):
    lg = obs["legal"]
    if lg.get("field") == "option":
        allowed = [o["n"] for o in lg["options"]]
        n = my_model.sample_choice(obs["messages"], allowed)       # vLLM guided_choice / logits restricted
        return {"option": n}
    return rollout._fallback(lg, None)                              # keep / number / blocks: your own head
```

`python3 eval/rl/rollout.py --policy my_policy:policy ...` uses it from the command line, or in a trainer:

```python
env = MtgEnv(call_timeout_ms=900000, step_timeout_s=300)       # the JVM waits this long for a reply
for puzzle in batch:      # an eval-only puzzle or seed raises EnvError here (allow_eval_only=True marks it instead)
    for g in range(G):
        recs.append(rollout.run_episode(env, policy, puzzle_id, f"{puzzle_id}#{g}", out, {"puzzle": puzzle, "seed": g + 1}))
```

The JVM waits `call_timeout_ms` per request, then re-asks (the env dedupes) and after three attempts takes a fixed
legal option, which the result row records; keep `step_timeout_s` above the policy's slowest generation.
