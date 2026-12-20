package forge.spike;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The answer tool: every decision is answered by one call, checked against that decision. */
public class AnswerToolTest {

    private static NativeTools.Turn calls(NativeTools.Call... cs) {
        return NativeTools.Turn.ofCalls(Arrays.asList(cs));
    }

    /** Tool definitions open the prompt-cache prefix: one decision's list must be byte-identical to the
     *  next one's, whatever kind each is, or every call rewrites the whole cache. */
    @Test
    public void everyDecisionOffersTheSameToolsSoTheCacheHolds() {
        String one = new AnswerTool.Ask(AnswerTool.Spec.one(4), false).definitions().toString();
        String blocks = new AnswerTool.Ask(AnswerTool.Spec.blocks(List.of("Bear"), List.of("Goblin", "Elf")), true).definitions().toString();
        String keep = new AnswerTool.Ask(AnswerTool.Spec.keep(), true).definitions().toString();
        Assert.assertEquals(blocks, one);
        Assert.assertEquals(keep, one);
        Assert.assertTrue(one.contains("\"name\":\"answer\"") && one.contains("\"name\":\"set_plan\""));
    }

    /** A tool ask carried "Reason briefly, then call `answer` (...)" and then the ANSWER line saying it again
     *  (2026-10-16 review M1): a reasoning cap and the instruction twice. The text tail is removed; the one
     *  answer line is the ANSWER line the ask appends. */
    @Test
    public void aToolAskCapsNoReasoningAndSaysHowToAnswerOnce() {
        String text = "Keep or mulligan? Reason briefly, then end with EXACTLY: KEEP or MULLIGAN\n";
        String out = AnswerTool.rephrase(text, AnswerTool.Spec.keep(), false);
        Assert.assertEquals(out, "Keep or mulligan?\n");
        Assert.assertNull(AnswerTool.textFormatLeak(out));
        String play = "Options:\n  1) PASS\n" + PlayerControllerLLM.PLAY_PROMPT_TAIL;
        Assert.assertFalse(AnswerTool.rephrase(play, AnswerTool.Spec.one(1), false).contains("Reason"));
    }

    /** The tool-use suite measures the same two functions the seat is offered (eval/tooluse/answer_tools.json,
     *  next to the lookups' tools.json). */
    @Test
    public void theFixedFunctionsMatchTheToolUseSuite() throws IOException {
        String path = System.getProperty("harness.tooluse.json");
        if (path == null) throw new SkipException("-Dharness.tooluse.json not set");
        JsonArray suite = JsonParser.parseString(new String(Files.readAllBytes(Paths.get(path).resolveSibling("answer_tools.json")),
                StandardCharsets.UTF_8)).getAsJsonArray();
        Assert.assertEquals(suite, new AnswerTool.Ask(AnswerTool.Spec.one(2), false).definitions(),
                "AnswerTool's fixed functions differ from eval/tooluse/answer_tools.json");
    }

    /** A yield says when the seat is still asked as the play loop does it (#399): its own main phase asks only once the
     *  stack is empty (its own triggers pending are passed), and end-of-turn covers this turn's end step. */
    @Test
    public void theYieldSaysWhenTheSeatIsStillAsked() {
        String fixed = new AnswerTool.Ask(AnswerTool.Spec.one(2), false).definitions().toString();
        AnswerTool.Spec play = AnswerTool.Spec.one(3);
        play.yield = true;  // the play ask's own schema (playSpec.yield): the copy a per-decision seat is sent
        String perDecision = AnswerTool.definition(play).toString();
        for (String text : new String[] {fixed, perDecision}) {
            Assert.assertFalse(text.contains("your own main phases always ask too"), text);
            Assert.assertTrue(text.contains("your own main phase asks again once the stack is empty"), text);
            Assert.assertTrue(text.contains("end-of-turn lasts through this turn's end step"), text);
        }
        // The legacy profiles are frozen (owner, 2026-12-17): the text arm's hint states the same rule (review R14).
        Assert.assertTrue(PlayerControllerLLM.YIELD_HINT.contains(AnswerTool.YIELD_RULE),
                "the text arm's hint states the rule the play loop follows");
    }

    @Test
    public void aCallIsCheckedAgainstItsDecisionAndAMistakeIsExplained() {
        AnswerTool.Spec s = AnswerTool.Spec.one(3);
        Assert.assertEquals(AnswerTool.validate(s, "{\"option\":2}").answer.option, Integer.valueOf(2));
        Assert.assertTrue(AnswerTool.validate(s, "{\"option\":4}").error.contains("1-3"));
        // The fixed schema names every field, so the model can pick the wrong one: one number in `options` is read as
        // meant, two are refused with the right field named (critique T2; slipsOfFormAreReadAsMeant).
        Assert.assertEquals(AnswerTool.validate(s, "{\"options\":[2]}").answer.option, Integer.valueOf(2));
        String wrong = AnswerTool.validate(s, "{\"options\":[1,2]}").error;
        Assert.assertTrue(wrong.contains("`option`"), wrong);
        // Another kind's field beside the right one is ignored, not a lost decision; so is an unknown field (T2).
        Assert.assertEquals(AnswerTool.validate(s, "{\"option\":1,\"options\":[]}").answer.option, Integer.valueOf(1));
        Assert.assertEquals(AnswerTool.validate(s, "{\"option\":1,\"bogus\":1}").answer.option, Integer.valueOf(1));

        AnswerTool.Spec many = AnswerTool.Spec.many(4, 1, 2);
        Assert.assertEquals(AnswerTool.validate(many, "{\"options\":[3,1]}").answer.zeroBased(), List.of(2, 0));
        Assert.assertTrue(AnswerTool.validate(many, "{\"options\":[]}").error.contains("between 1 and 2"));
        Assert.assertEquals(AnswerTool.validate(AnswerTool.Spec.keep(), "{\"keep\":false}").answer.keep, Boolean.FALSE);
    }

