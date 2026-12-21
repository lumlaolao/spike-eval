package forge.spike;

final class EvalLog {
    private static volatile java.io.PrintWriter out; // volatile: on() reads unsynchronized from both seats
    private static volatile java.io.File file; // the exact file `out` is writing
    /** Whether a row of the open log failed to write (disk full): PrintWriter swallows the IOException, so
     *  RowWriter asks checkError() after every row (issue #427). The game line records it
     *  (eval_log_write_failed) and every scorer refuses the game, since its log may be cut. */
    private static volatile boolean writeFailed;
    private static volatile String logName = "";
    /** The log's writer: each row is followed by checkError(), which PrintWriter otherwise never surfaces. (Not
     *  write(): eval/demo/demo_compare.py ports write() whole into older overlays and its test pins the text.) */
    private static final class RowWriter extends java.io.PrintWriter {
        RowWriter(java.io.Writer w) { super(w, true); }
        @Override public void println(String row) {
            if (row != null && row.startsWith("{\"t\":\"game\"")) lastGameLine = row;
            super.println(row);
            if (!writeFailed && checkError()) {
                writeFailed = true;
                System.out.println("[EVAL] write failed: " + logName + " (rows may be lost or cut; the game is not scored)");
            }
        }
    }
    static synchronized void init(long seed) {
        Swallow.reset();   // a game's swallowed count is its own (several games in one JVM: the fork runner)
        String dir = PuzzleJobs.env("EVAL_OUT");
        if (dir == null || dir.isEmpty()) return;
        initToDir(dir, seed);
    }
    /** Open the per-game jsonl under {@code dir} (env-independent). Production {@link #init} reads
     *  EVAL_OUT; LlmSpikeTest drives this directly since it cannot set an env var in-process. */
    static synchronized void initToDir(String dir, long seed) {
        if (out != null) return;
        writeFailed = false;
        try {
            java.io.File d = new java.io.File(dir);
            d.mkdirs();
            file = new java.io.File(d, "game-" + seed + "-" + System.currentTimeMillis() + ".jsonl");
            logName = file.getName();
            out = new RowWriter(new java.io.FileWriter(file, true));
            // run_batch.py reads this from the game's log to set a crashed attempt's file aside: the
            // name carries the seed but not the seat swap, and both swaps of a seed can run at once.
            System.out.println("[EVAL] jsonl " + file.getName());
        } catch (Exception e) { System.out.println("[EVAL] log init failed: " + e); }
    }
    /** The game log on, its rows written nowhere: a step search (LlmSpikePuzzle.stepSearch) checks each replayed row
     *  through the fork hook, which only a written row reaches, over hundreds of rollouts nobody reads. */
    static synchronized void initDiscard() {
        if (out != null) return;
        writeFailed = false;
        out = new java.io.PrintWriter(java.io.Writer.nullWriter());
    }
    /** Test hook: the log writes to {@code w} (one that throws, to stand in for a full disk). */
    static synchronized void initToWriter(java.io.Writer w, String name) {
        if (out != null) return;
        writeFailed = false;
        logName = name;
        out = new RowWriter(w);
    }
    /** The last game line written (RowWriter): the match line's conditions (MatchMemory.matchLine). */
    static volatile String lastGameLine;
    static synchronized void write(String json) {
        if (out == null) return;
        if (json.startsWith("{\"t\":\"decision\"")) DemoFeed.beforeDecisionRow();  // display only (DEMO_FEED)
        out.println(json);
    }
    static boolean writeFailed() { return writeFailed; }
    /** A closed log as a new JVM has it (PuzzleJobs.fresh). */
    static synchronized void resetForNextJob() { writeFailed = false; logName = ""; lastGameLine = null; }
    /** A row that could not be built: said, and the log counted as cut, as a failed write is (critique A39). */
    static void rowLost(String what, Exception e) {
        writeFailed = true;
        System.out.println("[EVAL] row lost: " + what + " (" + e + "); the game is not scored");
    }
    static boolean on() { return out != null; }
    /** The file currently being written (null if EVAL_OUT unset). */
    static java.io.File currentFile() { return file; }
    /** Flush + detach the writer so a subsequent {@link #init}/{@link #initToDir} can open a fresh
     *  file (a test seam: flush+detach). */
    static synchronized void closeForTest() {
        if (out != null) { out.flush(); out.close(); out = null; file = null; }
    }
}
