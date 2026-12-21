package forge.spike;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Many puzzle runs in one JVM (PUZZLE_JOBS=1): the card database is loaded once, then each line on stdin is one run of
 * {@link LlmSpikePuzzle}, played as a process of its own would play it.
 *
 * <pre>
 *   job:    {"id": 7, "log": "/out/jvm.log", "env": {"PUZZLE": "/x.pzl", "CONTROLLER_A": "script", ...}}
 *   reply:  [JOB] {"id":7,"exit":0,"ms":812}            the exit code the process would have had
 * </pre>
 *
 * A job sets only {@link #NAMES}; every other setting is the JVM's environment, the same for all its jobs, and a job
 * naming another is refused unplayed (exit 2, {@code "refused"}). What a job prints, on stdout and stderr, goes to its
 * {@code log}; the replies alone go to the JVM's stdout. {@link #fresh} puts the harness's statics back before each
 * job. A reply with {@code "closing"} is the JVM's last: what that job left behind (a game thread still running, an
 * error of the JVM itself) could reach the next one. The Python side is eval/puzzles/puzzle_sessions.py.
 */
final class PuzzleJobs {
    private PuzzleJobs() { }

    /** What a job may set. Read through {@link #env(String)} wherever a puzzle run reads them. */
    static final List<String> NAMES = List.of("PUZZLE", "PZL_SEEDS", "PZL_TAPE", "EVAL_OUT", "CONTROLLER_A", "CONTROLLER_B",
            "SMART_MODEL_A", "FAST_MODEL_A", "GAME_CAP_MS", "PZL_SEARCH_BUDGET", "PZL_UNIQUE_BUDGET");

    static final String REPLY = "[JOB] ";

    /** The running job's values, null when none runs (always null without PUZZLE_JOBS). */
    private static volatile Map<String, String> job;
    /** The thread the jobs run on; {@link #exit} ends a job only from there. */
    private static volatile Thread jobThread;

    /** The exit code of the process a job stands for. An Error, so no {@code catch (Exception)} on the way keeps it. */
    static final class JobExit extends Error {
        final int code;
        JobExit(int code) { super("exit " + code, null, false, false); this.code = code; }
    }

    /** PUZZLE_JOBS: unset or blank is one run per JVM, "1" a session; another value ends the JVM (exit 2). */
    static boolean on(String v) {
        if (v == null || v.trim().isEmpty()) return false;
        if ("1".equals(v.trim())) return true;
        throw new IllegalArgumentException("PUZZLE_JOBS=" + v + " is not known; the only value is 1");
    }

    /** An environment variable: a job's own value for one of {@link #NAMES} while a job runs (null when the job does
     *  not set it), else the process's. */
    static String env(String name) {
        Map<String, String> j = job;
        return j != null && NAMES.contains(name) ? j.get(name) : System.getenv(name);
    }

    /** The whole environment, as {@link #env(String)} reads it. */
    static Map<String, String> env() {
        Map<String, String> j = job;
        if (j == null) return System.getenv();
        Map<String, String> e = new HashMap<>(System.getenv());
        e.keySet().removeAll(NAMES);
        e.putAll(j);
        return e;
    }

    /** System.exit, or the end of the running job with this exit code. Off the job's own thread (a game thread) it is
     *  System.exit even in a session: nothing there could unwind the job, so the job is lost as a dead JVM's is. */
    static void exit(int code) {
        if (job != null && Thread.currentThread() == jobThread) throw new JobExit(code);
        System.exit(code);
    }

    /** Where System.out and System.err go in a session: the running job's log, else the JVM's own stderr. One stream
     *  for the JVM's life, so a logger that kept System.out at startup still writes to the running job's log. */
    private static final class Switch extends OutputStream {
        private final OutputStream idle;
        private OutputStream to;
        Switch(OutputStream idle) { this.idle = idle; this.to = idle; }
        @Override public synchronized void write(int b) throws IOException { to.write(b); }
        @Override public synchronized void write(byte[] b, int off, int len) throws IOException { to.write(b, off, len); }
        @Override public synchronized void flush() throws IOException { to.flush(); }
        synchronized void open(String log) throws IOException {
            close();
            to = new BufferedOutputStream(new FileOutputStream(log, true));
        }
        @Override public synchronized void close() throws IOException {
            OutputStream was = to;
            to = idle;
            if (was != idle) was.close();
        }
    }

    private static Switch output;
    private static PrintStream replies;

    /** Before the card database loads: stdout is for the replies from here on. */
    static void takeOutput() {
        for (String n : NAMES)
            if (System.getenv(n) != null)
                throw new IllegalArgumentException(n + " is set for the whole session; each job sets its own");
        replies = System.out;
        PrintStream err = System.err;
        output = new Switch(err);
        System.setOut(new PrintStream(output, true, charset("stdout.encoding")));
        System.setErr(new PrintStream(output, true, charset("stderr.encoding")));
    }

