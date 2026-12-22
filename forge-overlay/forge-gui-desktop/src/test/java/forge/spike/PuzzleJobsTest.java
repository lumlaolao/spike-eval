package forge.spike;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.testng.Assert;
import org.testng.annotations.Test;

/** Many puzzles in one JVM (PuzzleJobs): each job is played as a JVM of its own would play it. */
public class PuzzleJobsTest {
    /** Statics PuzzleJobs.fresh puts back. */
    private static final Set<String> RESET = Set.of(
            "EvalLog.out", "EvalLog.file", "EvalLog.writeFailed", "EvalLog.logName", "EvalLog.lastGameLine", "Swallow.COUNTS",
            "Transcript.sink", "Transcript.resolved", "Transcript.dir", "Transcript.httpFile", "Transcript.seq",
            "Transcript.errors", "Transcript.secret", "Transcript.httpFiles", "DemoFeed.active", "JevProbe.pending",
            "JevProbe.memories", "MatchMemory.gameNo", "MatchMemory.matchId", "MatchMemory.capMs", "MatchMemory.results",
            "MatchMemory.seen", "MatchMemory.swaps", "MultiSeat.places", "MultiSeat.plans", "NativeTools.DOWNGRADED",
            "PuzzleArms.scriptTape", "PuzzleArms.lastBuilt", "PuzzleArms.searchLine", "PuzzleArms.SETUP",
            "ReplayBridge.HANDOVER", "LlmSpikeGui.FORK_HOOK", "LlmSpikeGui.FORK_FORCER", "LlmSpikeGui.FORK_DECISION_SEQ",
            "LlmSpikeGui.SEED_USED", "LlmSpikeGui.lastPlanA", "LlmSpikeGui.lastPlanB", "LlmSpikeGui.gameError",
            "LlmSpikeGui.puzzleSolverSeat", "LlmSpikeGui.puzzleBrief", "LlmSpikeGui.puzzleLastTurn",
            "LlmSpikeGui.servedModels", "LlmSpikeGui.servedSeen", "LlmSpikeGui.bridgeDown", "LlmSpikeGui.breakerTrips",
            "LlmSpikeGui.contextLimits", "LlmSpikeGui.menuUnpayable", "LlmSpikeGui.untestedTried", "LlmSpikeGui.untestedPaid",
            "LlmSpikeGui.untestedHeldAsks", "LlmSpikeGui.payWithUsed", "LlmSpikeGui.payWithDropped",
            "PlayerControllerLLM.repeats", "PlayerControllerLLM.repeatStops", "PlayerControllerLLM.PRICING_FOR_SNAPSHOT");

    /** Statics that change and may stay, with why no later job can tell. */
    private static final Map<String, String> KEPT = new TreeMap<>(Map.ofEntries(
            Map.entry("LlmSpikeGui.CAPPED_GAMES", "holds games weakly by identity; a later job's game is another object"),
            Map.entry("LlmSpikeGui.envOverride", "a test seam: no run sets it"),
            Map.entry("LlmSpikePuzzle.BEFORE_WITNESS", "a test seam: no run sets it"),
            Map.entry("AnswerTool.PROPOSE_FOR_TEST", "a test seam: no run sets it"),
            Map.entry("AnswerTool.TERSE_FOR_TEST", "a test seam: no run sets it"),
            Map.entry("AnswerTool.NOTEBOOK_FOR_TEST", "a test seam: no run sets it"),
            Map.entry("PlayerControllerLLM.TEST_PROFILE_OVERRIDE", "a test seam: no run sets it"),
            Map.entry("PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE", "a test seam: no run sets it"),
            Map.entry("PlayerControllerLLM.TEST_ASK_TAP", "a test seam: no run sets it"),
            Map.entry("PlayerControllerLLM.TEST_DECISION_TAP", "a test seam: no run sets it"),
            Map.entry("PlayerControllerLLM.TEST_UNPAYABLE", "a test seam: no run sets it"),
            Map.entry("ClaudeCliBridge.plantedEnv", "a test seam: no run sets it"),
            Map.entry("HttpDeadline.IDLE_MS", "from the JVM's environment, the same for all its jobs"),
            Map.entry("OpenRouterBridge.maxPriceEnv", "from the JVM's environment, the same for all its jobs"),
            Map.entry("OpenRouterBridge.quantizationsEnv", "from the JVM's environment, the same for all its jobs"),
            Map.entry("OpenRouterBridge.ASK_ID", "per thread, and cleared when its request ends"),
            Map.entry("OpenRouterBridge.ASK_SEQ", "only counts up: a request's number is compared, never read as a count"),
            Map.entry("PlayerControllerLLM.sharedRules", "the rules text, read once and never written"),
            Map.entry("PlayerControllerLLM.hookNames", "the engine's hook names, read once by reflection"),
            Map.entry("PlayerControllerLLM.SURFACES", "the coverage report of a test JVM (harness.surface.report)"),
            Map.entry("PlayerLookahead.paperField", "a reflection handle"),
            Map.entry("PlayerLookahead.paperCardField", "a reflection handle's name"),
            Map.entry("HttpDeadline.LAST_STOP", "per thread, and each game has its own"),
            Map.entry("HttpDeadline.LAST_INFO", "per thread, and each game has its own"),
            Map.entry("LlmSpikeGui.ASK_STOP", "per thread, and each game has its own"),
            Map.entry("LlmSpikeGui.PROPOSAL_ROW", "per thread, and each game has its own"),
            Map.entry("LlmSpikeGui.DECLARED_ROW", "per thread, and each game has its own"),
            Map.entry("LlmSpikeGui.LOST_ROW", "per thread, and each game has its own"),
            Map.entry("LlmSpikeGui.CONCEDED_ROW", "per thread, and each game has its own"),
            Map.entry("LlmSpikeGui.REPEAT_ROW", "per thread, and each game has its own"),
            Map.entry("LlmSpikeGui.CONTROLLED_ROW", "per thread, and each game has its own"),
            Map.entry("PlayerControllerLLM.BUILDING_CONTROLLED", "per thread, and each game has its own"),
            Map.entry("PlayerLookahead.DEPTH", "per thread, and each game has its own"),
            Map.entry("PlayerLookahead.COPY_SEAT", "per thread, and each game has its own"),
            Map.entry("PuzzleJobs.job", "the session's own"),
            Map.entry("PuzzleJobs.jobThread", "the session's own"),
            Map.entry("PuzzleJobs.output", "the session's own"),
            Map.entry("PuzzleJobs.replies", "the session's own")));

