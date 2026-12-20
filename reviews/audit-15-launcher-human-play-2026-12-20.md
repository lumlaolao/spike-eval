# Audit 15 (read-only, 2026-12-20): the launcher page and the play-against-the-model path

Read at perf/request-cost 6cdcb966. Nothing with a display can be run here; test_launcher.py (21) passes.

## Wrong
1. The Forge window plays Commander under Constructed rules. The launcher sends every Commander pod to
   run-llm-spike.sh with GAME_FORMAT=commander (eval/launcher.py:307-308, 326); `startGuiMatch` builds its rules
   with `guiRules`, hard-wired to GameType.Constructed (LlmSpikeGui.java:762-763, 1712, 1714). The Commander variant
   is applied only in MultiSeat.rules (MultiSeat.java:80-84), which only headless calls. Seats are registered with
   forCommander, but there is no command zone, no 40 life, no commander damage, while the seat is told Commander.
2. Seats A and B get the wrong names on the forge-window route: the launcher never sets DECK_A_NAME/DECK_B_NAME,
   so they read "Grixis Reanimator" and "Mardu Energy" whatever was picked (LlmSpikeGui.java:779-780).
3. Seats C and D on the same precon crash after the page says "Started": names come from the file name
   (MultiSeat.java:98-101) and a repeated name throws (:116-118); the error is only in the log file.
4. No price check or budget on either route; OPENROUTER_MAX_PRICE is stripped (launcher.py:304); any id matching
   the pattern launches, priced or not, with no limit.
5. Commentary goes to the launcher's log file, not the screen (launcher.py:369-371).
6. No control for reasoning effort, lookahead, memory tools, bo3 or a budget; "Games" becomes MATCH_GAMES, not a
   match with sideboarding.

## Suspect
The forge-window route does not strip AUTO_EXIT, SMART_BUDGET/FAST_BUDGET, PUZZLE, PROMPT_CACHE,
OPENROUTER_MODEL_CFG from the person's shell (play-vs-llm.sh:94-96 does). GET / hands the token to any loopback
client, so another local account could start a paid game. `--why` reads WHY: lines from raw_reply, which a tool
call may not have. The Forge window has never been run on a machine with a display.

## Read and found right
Egress consent only by the person's tick or their own shell/secrets, refused with a reason otherwise; bound to
loopback, Host and client checked, POST needs the token; no shell (argv list), strict model-id pattern, deck names
confined; any model id can be typed, list fetched on request; one human seat at A or B; impossible choices refused
with a reason; never scored; the page and script say the commentary shows the model's hand.

## Docs against code
README.md:89-92 (Commander in Forge from the page); SETTINGS.md:65 and :17.