    /** The charset the JVM itself gives that stream, so a job's log holds the bytes its own process would write. */
    private static Charset charset(String property) {
        String v = System.getProperty(property);
        return v == null ? Charset.defaultCharset() : Charset.forName(v);
    }

    /** Plays the jobs on {@code in} until it ends, or until one closes the session. */
    static void serve(InputStream in) throws IOException {
        reply("{\"ready\":true}");
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        for (String line; (line = r.readLine()) != null; ) {
            if (line.trim().isEmpty()) continue;
            JsonObject answer = play(line);
            reply(answer.toString());
            if (answer.has("closing")) System.exit(4);
        }
    }

    private static void reply(String json) {
        System.out.flush();
        replies.println(REPLY + json);
        replies.flush();
    }

    /** One job: its reply. */
    static JsonObject play(String line) throws IOException {
        JsonObject answer = new JsonObject();
        String log;
        Map<String, String> values = new HashMap<>();
        try {
            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
            if (o.has("id")) answer.add("id", o.get("id"));
            log = o.get("log").getAsString();
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("env").entrySet()) {
                if (!NAMES.contains(e.getKey()))
                    throw new IllegalArgumentException(e.getKey() + " is not a job's to set (it sets " + NAMES + ")");
                values.put(e.getKey(), e.getValue().getAsString());
            }
            if (values.getOrDefault("PUZZLE", "").trim().isEmpty()) throw new IllegalArgumentException("no PUZZLE");
        } catch (RuntimeException e) {
            answer.addProperty("exit", 2);
            answer.addProperty("refused", String.valueOf(e.getMessage()));
            return answer;
        }
        long t0 = System.currentTimeMillis();
        if (output != null) output.open(log);
        String closing = null;
        int exit;
        try {
            fresh();
            jobThread = Thread.currentThread();
            job = values;
            LlmSpikePuzzle.run(values.get("PUZZLE").trim());
            exit = 0;
        } catch (JobExit e) {
            exit = e.code;
        } catch (Throwable t) {
            exit = LlmSpikeHeadless.fatal(t);
            // A class that failed to initialize stays broken, and an exhausted heap stays full.
            if (t instanceof VirtualMachineError || t instanceof LinkageError) closing = String.valueOf(t);
        } finally {
            job = null;
        }
        String left = threadLeft();
        if (left != null) closing = "the thread \"" + left + "\" outlived the job";
        if (output != null) { System.out.flush(); System.err.flush(); output.close(); }
        answer.addProperty("exit", exit);
        answer.addProperty("ms", System.currentTimeMillis() - t0);
        if (closing != null) answer.addProperty("closing", closing);
        return answer;
    }

    /** A game thread (LlmSpikePuzzle's "Game-puzzle", or the AI's "Game AI Eval") still alive a second after the job:
     *  it draws from the engine's one random source and would change the next job's game. */
    private static String threadLeft() {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (!t.getName().startsWith("Game-puzzle") && !t.getName().startsWith("Game AI")) continue;
            try { t.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (t.isAlive()) return t.getName();
        }
        return null;
    }

    /** Every static of the harness that a run changes, back to a new JVM's. PuzzleJobsTest holds the list of all
     *  mutable statics: a new one is reset here or named there with the reason it may stay. */
    static void fresh() {
        MatchMemory.clear();
        MatchMemory.resetForNextGame();   // the counters, breakers, repeats and FORK_DECISION_SEQ
        MultiSeat.places = null;
        MultiSeat.plans.clear();
        EvalLog.closeForTest();
        EvalLog.resetForNextJob();
        Transcript.closeForTest();
        DemoFeed.closeForTest();
        JevProbe.resetForNextJob();
        PuzzleArms.scriptTape = "";
        PuzzleArms.lastBuilt = null;
        PuzzleArms.searchLine = null;
        PuzzleArms.SETUP = false;
        ReplayBridge.HANDOVER = -1;
        LlmSpikeGui.FORK_HOOK = null;
        LlmSpikeGui.FORK_FORCER = null;
        LlmSpikeGui.SEED_USED = 0L;
        LlmSpikeGui.lastPlanA = LlmSpikeGui.DEFAULT_PLAN_A;
        LlmSpikeGui.lastPlanB = LlmSpikeGui.DEFAULT_PLAN_B;
        LlmSpikeGui.puzzleSolverSeat = null;
        LlmSpikeGui.puzzleBrief = null;
        LlmSpikeGui.puzzleLastTurn = -1;
        PlayerControllerLLM.resetForNextJob();
    }
}
