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
                catch (RuntimeException e) { return; }
                pending.remove(seat);
                for (String v : VARIANTS) write(row(seat, v, (String) ask[0], (String) ask[1], (AnswerTool.Spec) ask[2], args));
                return;
            }
        }
    }

    /** The probe row of one ask under one variant. Package-private for the tests. */
    static JsonObject row(String seat, String variant, String preamble, String messagesJson, AnswerTool.Spec spec,
                           JsonObject args) {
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
        DecisionsBridge.Request r = DecisionsBridge.request(variant, preamble, messagesJson, spec);
        if (r.composed.refusal != null) {
            row.addProperty("refusal", r.composed.refusal);
            return row;
        }
        // A list: a variant that asks one decision in several requests (a loop over picks) gives each with its label.
        JsonArray requests = new JsonArray();
        JsonObject one = new JsonObject();
        one.add("state", r.state);
        one.add("questions", r.composed.questions);
        JsonObject expected = null;
        try { expected = r.composed.expect == null ? null : r.composed.expect.apply(args); }
        catch (RuntimeException e) { expected = null; }
        one.add("expected", expected == null ? JsonNull.INSTANCE : expected);
        requests.add(one);
        row.add("requests", requests);
        return row;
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
