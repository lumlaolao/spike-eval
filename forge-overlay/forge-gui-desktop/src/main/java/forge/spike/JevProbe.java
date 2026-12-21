package forge.spike;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The offline probe set's recorder (eval/jev_probe.py): while any seat plays a line (a written solution through
 * ScriptBridge, a recorded attempt through ReplayBridge), every decision it answers by `answer` is also written as the
 * Decisions request a `jev:` seat would have sent for that ask, under each named bridge variant, with the answer each
 * question would need to give for the line's move (DecisionsBridge.Composed#expect). Nothing is sent and nothing about
 * the game changes: the seat's own bridge answers as before. Off unless JEV_PROBE_OUT names the JSONL file to append to;
 * JEV_PROBE_VARIANTS lists the variants (comma-separated, default every one in DecisionsBridge.VARIANTS).
 *
 * <p>The state is built from the ask's first round (what a decision model, which cannot look anything up, would see)
 * and the seat's preamble as a `jev:` seat would have it; the label is the first `answer` call the seat makes for that
 * ask, so a lookup before it is skipped.
 */
final class JevProbe {
    /** v1 (2026-11-29): one row per asked decision and variant: request, expected answers, the line's arguments. */
    static final String VERSION = "jev-probe-v1";
    /** The spec the probe composes the preamble for (LlmSpikeGui.framingFor reads only its prefix). */
    static final String SPEC = DecisionsBridge.PREFIX + "probe";
    static final String OUT = System.getenv("JEV_PROBE_OUT");
    static final boolean ON = OUT != null && !OUT.trim().isEmpty();
    static final List<String> VARIANTS = variants(System.getenv("JEV_PROBE_VARIANTS"));

    /** The first round of an ask still waiting for the seat's `answer` call, per seat. */
    private static final Map<String, Object[]> pending = new HashMap<>();

    private JevProbe() { }

    static List<String> variants(String env) {
        List<String> out = new ArrayList<>();
        if (env == null || env.trim().isEmpty()) {
            out.addAll(DecisionsBridge.VARIANTS);
            return out;
        }
        for (String v : env.split(",")) {
            String t = v.trim();
            if (t.isEmpty()) continue;
            if (!DecisionsBridge.VARIANTS.contains(t))
                throw new IllegalArgumentException("JEV_PROBE_VARIANTS names " + t + ": the variants are " + DecisionsBridge.VARIANTS);
            out.add(t);
        }
        return out;
    }

    /** Each seat's own answers this turn, as a jev: seat's bridge would show them (v4's `your_choices_this_turn`). */
    private static final Map<String, JevState.Memory> memories = new HashMap<>();

    /** No ask pending and no seat's memory, as in a new JVM (PuzzleJobs.fresh). */
    static void resetForNextJob() { synchronized (pending) { pending.clear(); memories.clear(); } }

    /** One model turn of a seat's answer ask: remembered at round 0, written once the seat calls `answer`. */
    static void observe(String seat, String preamble, String messagesJson, int round, AnswerTool.Spec spec,
                        NativeTools.Turn turn) {
        if (!ON || spec == null) return;
        synchronized (pending) {
            if (round == 0) pending.put(seat, new Object[] {preamble, messagesJson, spec});
            Object[] ask = pending.get(seat);
            if (ask == null || turn == null || turn.calls == null) return;
            for (NativeTools.Call c : turn.calls) {
                if (!AnswerTool.NAME.equals(c.name)) continue;
                JsonObject args;
                try { args = JsonParser.parseString(c.arguments).getAsJsonObject(); }
                catch (RuntimeException e) { Swallow.note("JevProbe.observe#r1", e); return; }
                pending.remove(seat);
                JevState.Memory mem = memories.computeIfAbsent(seat, k -> new JevState.Memory());
                String msgs = (String) ask[1];
                AnswerTool.Spec sp = (AnswerTool.Spec) ask[2];
                List<String> choices = mem.forAsk(msgs);
                for (String v : VARIANTS) write(row(seat, v, (String) ask[0], msgs, sp, args, choices));
                mem.note(msgs, sp, args);
                return;
            }
        }
    }

    static JsonObject row(String seat, String variant, String preamble, String messagesJson, AnswerTool.Spec spec,
                          JsonObject args) {
        return row(seat, variant, preamble, messagesJson, spec, args, List.of());
    }