    /** One illegal call gets the reason and one more round in the same conversation; the tool list the
     *  model sees does not change between those rounds. A plan set alongside is kept. */
    @Test
    public void anIllegalCallIsCorrectedInTheSameConversation() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        List<String> plans = new ArrayList<>();
        ask.planSink = plans::add;
        List<String> toolLists = new ArrayList<>();
        List<String> lastMessages = new ArrayList<>();
        NativeTools.Turn[] script = {
                calls(new NativeTools.Call("c1", "set_plan", "{\"goal\":\"win\",\"next\":\"attack\"}"),
                      new NativeTools.Call("c2", "answer", "{\"option\":7}")),
                calls(new NativeTools.Call("c3", "answer", "{\"option\":3}")),
        };
        int[] round = {0};
        String reply = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> {
            toolLists.add(tools);
            lastMessages.add(messages);
            return script[round[0]++];
        }, null, (req, res) -> { });
        Assert.assertEquals(reply, "CHOICE: 3");
        Assert.assertEquals(ask.via, "tool");
        Assert.assertEquals(ask.invalid, 1);
        Assert.assertEquals(plans, List.of("GOAL: win NEXT: attack"));
        Assert.assertEquals(toolLists.get(1), toolLists.get(0));
        JsonArray second = JsonParser.parseString(lastMessages.get(1)).getAsJsonArray();
        String last = second.get(second.size() - 1).getAsJsonObject().get("content").getAsString();
        Assert.assertTrue(last.startsWith("ERROR: option 7 is not on the list"), last);
    }

    /** A seat that keeps its conversation (TURN_CHAT) replays an answered ask as it happened. Every tool
     *  call in it needs its result, or the next request is not a valid tool-call sequence; the answering
     *  message with its reasoning must be there (OpenRouter: pass reasoning_details back unchanged, in order). */
    @Test
    public void anAnsweredAskKeepsItsCallsResultsAndReasoning() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(4), true);
        ask.planSink = p -> { };
        NativeTools.Turn t = calls(new NativeTools.Call("c1", "set_plan", "{\"goal\":\"win\",\"next\":\"storm\"}"),
                new NativeTools.Call("c2", "answer", "{\"option\":2}"));
        JsonObject withReasoning = JsonParser.parseString(t.messageJson).getAsJsonObject();
        withReasoning.add("reasoning_details", JsonParser.parseString("[{\"type\":\"reasoning.encrypted\",\"data\":\"abc\"}]"));
        NativeTools.Turn turn = new NativeTools.Turn(null, withReasoning.toString(), t.calls);
        Assert.assertEquals(AnswerTool.converse("DECISION", ask, (u, m, tools, allow, r) -> turn, null, (a, b) -> { }), "CHOICE: 2");
        JsonArray tr = ask.transcript;
        Assert.assertNotNull(tr);
        Assert.assertEquals(tr.get(1).toString(), withReasoning.toString(), "the answering message is kept byte for byte");
        Assert.assertEquals(tr.size(), 4, "question, the answering message once, then one result per call: " + tr);
        Assert.assertEquals(tr.get(2).getAsJsonObject().get("role").getAsString(), "tool");
        Assert.assertEquals(tr.get(3).getAsJsonObject().get("role").getAsString(), "tool");
        java.util.Set<String> results = new java.util.HashSet<>();
        for (JsonElement m : tr) if (m.getAsJsonObject().has("tool_call_id")) results.add(m.getAsJsonObject().get("tool_call_id").getAsString());
        Assert.assertEquals(results, java.util.Set.of("c1", "c2"), "a result for every call");
        Assert.assertTrue(tr.get(tr.size() - 1).getAsJsonObject().get("content").getAsString().startsWith("Answer recorded: CHOICE: 2")
                || tr.get(tr.size() - 2).getAsJsonObject().get("content").getAsString().startsWith("Answer recorded: CHOICE: 2"), tr.toString());
    }

    /** frontier5, GLM 5.3 on hard-elf2 (2026-10-26): one reply held `answer {lines}` (no option) and then
     *  `answer {option: 14}`. Only the first was read, so the legal second was refused ("one answer per
     *  decision"), the reply counted invalid, and after the retry did the same the decision was lost to PASS:
     *  main phase 1 skipped, the board lost. The first call in a reply that validates is the answer. */
    @Test
    public void aLegalAnswerAfterAnIncompleteOneInTheSameReplyIsTheAnswer() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        String reply = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> calls(
                new NativeTools.Call("c1", "answer", "{\"lines\":\"Heritage Druid + Nettle Sentinel ramp\"}"),
                new NativeTools.Call("c2", "answer", "{\"option\":2,\"why\":\"start the engine\"}")),
                null, (req, res) -> { });
        Assert.assertEquals(reply, "WHY: start the engine\nCHOICE: 2");
        Assert.assertEquals(ask.via, "tool");
        Assert.assertEquals(ask.invalid, 0, "a reply that answered is not an invalid one");
        Assert.assertFalse(ask.lost);
        java.util.Map<String, String> results = toolResults(ask);
        Assert.assertEquals(results.keySet(), java.util.Set.of("c1", "c2"), "a result for every call, the unused one too");
        // Its fields (here its `lines`) are not merged into the answer, and its result says so rather than "call again".
        Assert.assertTrue(results.get("c1").startsWith("Not used: a later `answer` call"), results.get("c1"));
    }

    /** A legal `answer` call followed by an illegal one: the first is the answer, and every call has a result. */
    @Test
    public void aLegalAnswerBeforeAnIllegalOneIsTheAnswer() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        String reply = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> calls(
                new NativeTools.Call("c1", "answer", "{\"option\":1}"),
                new NativeTools.Call("c2", "answer", "{\"option\":9}")),
                null, (req, res) -> { });
        Assert.assertEquals(reply, "CHOICE: 1");
        Assert.assertEquals(ask.invalid, 0);
        Assert.assertEquals(toolResults(ask).keySet(), java.util.Set.of("c1", "c2"));
    }

    private static java.util.Map<String, String> toolResults(AnswerTool.Ask ask) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        for (JsonElement e : ask.transcript) {
            JsonObject m = e.getAsJsonObject();
            if (m.has("tool_call_id")) out.put(m.get("tool_call_id").getAsString(), m.get("content").getAsString());
        }
        return out;
    }

    /** Two illegal `answer` calls in ONE reply are one invalid reply, not two: the decision is asked again. */
    @Test
    public void illegalAnswersInOneReplyCountAsOneInvalidReply() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(2), false);
        NativeTools.Turn[] script = {
                calls(new NativeTools.Call("c1", "answer", "{\"option\":9}"), new NativeTools.Call("c2", "answer", "{\"option\":8}")),
                calls(new NativeTools.Call("c3", "answer", "{\"option\":1}")),
        };
        int[] round = {0};
        String reply = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> script[round[0]++],
                null, (req, res) -> { });
        Assert.assertEquals(reply, "CHOICE: 1");
        Assert.assertEquals(ask.invalid, 1);
        Assert.assertFalse(ask.lost);
    }

    @Test
    public void twoIllegalCallsLoseTheDecisionToTheCallersFallback() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(2), false);
        String reply = AnswerTool.converse("DECISION", ask,
                (user, messages, tools, allow, r) -> calls(new NativeTools.Call("c" + r, "answer", "{\"option\":9}")),
                null, (req, res) -> { });
        Assert.assertNull(reply);
        Assert.assertTrue(ask.lost);
        Assert.assertEquals(ask.via, "lost");
    }

    /** The harness never casts a plan's steps for the seat (PLAN_EXECUTE was deleted on 2026-12-17), so the play ask
     *  never offers `steps`, and an answer that sends them anyway is read for its option. */
    @Test
    public void stepsAreNeverOffered() {
        String asks = PlayerControllerLLM.playToolAsks(true, false, false);
        Assert.assertTrue(asks.contains("set_plan") && !asks.contains("`steps`"), asks);
        Assert.assertEquals(AnswerTool.validate(AnswerTool.Spec.one(3), "{\"option\":1,\"steps\":[1]}").answer.option, 1);
    }

    /** Luna fills every optional field with a default (the probe of 2026-10-15, and 175 of 189 recorded answers):
     *  "yield":"end-of-turn", "keep_untapped":[], "keep":false, "number":0. Those defaults must do nothing: no
     *  yield (it took the seat out of its own windows), and no "the engine chooses" for the lands. */
    @Test
    public void aModelsFilledInDefaultsDoNothing() {
        String filled = "{\"option\":%d,\"options\":[],\"blocks\":[],\"amounts\":[],\"keep\":false,\"number\":0,\"card\":\"\","
                + "\"steps\":[],\"yield\":\"%s\",\"profile\":\"\",\"lines\":\"\",\"keep_untapped\":[],\"why\":\"Bolt is lethal.\"}";
        AnswerTool.Spec play = AnswerTool.Spec.one(3);
        play.yield = true;
        play.keep = true;
        AnswerTool.Answer cast = AnswerTool.validate(play, String.format(filled, 1, "none")).answer;
        Assert.assertEquals(cast.option, Integer.valueOf(1));
        Assert.assertNull(cast.yieldUntil);
        Assert.assertNull(cast.keepUntapped, "an empty keep_untapped is not said: the seat is asked when it matters");
        Assert.assertNull(cast.profile);
        Assert.assertEquals(AnswerTool.validate(play, String.format(filled, 3, "none")).answer.yieldUntil, null, "PASS with none");
        Assert.assertEquals(AnswerTool.validate(play, String.format(filled, 3, "end-of-turn")).answer.yieldUntil, "end-of-turn");
        // Audit 7, item 7: a play that also says yield had its play applied and the yield dropped, while the tool result
        // echoed "YIELD: end-of-turn". Review of 2026-12-20, item 5: refusing it cost a model that fills the field by
        // habit its play after two tries; the play is applied, the yield dropped, and the result says so truthfully.
        AnswerTool.Result both = AnswerTool.validate(play, String.format(filled, 1, "end-of-turn"));
        Assert.assertNotNull(both.answer, "a yield on a play does not refuse the play: " + both.error);
        Assert.assertEquals(both.answer.option, Integer.valueOf(1));
        Assert.assertNull(both.answer.yieldUntil, "the yield is dropped");
        Assert.assertTrue(both.answer.note != null && both.answer.note.contains("`yield` was not recorded")
                && both.answer.note.contains("PASS only (option 3)"), String.valueOf(both.answer.note));
        AnswerTool.Ask yAsk = new AnswerTool.Ask(play, true);
        NativeTools.Turn yTurn = calls(new NativeTools.Call("y1", "answer", "{\"option\":1,\"yield\":\"end-of-turn\"}"));
        Assert.assertEquals(AnswerTool.converse("DECISION", yAsk, (u, m, tools, allow, r) -> yTurn, null, (x, y) -> { }), "CHOICE: 1");
        String yRes = yAsk.transcript.get(yAsk.transcript.size() - 1).getAsJsonObject().get("content").getAsString();
        Assert.assertTrue(yRes.contains("`yield` was not recorded") && !yRes.contains("YIELD:"), yRes);
        // The schema's first yield value is the neutral one a model that fills every field takes.
        com.google.gson.JsonArray e = new AnswerTool.Ask(play, false).definitions().get(0).getAsJsonObject()
                .getAsJsonObject("function").getAsJsonObject("parameters").getAsJsonObject("properties")
                .getAsJsonObject("yield").getAsJsonArray("enum");
        Assert.assertEquals(e.get(0).getAsString(), "none");
    }

    /** A call is forced (tool_choice "required") only where that is measured to keep the model's reasoning:
     *  OpenAI models. Anthropic's 5.5 models refuse forcing with a 400, and a forced call skips thinking. */
    @Test
    public void aCallIsForcedOnlyWhereForcingKeepsTheReasoning() {
        if (System.getenv("ANSWER_TOOL_CHOICE") != null) throw new org.testng.SkipException("ANSWER_TOOL_CHOICE is set");
        Assert.assertEquals(AnswerTool.toolChoiceFor("openai/gpt-6-luna"), "required");
        Assert.assertEquals(AnswerTool.toolChoiceFor("openrouter:openai/gpt-6-luna"), "required");
        Assert.assertEquals(AnswerTool.toolChoiceFor("anthropic/claude-opus-5.5"), "auto");
        Assert.assertEquals(AnswerTool.toolChoiceFor("deepseek/deepseek-v4.1-flash"), "auto");
    }

    /** set_plan's schema says `goal` is at most 300 characters and `next` at most 500, but a non-strict tool's
     *  maxLength is advisory and nothing enforced it: a long plan was carried in every later prompt of the game. The
     *  harness does not cut the model's words, so an over-long plan is refused, by field and length, and the call
     *  may be made again; one at the limit is kept whole. */
    @Test
    public void aPlanLongerThanItsSchemaSaysIsRefusedByFieldAndNotRecorded() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        List<String> plans = new ArrayList<>();
        ask.planSink = plans::add;
        String longNext = "cast a card ".repeat(170).trim();
        String refused = ask.note(new NativeTools.Call("p", "set_plan",
                "{\"goal\":\"win\",\"next\":\"" + longNext + "\"}"));
        Assert.assertEquals(refused, "ERROR: `next` is at most 500 characters; yours is " + longNext.length()
                + ". The plan was not recorded: call set_plan again with a shorter one.");
        Assert.assertTrue(ask.note(new NativeTools.Call("p", "set_plan", "{\"goal\":\"" + "g".repeat(301)
                + "\",\"next\":\"attack\"}")).startsWith("ERROR: `goal` is at most 300 characters; yours is 301."));
        Assert.assertTrue(plans.isEmpty(), "nothing recorded: " + plans);
        String atLimit = "n".repeat(500);
        Assert.assertTrue(ask.note(new NativeTools.Call("p", "set_plan", "{\"goal\":\"" + "g".repeat(300)
                + "\",\"next\":\"" + atLimit + "\"}")).startsWith("Plan recorded."));
        Assert.assertEquals(plans, List.of("GOAL: " + "g".repeat(300) + " NEXT: " + atLimit));
        // The schema's numbers are the ones enforced.
        JsonObject props = AnswerTool.setPlanDefinition().getAsJsonObject("function")
                .getAsJsonObject("parameters").getAsJsonObject("properties");
        Assert.assertEquals(props.getAsJsonObject("goal").get("maxLength").getAsInt(), AnswerTool.PLAN_GOAL_CHARS);
        Assert.assertEquals(props.getAsJsonObject("next").get("maxLength").getAsInt(), AnswerTool.PLAN_NEXT_CHARS);
    }

    /** A reply that writes a call as text on a round whose lookups are open was told "No lookups are available
     *  for this decision any more" (CALL_ANSWER), which was false; it is told why nothing ran. With the lookups
     *  closed, CALL_ANSWER is still what it hears. */
    @Test
    public void aCallWrittenAsTextIsToldItMustBeAFunctionCallNotThatLookupsAreGone() {
        String markup = "<tool_call>{\"name\":\"simulate\",\"arguments\":{\"option\":1}}</tool_call>";
        JsonObject said = new JsonObject();
        said.addProperty("role", "assistant");
        said.addProperty("content", markup);
        NativeTools.Turn asText = new NativeTools.Turn(markup, said.toString(), java.util.Collections.emptyList());
        for (boolean open : new boolean[] {true, false}) {
            AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
            ask.planSink = p -> { };
            List<String> lastUser = new ArrayList<>();
            String reply = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> {
                JsonArray m = JsonParser.parseString(messages).getAsJsonArray();
                lastUser.add(m.get(m.size() - 1).getAsJsonObject().get("content").getAsString());
                return r == 0 ? asText : calls(new NativeTools.Call("c", "answer", "{\"option\":2}"));
            }, AnswerTool.previewOnly(open ? args -> "preview" : null), (req, res) -> { });
            Assert.assertEquals(reply, "CHOICE: 2");
            Assert.assertEquals(lastUser.get(1), open ? AnswerTool.CALL_AS_FUNCTION : AnswerTool.CALL_ANSWER);
        }
        Assert.assertFalse(AnswerTool.CALL_AS_FUNCTION.contains("No lookups"), AnswerTool.CALL_AS_FUNCTION);
    }

    /** Critique A9: every exit the model caused is `lost` with its reason. A call written as text twice, lookups past
     *  the budget twice, or no answer within the rounds returned null without `lost`, and the caller recorded the
     *  decision as lost to a dead bridge. A null turn (the transport) stays not lost. */
    @Test
    public void everyExitTheModelCausedIsLostWithItsReasonNotABridgeFailure() {
        String markup = "<tool_call>{\"name\":\"simulate\",\"arguments\":{\"option\":1}}</tool_call>";
        JsonObject said = new JsonObject();
        said.addProperty("role", "assistant");
        said.addProperty("content", markup);
        NativeTools.Turn asText = new NativeTools.Turn(markup, said.toString(), java.util.Collections.emptyList());
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        Assert.assertNull(AnswerTool.converse("DECISION", ask, (u, m, t, a, r) -> asText, null, (x, y) -> { }));
        Assert.assertTrue(ask.lost, "a call written as text twice is the model's");
        Assert.assertEquals(ask.lostReason, "call-as-text");

        AnswerTool.Ask lookups = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        Assert.assertNull(AnswerTool.converse("DECISION", lookups,
                (u, m, t, a, r) -> calls(new NativeTools.Call("s" + r, "simulate", "{\"option\":1}")),
                AnswerTool.previewOnly(null), (x, y) -> { }));
        Assert.assertTrue(lookups.lost, "lookups and no answer after being told to answer is the model's");
        Assert.assertEquals(lookups.lostReason, "lookups-only");

        AnswerTool.Ask transport = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        Assert.assertNull(AnswerTool.converse("DECISION", transport, (u, m, t, a, r) -> null, null, (x, y) -> { }));
        Assert.assertFalse(transport.lost, "no turn at all is the bridge's");
        Assert.assertNull(transport.lostReason);
    }

    /** T2: slips of form cost a try: an unknown field, one number sent as `options` to an `option` decision, "true" as
     *  text for `keep`. They are read as meant. */
    @Test
    public void slipsOfFormAreReadAsMeant() {
        Assert.assertEquals(AnswerTool.validate(AnswerTool.Spec.one(3), "{\"option\":2,\"reason\":\"x\"}").answer.option, 2);
        Assert.assertEquals(AnswerTool.validate(AnswerTool.Spec.one(3), "{\"options\":[3]}").answer.option, 3);
        Assert.assertEquals(AnswerTool.validate(AnswerTool.Spec.keep(), "{\"keep\":\"false\"}").answer.keep, Boolean.FALSE);
        Assert.assertNotNull(AnswerTool.validate(AnswerTool.Spec.one(3), "{\"options\":[1,2]}").error, "two numbers stay refused");
        Assert.assertFalse(new AnswerTool.Ask(AnswerTool.Spec.one(2), false).definitions().toString().contains("\"steps\""),
                "steps are never declared (T3)");
    }

    /** A seat with the lookahead preview declares `simulate` on every ask, so a decision without a play
     *  menu has the same tools as one with; a preview there is refused with the reason. */
    @Test
    public void thePreviewIsDeclaredEverywhereAndRefusedWhereThereIsNothingToPreview() {
        AnswerTool.Lookups none = AnswerTool.previewOnly(null);
        AnswerTool.Lookups some = AnswerTool.previewOnly(args -> "preview");
        Assert.assertEquals(none.definitions().toString(), some.definitions().toString());
        Assert.assertFalse(none.open(0));
        Assert.assertTrue(none.serve(new NativeTools.Call("c", NativeTools.SIMULATE, "{\"option\":1}"), false)
                .startsWith(NativeTools.NO_PREVIEW));
    }

    /** A model whose reasoning is encrypted leaves its `why` on the row, before the answer line every
     *  reader looks for; readable reasoning is kept, encrypted reasoning is not. */
    @Test
    public void theRecordKeepsWhyAndReadableReasoning() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        String reply = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) ->
                calls(new NativeTools.Call("c1", "answer", "{\"option\":2,\"why\":\"Bolt kills their only blocker.\"}")),
                null, (req, res) -> { });
        Assert.assertEquals(reply, "WHY: Bolt kills their only blocker.\nCHOICE: 2");
        Assert.assertEquals(NativeTools.reasoningOf("{\"role\":\"assistant\",\"reasoning\":\"They have no blockers.\"}"),
                "They have no blockers.");
        Assert.assertEquals(NativeTools.reasoningOf("{\"role\":\"assistant\",\"reasoning\":null,\"reasoning_details\":"
                + "[{\"type\":\"reasoning.summary\",\"summary\":\"Count lethal first.\"}]}"), "Count lethal first.");
        Assert.assertNull(NativeTools.reasoningOf("{\"role\":\"assistant\",\"reasoning\":null,\"reasoning_details\":"
                + "[{\"type\":\"reasoning.encrypted\",\"data\":\"gAAAA\"}]}"));
    }

    /** A reply that explains its choice in text but calls nothing is asked, in the same conversation, for the
     *  call; its prose is never parsed as the answer. */
    @Test
    public void aReplyThatCallsNothingIsAskedForTheCallInTheSameConversation() {
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(5), false);
        List<String> seen = new ArrayList<>();
        int[] round = {0};
        String reply = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> {
            seen.add(messages);
            return round[0]++ == 0 ? new NativeTools.Turn("I choose option 5.", "{\"role\":\"assistant\",\"content\":\"I choose option 5.\"}",
                    new ArrayList<>()) : calls(new NativeTools.Call("c1", "answer", "{\"option\":5}"));
        }, null, (req, res) -> { });
        Assert.assertEquals(reply, "CHOICE: 5");
        Assert.assertEquals(ask.via, "nudged");
        JsonArray second = JsonParser.parseString(seen.get(1)).getAsJsonArray();
        Assert.assertEquals(second.get(1).getAsJsonObject().get("content").getAsString(), "I choose option 5.");
        Assert.assertEquals(second.get(2).getAsJsonObject().get("content").getAsString(), AnswerTool.ANSWER_BY_CALL);

        // Text is never read as the answer: replies that keep calling nothing are reminded MAX_NUDGES times,
        // then the decision is lost (the caller's fixed legal option), even when the prose looks like one.
        AnswerTool.Ask never = new AnswerTool.Ask(AnswerTool.Spec.one(5), false);
        int[] rounds = {0};
        String text = AnswerTool.converse("DECISION", never, (user, messages, tools, allow, r) -> {
            rounds[0]++;
            return new NativeTools.Turn("CHOICE: 2", "{\"role\":\"assistant\",\"content\":\"CHOICE: 2\"}", new ArrayList<>());
        }, null, (req, res) -> { });
        Assert.assertNull(text);
        Assert.assertTrue(never.lost);
        Assert.assertEquals(never.via, "lost");
        Assert.assertEquals(rounds[0], 1 + AnswerTool.MAX_NUDGES);
    }

    /** Review of 2026-12-20, item 6: a reply whose only call, set_plan, was refused (a plan too long) was reminded
     *  "The plan is recorded", which was untrue. The reminder says the call was refused. */
    @Test
    public void aRefusedSetPlanIsNotRemindedAsRecorded() {
        StringBuilder goal = new StringBuilder();
        while (goal.length() <= AnswerTool.PLAN_GOAL_CHARS) goal.append("Race in the air. ");
        String plan = "{\"goal\":\"" + goal + "\",\"next\":\"Cast the flyer.\"}";
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        ask.spec.plan = true;
        List<String> plans = new ArrayList<>();
        ask.planSink = plans::add;
        List<String> seen = new ArrayList<>();
        AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> {
            seen.add(messages);
            return calls(new NativeTools.Call("p" + seen.size(), "set_plan", plan));
        }, null, (req, res) -> { });
        Assert.assertTrue(plans.isEmpty(), "the plan was refused");
        String second = seen.get(1).replace("\\u0060", "`");
        Assert.assertFalse(second.contains("The plan is recorded"), second);
        Assert.assertTrue(second.contains("was not recorded"), second);
    }

    /** Second review of 2026-12-20, item 3: a reply with two set_plan calls, the first refused and the second accepted,
     *  was told the plan was not recorded, because ANY refused result counted. The plan is recorded, and the
     *  reminder says so. */
    @Test
    public void aRefusedThenAcceptedSetPlanIsRemindedAsRecorded() {
        StringBuilder goal = new StringBuilder();
        while (goal.length() <= AnswerTool.PLAN_GOAL_CHARS) goal.append("Race in the air. ");
        String tooLong = "{\"goal\":\"" + goal + "\",\"next\":\"Cast the flyer.\"}";
        String fine = "{\"goal\":\"Race in the air.\",\"next\":\"Cast the flyer.\"}";
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        ask.spec.plan = true;
        List<String> plans = new ArrayList<>();
        ask.planSink = plans::add;
        List<String> seen = new ArrayList<>();
        AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> {
            seen.add(messages);
            return seen.size() == 1 ? calls(new NativeTools.Call("p1", "set_plan", tooLong), new NativeTools.Call("p2", "set_plan", fine))
                    : calls(new NativeTools.Call("a1", "answer", "{\"option\":2}"));
        }, null, (req, res) -> { });
        Assert.assertEquals(plans.size(), 1, "the second plan was recorded");
        String second = seen.get(1).replace("\\u0060", "`");
        String reminder = second.substring(second.lastIndexOf("\"role\":\"user\""));   // the first call's own ERROR stays
        Assert.assertFalse(reminder.contains("was not recorded"), reminder);
        Assert.assertTrue(reminder.contains(AnswerTool.PLAN_THEN_ANSWER), reminder);
    }

    /** A provider's reply of tool calls alone has null content (NativeTools.parse, Turn.ofCalls); the plan-only
     *  reminder (1495ab59) audited that content, and the seat's audit row (jsonEscape) threw on it, so the decision
     *  ended in a NullPointerException and the play passed ("play(err:NullPointerException)->PASS", seen in
     *  ProposeActionsTest.aRefusalNeverReadIsNotNoted). The reminder is sent and the audit row is written. */
    @Test
    public void aPlanOnlyReplyWithNoContentIsRemindedWithoutAnError() {
        String plan = "{\"goal\":\"g\",\"next\":\"n\"}";
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        ask.spec.plan = true;
        int[] round = {0};
        List<String> rows = new ArrayList<>();
        String reply = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) ->
                round[0]++ == 0 ? NativeTools.Turn.ofCalls(List.of(new NativeTools.Call("p1", "set_plan", plan)))
                        : NativeTools.Turn.ofCalls(List.of(new NativeTools.Call("a1", "answer", "{\"option\":2}"))),
                null, (req, res) -> rows.add(LlmSpikeGui.jsonEscape(req) + " -> " + LlmSpikeGui.jsonEscape(res)));
        Assert.assertEquals(reply, "CHOICE: 2");
        Assert.assertEquals(ask.via, "nudged");
        Assert.assertTrue(rows.stream().anyMatch(r -> r.contains("NUDGE: only")), String.valueOf(rows));
    }

    /** Audit 7, item 9: a reply that called only `set_plan` got no reminder, so it burned rounds until MAX_ROUNDS and
     *  the decision was lost with reason "rounds". It is reminded as a reply that calls nothing is, counted against
     *  MAX_NUDGES, and the reminder says the plan was recorded. */
    @Test
    public void aReplyThatCallsOnlySetPlanIsRemindedToAnswer() {
        String plan = "{\"goal\":\"Race in the air.\",\"next\":\"Cast the flyer.\"}";
        AnswerTool.Ask ask = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        ask.spec.plan = true;
        int[] rounds = {0};
        List<String> seen = new ArrayList<>();
        String text = AnswerTool.converse("DECISION", ask, (user, messages, tools, allow, r) -> {
            rounds[0]++;
            seen.add(messages);
            return calls(new NativeTools.Call("p" + rounds[0], "set_plan", plan));
        }, null, (req, res) -> { });
        Assert.assertNull(text);
        Assert.assertEquals(rounds[0], 1 + AnswerTool.MAX_NUDGES, "reminded MAX_NUDGES times, then lost");
        Assert.assertEquals(ask.lostReason, "no-call");
        Assert.assertTrue(seen.get(1).contains(AnswerTool.PLAN_THEN_ANSWER.replace("`", "\\u0060"))
                || seen.get(1).contains(AnswerTool.PLAN_THEN_ANSWER), seen.get(1));

        AnswerTool.Ask then = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        then.spec.plan = true;
        int[] round = {0};
        String reply = AnswerTool.converse("DECISION", then, (user, messages, tools, allow, r) ->
                round[0]++ == 0 ? calls(new NativeTools.Call("p1", "set_plan", plan))
                        : calls(new NativeTools.Call("a1", "answer", "{\"option\":2}")), null, (req, res) -> { });
        Assert.assertEquals(reply, "CHOICE: 2");
        Assert.assertEquals(then.via, "nudged");
    }

    /** A play can say which mana sources stay untapped when it is paid, by handle; an empty list or no list
     *  means the seat is asked when the choice matters. */
    @Test
    public void aPlaySaysWhichManaSourcesStayUntapped() {
        AnswerTool.Spec play = AnswerTool.Spec.one(3);
        play.keep = true;
        AnswerTool.Answer a = AnswerTool.validate(play, "{\"option\":1,\"keep_untapped\":[\"@12\",\"Volcanic Island @16\"]}").answer;
        Assert.assertEquals(a.keepUntapped, List.of(12, 16));
        Assert.assertTrue(AnswerTool.render(play, a).endsWith("KEEP UNTAPPED: @12, @16"), AnswerTool.render(play, a));
        // Empty is not said (v8): the seat is asked when the choice matters, never "the engine chooses".
        Assert.assertNull(AnswerTool.validate(play, "{\"option\":1,\"keep_untapped\":[]}").answer.keepUntapped);
        Assert.assertNull(AnswerTool.validate(play, "{\"option\":1}").answer.keepUntapped);
        Assert.assertNotNull(AnswerTool.validate(play, "{\"option\":1,\"keep_untapped\":\"@12\"}").error);
        // Not a play: the field is ignored, as the other decision kinds' notes are.
        Assert.assertNull(AnswerTool.validate(AnswerTool.Spec.one(3), "{\"option\":1,\"keep_untapped\":[\"@12\"]}").answer.keepUntapped);
    }

    /** A play can say which mana sources pay for it, in order, and with which mana ability (design full-play #1): on the
     *  play ask only, a handle the seat was not shown is rejected with a retry, and an empty list is not said. */
    @Test
    public void aPlaySaysWhichManaSourcesPayForIt() {
        AnswerTool.Spec play = AnswerTool.Spec.one(3);
        play.keep = true;
        play.shown = h -> h == 12 || h == 16;
        AnswerTool.Answer a = AnswerTool.validate(play,
                "{\"option\":1,\"pay_with\":[{\"source\":\"Adarkar Wastes @12\",\"mana\":\"{C}\"},{\"source\":\"@16\"}]}").answer;
        Assert.assertEquals(a.payWith, List.of(new AnswerTool.PayWith(12, "C"), new AnswerTool.PayWith(16, null)));
        Assert.assertTrue(AnswerTool.render(play, a).endsWith("PAY WITH: @12:C, @16"), AnswerTool.render(play, a));
        Assert.assertNull(AnswerTool.validate(play, "{\"option\":1,\"pay_with\":[]}").answer.payWith);
        Assert.assertNull(AnswerTool.validate(play, "{\"option\":1}").answer.payWith);
        // Malformed, as a bad keep_untapped is: an error and a retry.
        Assert.assertNotNull(AnswerTool.validate(play, "{\"option\":1,\"pay_with\":\"@12\"}").error);
        Assert.assertNotNull(AnswerTool.validate(play, "{\"option\":1,\"pay_with\":[{\"mana\":\"C\"}]}").error);
        Assert.assertNotNull(AnswerTool.validate(play, "{\"option\":1,\"pay_with\":[{\"source\":\"@12\",\"mana\":\"blue\"}]}").error);
        // A handle the seat was not shown is rejected, and the error names it.
        AnswerTool.Result bad = AnswerTool.validate(play, "{\"option\":1,\"pay_with\":[{\"source\":\"@99\"}]}");
        Assert.assertTrue(bad.error != null && bad.error.contains("@99"), String.valueOf(bad.error));
        // Not a play: the field is ignored, as keep_untapped is.
        Assert.assertNull(AnswerTool.validate(AnswerTool.Spec.one(3), "{\"option\":1,\"pay_with\":[{\"source\":\"@99\"}]}").answer.payWith);
        // Audit 7, item 8: keep_untapped handles were never checked against what was shown; a stale one was ignored.
        AnswerTool.Result stale = AnswerTool.validate(play, "{\"option\":1,\"keep_untapped\":[\"@12\",\"@99\"]}");
        Assert.assertTrue(stale.error != null && stale.error.contains("`keep_untapped` names @99"), String.valueOf(stale.error));
        // Review of 2026-12-20, item 5: on a PASS the field has no effect, so a stale handle does not refuse the pass.
        AnswerTool.Result pass = AnswerTool.validate(play, "{\"option\":3,\"keep_untapped\":[\"@99\"]}");
        Assert.assertNotNull(pass.answer, "a pass is not refused for keep_untapped: " + pass.error);
        Assert.assertNull(pass.answer.keepUntapped);
        Assert.assertEquals(AnswerTool.validate(play, "{\"option\":1,\"keep_untapped\":[\"@16\"]}").answer.keepUntapped, List.of(16));
        // Declared in the schema, items naming a source and its mana.
        Assert.assertTrue(AnswerTool.fixedDefinition().toString().contains("\"pay_with\""), "pay_with is not declared");
    }

    /** Audit 10 item 3: one schema serves a two-player game, a game of three or four and a match, and the concede
     *  description said conceding "ends it at once": false in a pod (the game goes on without the seat) and silent
     *  in a match (the next game is still played if the match is not decided). It is true in all three. */
    @Test
    public void theConcedeDescriptionIsTrueInAPodAndAMatch() {
        String d = AnswerTool.CONCEDE_RULE;
        Assert.assertFalse(d.contains("ends it at once"), d);
        Assert.assertTrue(d.contains("you lose this game at once"), d);
        // "with more than two players the others play on" was false once two seats remain in a pod (review).
        Assert.assertFalse(d.contains("more than two players"), d);
        Assert.assertTrue(d.contains("if more than one other player is still in the game, they play on without you"), d);
        Assert.assertTrue(d.contains("match"), d);
    }

    /** The seat may concede (design full-play #4): a `concede` field on the play ask only, not a numbered option, so
     *  the random arm's uniform pick never takes it. Absent or false is no concession; true is a pass that concedes. */
    @Test
    public void concedeIsAFieldOfThePlayAskOnly() {
        AnswerTool.Spec play = AnswerTool.Spec.one(3);
        play.concede = true;
        JsonObject props = AnswerTool.definition(play).getAsJsonObject("function").getAsJsonObject("parameters")
                .getAsJsonObject("properties");
        Assert.assertEquals(props.getAsJsonObject("concede").get("type").getAsString(), "boolean");
        Assert.assertEquals(props.getAsJsonObject("concede").get("description").getAsString(), AnswerTool.CONCEDE_RULE);
        Assert.assertFalse(AnswerTool.definition(AnswerTool.Spec.one(3)).toString().contains("\"concede\""),
                "not on another ask's own schema");
        Assert.assertTrue(AnswerTool.fixedDefinition().toString().contains("\"concede\""), "on the shared schema");
        Assert.assertFalse(AnswerTool.validate(play, "{\"option\":1}").answer.concede, "absent is no concession");
        Assert.assertFalse(AnswerTool.validate(play, "{\"option\":1,\"concede\":false}").answer.concede);
        AnswerTool.Answer c = AnswerTool.validate(play, "{\"option\":1,\"concede\":true}").answer;
        Assert.assertTrue(c.concede);
        Assert.assertEquals(c.option, Integer.valueOf(3), "a concession is the pass, whatever option came with it");
        Assert.assertTrue(AnswerTool.validate(play, "{\"concede\":true}").answer.concede, "no option needed");
        Assert.assertTrue(AnswerTool.render(play, c).contains("CONCEDE"), AnswerTool.render(play, c));
        // Not the play ask: the field is ignored, as another ask's notes are.
        Assert.assertFalse(AnswerTool.validate(AnswerTool.Spec.one(3), "{\"option\":1,\"concede\":true}").answer.concede);
    }

    /** The loop shortcut (design full-play #3): a `repeat` field on the play ask only. 1 or absent is no repeat; above
     *  MAX_REPEAT it is clamped (not refused); zero, a negative or a non-integer is an error the model can correct. */
    @Test
    public void repeatIsAWholeNumberFieldOfThePlayAskOnly() {
        AnswerTool.Spec play = AnswerTool.Spec.one(3);
        play.repeat = true;
        JsonObject props = AnswerTool.definition(play).getAsJsonObject("function").getAsJsonObject("parameters")
                .getAsJsonObject("properties");
        Assert.assertEquals(props.getAsJsonObject("repeat").get("type").getAsString(), "integer");
        Assert.assertEquals(props.getAsJsonObject("repeat").get("description").getAsString(), AnswerTool.REPEAT_RULE);
        Assert.assertTrue(AnswerTool.REPEAT_RULE.contains(String.valueOf(AnswerTool.MAX_REPEAT)), "the cap is said");
        Assert.assertFalse(AnswerTool.definition(AnswerTool.Spec.one(3)).toString().contains("\"repeat\""),
                "not on another ask's own schema");
        Assert.assertTrue(AnswerTool.fixedDefinition().toString().contains("\"repeat\""), "on the shared schema");
        Assert.assertEquals(AnswerTool.validate(play, "{\"option\":1}").answer.repeat, 0, "absent is no repeat");
        Assert.assertEquals(AnswerTool.validate(play, "{\"option\":1,\"repeat\":1}").answer.repeat, 0, "1 is no repeat");
        AnswerTool.Answer r = AnswerTool.validate(play, "{\"option\":1,\"repeat\":5}").answer;
        Assert.assertEquals(r.repeat, 5);
        Assert.assertTrue(AnswerTool.render(play, r).contains("REPEAT: 5"), AnswerTool.render(play, r));
        Assert.assertEquals(AnswerTool.validate(play, "{\"option\":1,\"repeat\":\"7\"}").answer.repeat, 7, "a quoted number is read");
        Assert.assertEquals(AnswerTool.validate(play, "{\"option\":1,\"repeat\":999999}").answer.repeat, AnswerTool.MAX_REPEAT,
                "above the cap is clamped");
        for (String bad : new String[]{"2.5", "\"many\"", "0", "-3", "true", "[2]"})
            Assert.assertNull(AnswerTool.validate(play, "{\"option\":1,\"repeat\":" + bad + "}").answer, "accepted repeat " + bad);
        Assert.assertEquals(AnswerTool.validate(AnswerTool.Spec.one(3), "{\"option\":1,\"repeat\":5}").answer.repeat, 0,
                "not the play ask: ignored");
    }

    /** A "choose a creature type" ask (Gathering Stone, sweep f-fz2) is answered with `card`, but names a type: the
     *  answer line said "the exact card name". It says the kind of type; what is accepted is unchanged. */
    @Test
    public void aTypeNameAskSaysItNamesAType() {
        AnswerTool.Spec s = AnswerTool.Spec.typeName("Creature");
        Assert.assertEquals(AnswerTool.instruction(s, false),
                "ANSWER: call `answer` with `card`: the creature type you choose (a type, not a card name).\n");
        Assert.assertEquals(AnswerTool.validate(s, "{\"card\":\"Goblin\"}").answer.card, "Goblin");
        Assert.assertEquals(AnswerTool.instruction(AnswerTool.Spec.card(), false),
                "ANSWER: call `answer` with `card`: the exact card name.\n");
    }

    /** A cost that picks exactly N with a CANCEL row (Squee, Dubious Monarch: exile 4 of 7, row 8 cancels; sweep r-fz3):
     *  the answer line said "exactly 4", which the cancel answer is not. It says both ways, and both are accepted. */
    @Test
    public void anExactCountAskWithCancelSaysTheCancelRowGoesAlone() {
        AnswerTool.Spec s = AnswerTool.Spec.many(8, 4, 4).cancel(8);
        Assert.assertEquals(AnswerTool.instruction(s, false), "ANSWER: call `answer` with `options`: the numbers you pick,"
                + " exactly 4, none of them 8; or 8 alone, to cancel the play.\n");
        Assert.assertEquals(AnswerTool.validate(s, "{\"options\":[8]}").answer.options, java.util.List.of(8));
        Assert.assertEquals(AnswerTool.validate(s, "{\"options\":[3,7,2,1]}").answer.options, java.util.List.of(3, 7, 2, 1));
        Assert.assertNull(AnswerTool.validate(s, "{\"options\":[3,8,7,2]}").answer, "the cancel row with others");
        Assert.assertNull(AnswerTool.validate(s, "{\"options\":[3,7]}").answer, "too few");
    }
    /** Audit 12, change 6: the faithful system framing does not restate what the `answer` schema's own description
     *  says (the field list, think first, the call ends the decision); it keeps what the schema does not say (every
     *  decision is a call, what an invalid or missing call leads to, the plan), and a legacy framing keeps its bytes. */
    @Test
    public void theFaithfulFramingDoesNotRestateTheAnswerSchema() {
        String system = PlayerControllerLLM.seatFraming("Seat", "", true, false, true);
        String schema = AnswerTool.fixedDefinition(false).toString();
        Assert.assertFalse(system.contains("giving the field that decision asks for"), system);
        Assert.assertTrue(schema.contains("give the field the decision asks for (one option number, a list of option numbers, "
                + "blocks, amounts, keep, a number or a card name)"), schema);
        Assert.assertFalse(system.contains("Think first, then call it once; the call ends the decision."), system);
        Assert.assertTrue(schema.contains("Every decision is answered with this one call") && schema.contains("The call ends the "
                + "decision") && schema.contains("Think before calling"), schema);
        for (String kept : new String[] {"you answer every decision by calling the `answer` function",
                "Each decision ends by saying which field it takes and what is legal.", "you are told why and may call once more",
                "a reply that calls nothing is reminded twice", "takes its do-nothing option", "with `set_plan`"})
            Assert.assertTrue(system.contains(kept), kept + "\n" + system);
        // A legacy profile's framing (AnswerTool.instructions()) keeps every byte.
        Assert.assertTrue(AnswerTool.instructions().startsWith("ANSWERS: you answer every decision by calling the `answer` "
                + "function, giving the field that decision asks for: `option` (one number from its list), `options` (several "
                + "numbers), `blocks`, `amounts`, `keep`, `number` or `card`. Each decision ends by saying which field it takes "
                + "and what is legal. Think first, then call it once; the call ends the decision. "), AnswerTool.instructions());
    }
}