    /** Final collections and arrays filled once, when their class loads, and only read after. */
    private static final Set<String> CONSTANT = Set.of(
            "AnswerTool.ACTION_FIELDS", "LlmCostDecision.NO_CHOICE",
            "GameHistory.EVENT_TYPES", "GameHistory.HIGH_SIGNAL", "JevProbe.VARIANTS", "PlayerControllerAiLogging.NO_INTEL",
            "PlayerControllerLLM.FAST_TIER_TYPES", "PlayerControllerLLM.FLEXIBLE_SEPARATOR_KEYS",
            "PlayerControllerLLM.UNIQUENESS_NEUTRAL", "PlayerLookahead$UncopiedEffects.COPIED", "SeatObservation.CAST_ONLY",
            "SeatObservation.EVENT_TYPES", "LlmSpikePuzzle.ENFORCED_GOALS", "LlmSpikePuzzle.SOLVER_ARMS", "ModelCfg.TABLE");

    /** The test classes beside the harness's in one classes directory: a *Test, or one of its helpers. */
    private static final Set<String> TEST_HELPERS = Set.of("AskContract", "HarnessEnvOurs", "QuickRetries", "RulesProbeLabelExport",
            "SurfaceHooks", "TestTmp");

    private static File classes() throws Exception {
        return new File(LlmSpikeGui.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static String name(Field f) {
        return f.getDeclaringClass().getName().replaceAll("^forge\\.spike\\.", "") + "." + f.getName();
    }

    /** Every static of the harness a run could change: not final, or a final holder of changeable things. */
    private static List<Field> mutableStatics() throws Exception {
        List<Field> out = new ArrayList<>();
        for (File f : new File(classes(), "forge/spike").listFiles((d, n) -> n.endsWith(".class"))) {
            String n = f.getName().replace(".class", ""), top = n.replaceAll("\\$.*", "");
            if (top.endsWith("Test") || TEST_HELPERS.contains(top)) continue;
            for (Field s : Class.forName("forge.spike." + n, false, PuzzleJobsTest.class.getClassLoader()).getDeclaredFields()) {
                if (!Modifier.isStatic(s.getModifiers()) || s.isSynthetic()) continue;
                if (Modifier.isFinal(s.getModifiers())) {
                    Class<?> t = s.getType();
                    if (!Map.class.isAssignableFrom(t) && !Collection.class.isAssignableFrom(t) && t != ThreadLocal.class
                            && !t.getName().startsWith("java.util.concurrent.atomic.")) continue;
                    s.setAccessible(true);
                    Object v = s.get(null);
                    if (v.getClass().getName().matches("java\\.util\\.(ImmutableCollections|Collections\\$Unmodifiable|Arrays).*")) continue;
                }
                s.setAccessible(true);
                out.add(s);
            }
        }
        return out;
    }

    // Red when a mutable static is added to the harness and named nowhere here (seen red with PuzzleArms.lastBuilt out).
    @Test
    public void everyMutableStaticIsPutBackOrNamedWithWhyItMayStay() throws Exception {
        Set<String> found = new TreeSet<>(), named = new TreeSet<>(RESET);
        for (Field f : mutableStatics()) found.add(name(f));
        named.addAll(KEPT.keySet());
        named.addAll(CONSTANT);
        Set<String> unnamed = new TreeSet<>(found), gone = new TreeSet<>(named);
        unnamed.removeAll(named);
        gone.removeAll(found);
        Assert.assertEquals(unnamed.toString(), "[]", "a static a job may change: reset it in PuzzleJobs.fresh (RESET), or say in KEPT why it may stay");
        Assert.assertEquals(gone.toString(), "[]", "named here and no longer in the harness");
    }

    /** A value no new JVM has. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void spoil(Field f, sun.misc.Unsafe unsafe) throws Exception {
        Class<?> t = f.getType();
        Object v = f.get(null);
        if (v instanceof Map) { ((Map) v).put("spoilt", f.getName().equals("swaps") ? new ArrayList<>() : 7); return; }
        if (v instanceof Collection) { ((Collection) v).add("results".equals(f.getName()) ? new String[] {"x"} : "spoilt"); return; }
        if (v instanceof AtomicInteger) { ((AtomicInteger) v).set(99); return; }
        if (t == boolean.class) f.setBoolean(null, true);
        else if (t == int.class) f.setInt(null, 99);
        else if (t == long.class) f.setLong(null, 99L);
        else if (t == String.class) f.set(null, "spoilt");
        else if (t == File.class) f.set(null, new File("spoilt"));
        else if (t == java.io.PrintWriter.class) f.set(null, new java.io.PrintWriter(java.io.Writer.nullWriter()));
        else if (t.isInterface()) f.set(null, Proxy.newProxyInstance(t.getClassLoader(), new Class<?>[] {t}, (p, m, a) -> null));
        else {
            Object o = unsafe.allocateInstance(t == forge.LobbyPlayer.class ? LobbyPlayerLLM.class : t == PuzzleArms.ArmRandom.class
                    ? PuzzleArms.Script.class : t);
            if (o instanceof DemoFeed) {
                Field out = DemoFeed.class.getDeclaredField("out");
                out.setAccessible(true);
                out.set(o, new java.io.PrintWriter(java.io.Writer.nullWriter()));
            }
            f.set(null, o);
        }
    }

    private static String shown(Object v) {
        if (v == null || v instanceof String || v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        if (v instanceof Map) return "map of " + ((Map<?, ?>) v).size();
        if (v instanceof Collection) return "collection of " + ((Collection<?>) v).size();
        return "an object";
    }

    /** The harness's classes loaded again, their statics as a new JVM has them; everything else is shared. */
    private static ClassLoader newJvm() throws Exception {
        return new URLClassLoader(new URL[] {classes().toURI().toURL()}, PuzzleJobsTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                if (!n.startsWith("forge.spike.")) return super.loadClass(n, resolve);
                synchronized (getClassLoadingLock(n)) {
                    Class<?> c = findLoadedClass(n);
                    return c != null ? c : findClass(n);
                }
            }
        };
    }

    // Red when PuzzleJobs.fresh leaves one of RESET as a job left it, or puts back another value than a new JVM's (seen
    // red without the scriptTape line, and with EvalLog.logName reset to null).
    @Test
    public void freshLeavesEveryResetStaticAsANewJvmHasIt() throws Exception {
        Field u = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        u.setAccessible(true);
        ClassLoader fresh = newJvm();
        Map<String, String> want = new TreeMap<>(), got = new TreeMap<>(), spoilt = new TreeMap<>();
        List<Field> reset = new ArrayList<>();
        for (Field f : mutableStatics()) if (RESET.contains(name(f))) reset.add(f);
        for (Field f : reset) {
            Field n = Class.forName(f.getDeclaringClass().getName(), true, fresh).getDeclaredField(f.getName());
            n.setAccessible(true);
            want.put(name(f), shown(n.get(null)));
            f.get(null);   // its class is loaded before any field is spoilt
        }
        try {
            for (Field f : reset) {
                spoil(f, (sun.misc.Unsafe) u.get(null));
                spoilt.put(name(f), shown(f.get(null)));
            }
            for (String n : want.keySet())
                if (!"Transcript.sink".equals(n)) Assert.assertNotEquals(spoilt.get(n), want.get(n), n + " was not spoilt, so nothing is tested");
        } finally {
            PuzzleJobs.fresh();
        }
        for (Field f : reset) got.put(name(f), shown(f.get(null)));
        Assert.assertEquals(got, want);
    }

    // Red when PUZZLE_JOBS=true (or 0) quietly plays a full game instead.
    @Test
    public void puzzleJobsIsUnsetOrOne() {
        Assert.assertFalse(PuzzleJobs.on(null));
        Assert.assertFalse(PuzzleJobs.on(" "));
        Assert.assertTrue(PuzzleJobs.on("1"));
        Assert.assertThrows(IllegalArgumentException.class, () -> PuzzleJobs.on("true"));
    }

    private static JsonObject job(Path log, String... env) throws Exception {
        JsonObject o = new JsonObject(), e = new JsonObject();
        for (int i = 0; i < env.length; i += 2) e.addProperty(env[i], env[i + 1]);
        o.addProperty("id", 7);
        o.addProperty("log", log.toString());
        o.add("env", e);
        return PuzzleJobs.play(o.toString());
    }

    // Red when PuzzleJobs.play takes a name outside NAMES (the setting would then hold for one job and look like the
    // session's, or never reach the static that read it at class load).
    @Test
    public void aJobSettingAnythingElseIsRefusedUnplayed() throws Exception {
        Path d = TestTmp.dir("pzl-jobs");
        JsonObject r = job(d.resolve("jvm.log"), "PUZZLE", "RP_035", "LOOKAHEAD", "1", "EVAL_OUT", d.toString());
        Assert.assertEquals(r.get("exit").getAsInt(), 2);
        Assert.assertTrue(r.get("refused").getAsString().startsWith("LOOKAHEAD"), r.toString());
        Assert.assertFalse(Files.exists(d.resolve("puzzle-results.jsonl")));
        Assert.assertTrue(job(d.resolve("jvm.log"), "EVAL_OUT", d.toString()).get("refused").getAsString().contains("PUZZLE"));
        Assert.assertTrue(PuzzleJobs.play("not a job").has("refused"));
    }

    private static JsonObject row(Path d) throws Exception {
        List<String> rows = Files.readAllLines(d.resolve("puzzle-results.jsonl"));
        Assert.assertEquals(rows.size(), 1);
        return JsonParser.parseString(rows.get(0)).getAsJsonObject();
    }

    // Red when a job's System.exit ends the JVM (PuzzleJobs.exit calling System.exit: this test's JVM is gone), and when
    // a job reads the JVM's environment for a name of its own (env(String) without the job).
    @Test
    public void aFailingJobEndsAloneAndTheNextOnePlaysTheSameGame() throws Exception {
        new LineFindingProbeTest().initializeModel();
        Path d = TestTmp.dir("pzl-jobs");
        String a = pzl("RP_035"), b = pzl("RP_041");
        String[] dirs = {"a1", "bad", "missing", "search", "b", "a2"};
        for (String s : dirs) Files.createDirectories(d.resolve(s));
        java.util.function.Function<String, String> out = s -> d.resolve(s).toString();
        Path log = d.resolve("jvm.log");
        Assert.assertEquals(play(log, a, "random", out.apply("a1"), "120000"), 0);
        Assert.assertEquals(play(log, a, "random", out.apply("bad"), "2m"), 2);          // envLong's exit
        Assert.assertEquals(play(log, "/no/such.pzl", "random", out.apply("missing"), "120000"), 2);   // main's catch
        JsonObject s = job(log, "PUZZLE", b, "CONTROLLER_A", "search", "CONTROLLER_B", "ai", "PZL_SEEDS", "1",
                "EVAL_OUT", out.apply("search"), "GAME_CAP_MS", "60000", "PZL_SEARCH_BUDGET", "5", "PZL_UNIQUE_BUDGET", "0");
        Assert.assertEquals(s.get("exit").getAsInt(), 0, s.toString());
        Assert.assertEquals(play(log, b, "random", out.apply("b"), "120000"), 0);
        Assert.assertEquals(play(log, a, "random", out.apply("a2"), "120000"), 0);
        Assert.assertFalse(Files.exists(d.resolve("bad/puzzle-results.jsonl")));
        JsonObject first = row(d.resolve("a1")), again = row(d.resolve("a2"));
        first.remove("duration_ms");
        again.remove("duration_ms");
        Assert.assertEquals(again, first);
        Assert.assertNotEquals(row(d.resolve("b")).get("log_sha256"), first.get("log_sha256"));
        Assert.assertEquals(PuzzleJobs.env("PUZZLE"), System.getenv("PUZZLE"), "no job's value outlives it");
    }

    private static String pzl(String id) { return new File(PuzzleSetupTest.REPO, "eval/puzzles/rules-pilot/" + id + ".pzl").getPath(); }

    private static int play(Path log, String puzzle, String arm, String out, String cap) throws Exception {
        JsonObject r = job(log, "PUZZLE", puzzle, "CONTROLLER_A", arm, "CONTROLLER_B", "ai", "PZL_SEEDS", "1", "EVAL_OUT", out,
                "GAME_CAP_MS", cap);
        Assert.assertFalse(r.has("closing"), r.toString());
        return r.get("exit").getAsInt();
    }
}