    /** The probe row of one ask under one variant: each request the variant would send for it, answered as the line
     *  answered (the expected key at 0.9, a noul at 0.9 for yes and 0.1 for no), so a decision asked in several
     *  requests is followed down the line's own path. Package-private for the tests. */
    static JsonObject row(String seat, String variant, String preamble, String messagesJson, AnswerTool.Spec spec,
                          JsonObject args, List<String> choices) {
        JsonObject row = new JsonObject();
        row.addProperty("t", "jev_probe");
        row.addProperty("version", VERSION);
        row.addProperty("variant", variant);
        row.addProperty("bridge_version", DecisionsBridge.versionOf(variant));
        row.addProperty("seat", seat);
        row.addProperty("kind", spec.kind.name());
        String user = firstUser(messagesJson);
        row.addProperty("prompt_sha1", sha1(user));
        row.addProperty("decision", decisionLine(user));
        row.add("args", args);
        DecisionsBridge.Request r = DecisionsBridge.request(variant, preamble, messagesJson, spec, JevAsk.Config.defaults(), choices);
        if (r.composed.refusal != null) {
            row.addProperty("refusal", r.composed.refusal);
            return row;
        }
        JsonArray requests = new JsonArray();
        boolean[] labelled = {true};
        // Follow the decision request by request: each step's label comes from that step's own expect.
        DecisionsBridge.Composed[] cur = {r.composed};
        JsonObject readBack = JevAsk.run(r.composed, r.state.getAsJsonObject(), (state, questions) -> {
            // As the bridge sends it: a choice with one key is settled, not asked (DecisionsBridge.withoutSettled).
            JsonObject settled = new JsonObject();
            JsonObject sent = "v3".equals(variant) ? questions : DecisionsBridge.withoutSettled(questions, settled);
            JsonObject one = new JsonObject();
            one.add("state", state);
            one.add("questions", sent);
            JsonObject expected = null;
            try { expected = cur[0].expect == null ? null : cur[0].expect.apply(args); }
            catch (RuntimeException e) { expected = null; }
            if (expected != null) for (String k : settled.keySet()) expected.remove(k);
            one.add("expected", expected == null ? JsonNull.INSTANCE : expected);
            if (sent.size() > 0) requests.add(one);   // all settled: nothing is sent
            if (expected == null) { labelled[0] = false; return null; }
            JsonObject a = answersFor(sent, expected);
            for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : settled.entrySet()) a.add(e.getKey(), e.getValue());
            return a;
        }, JevAsk.maxCalls(spec), (c, answers) -> {
            try {
                DecisionsBridge.Composed next = c.follow == null ? null : c.follow.apply(answers);
                if (next != null) cur[0] = next;
            } catch (RuntimeException ignore) {
                // the run reports an unreadable step itself
            }
        });
        row.add("requests", requests);
        row.addProperty("reads_back", labelled[0] && args.equals(readBack));
        return row;
    }

    /** The answers a decision model would give to match {@code expected}; a question it leaves out (one the line's
     *  move does not depend on) gets the first key, or no. */
    static JsonObject answersFor(JsonObject questions, JsonObject expected) {
        JsonObject a = new JsonObject();
        for (Map.Entry<String, com.google.gson.JsonElement> q : questions.entrySet()) {
            String type = q.getValue().getAsJsonObject().get("type").getAsString();
            com.google.gson.JsonElement want = expected.get(q.getKey());
            JsonObject ans = new JsonObject();
            ans.addProperty("type", type);
            if ("choice".equals(type)) {
                String k = want != null ? want.getAsString()
                        : q.getValue().getAsJsonObject().getAsJsonObject("criteria").keySet().iterator().next();
                ans.addProperty("choice", k);
                JsonObject probs = new JsonObject();
                probs.addProperty(k, 0.9);
                ans.add("probabilities", probs);
            } else {
                ans.addProperty("noul", want != null && want.getAsBoolean() ? 0.9 : 0.1);
            }
            a.add(q.getKey(), ans);
        }
        return a;
    }

    private static void write(JsonObject row) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(OUT.trim(), true), StandardCharsets.UTF_8)) {
            w.write(row.toString());
            w.write("\n");
        } catch (IOException e) {
            System.out.println("[JEV-PROBE] cannot write " + OUT + ": " + e);
        }
    }

    static String firstUser(String messagesJson) {
        try {
            for (com.google.gson.JsonElement m : JsonParser.parseString(messagesJson).getAsJsonArray()) {
                JsonObject o = m.getAsJsonObject();
                if (o.has("role") && "user".equals(o.get("role").getAsString()) && o.get("content").isJsonPrimitive())
                    return o.get("content").getAsString();
            }
        } catch (RuntimeException ignore) {
            // no user message: the row carries an empty prompt
        }
        return "";
    }

    /** The prompt's DECISION line (what is asked), or "" when it has none. */
    static String decisionLine(String prompt) {
        for (String line : prompt.split("\n")) if (line.startsWith("DECISION")) return line.trim();
        return "";
    }

    static String sha1(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : d) b.append(String.format("%02x", x));
            return b.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
