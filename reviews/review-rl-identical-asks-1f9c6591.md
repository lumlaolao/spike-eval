VERDICT: MEDIUM
HEAD: 1f9c6591

[MEDIUM] forge-overlay/forge-gui-desktop/src/main/java/forge/spike/OpenRouterBridge.java:492 and PlayerControllerLLM.java:10010  No automated test covers either wiring line; only the pure `askHeader` and the counter are tested.
  scenario: delete `rb.header("X-Harness-Ask", ...)` or the `newAsk()` call in askModel: LoopbackKeyTest and test_mtg_env stay green (the Python stub sets its own header), and the env silently returns to the old handling (twin swallowed, episode invalid, demo replay stops). The commit's 44-step board replay covers it once, by hand.
  fix: one Java test on the ContextLimitSeatTest pattern (loopback HttpServer, a real seat): record `ex.getRequestHeaders().getFirst("X-Harness-Ask")`; assert that two decisions carry two different non-null numbers and that a retry (first reply 500 or empty) carries the same one.
  confidence: CONFIRMED (read both test files; no test source names the header, grep)

[LOW] PlayerControllerLLM.java:10010  The comment "its retries and its lookup rounds carry it" is false for lookup rounds, reminders and corrections.
  scenario: AnswerTool.converse calls nativeModel.turn each round, and that lambda (PlayerControllerLLM.java:9914) calls askModel, so every round gets a new number. Only the bridge retries inside askModelUnstopped share one. Behaviour is right (each round is a distinct request); the comment, the ASK_ID javadoc, and "one number an ask" in README/ARCHITECTURE invite a wrong assumption.
  fix: "one number a model request: its retries keep it; each lookup round or reminder takes the next".
  confidence: CONFIRMED (read converse and nativeModel)

[LOW] OpenRouterBridge.java:142  The javadoc says ASK_ID is "null outside an ask", but nothing clears it: askModel's finally restores ASK_STOP only.
  scenario: a future send outside askModel would carry the previous number; if byte-identical to the last ask it would count as a retry and the episode would stay valid. No such caller exists today: every `.chat(`/`.ask(` on a seat's bridge goes through askModel.
  fix: `OpenRouterBridge.ASK_ID.remove()` in that finally, or correct the javadoc.
  confidence: CONFIRMED for the missing clear; no live effect found

[LOW] eval/rl/mtg_env.py:138-139  Stale counter comments: `deduped` is now also a numbered retry after the answer; `deduped_after_answer` is only an unnumbered one.
  fix: reword both.
  confidence: CONFIRMED (handler, same file)

Questions asked, no defect found:
1. Thread: the request is built in OpenRouterBridge.send on the thread that ran askModel. HttpDeadline uses sendAsync only after the request is built. ChatSessionBridge and HybridBridge delegate synchronously. DecisionsBridge does not send the header; the env sets an `openrouter:` model spec, so that lane does not reach it.
2. Same number, identical messages, different request: only the truncation retry and the reduced-max_tokens resend. The env always replies finish_reason "tool_calls" and never a context refusal, so neither fires; the old key had the same property. No regression.
3. Two seats: one AtomicLong per JVM, one ThreadLocal per thread, set before every ask; numbers are unique in a JVM, and the env has one server per JVM.
4. A numbered retry of the unanswered ask joins it (current is checked first). A new attempt changes the key's prefix. The unnumbered twin still gives valid=False (mtg_env.py:505-507).
5. The first new Python test goes red if the key drops ask_id. The second goes red if the numbered branch counts deduped_after_answer. The Java test goes red if askHeader drops the loopback check or the null check, or newAsk stops setting or incrementing. None is vacuous.
6. No HARNESS_EPOCH bump is right: its row covers what the seat is asked or shown and how its answer is carried out; a loopback-only header is neither.

SIMPLIFY: the Glacial Ray story is told in full in OpenRouterBridge.java (askHeader javadoc), mtg_env.py, test_mtg_env.py, README.md and ARCHITECTURE.md; keep it in README.md and the test, cut the others to one clause.
STANDARDS: docs/harness/ARCHITECTURE.md, the paragraph's last changed line was not rewrapped (well over 120 characters); rewrap. No script failure was checked for this.
NOT CHECKED: Java tests, the build and the 44-step replay of red_41fec2e6dc0b (no Java allowed during the acceptance run); "both red before" (tests not run on the old mtg_env.py). Ran: eval/tests/test_mtg_env.py, 56 tests OK in 33 s.
