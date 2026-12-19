package forge.spike;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.OutputStream;

import javax.imageio.ImageIO;

import javax.swing.SwingUtilities;

import forge.view.FFrame;
import forge.view.FView;

/**
 * Autonomous window recorder. Paints the Forge {@link FFrame} to a BufferedImage on a fixed-fps timer
 * and pipes PNG frames straight into an ffmpeg subprocess (image2pipe -> H.264 mp4). Because the Swing
 * app renders ITSELF into the image, this needs NO macOS Screen-Recording (TCC) permission and captures
 * exactly the Forge window — nothing else on screen. Opt-in via env RECORD=1; RECORD_OUT sets the output
 * path (default ~/Downloads/forge-game-<ts>.mp4), RECORD_FPS the frame rate (default 8, clamped 1..30).
 */
final class WindowRecorder {
    private final int fps;
    private final String outPath;
    private volatile boolean running;
    private Process ff;
    private OutputStream ffIn;
    private Thread thread;
    private int w, h;

    private WindowRecorder(int fps, String outPath) { this.fps = fps; this.outPath = outPath; }

    static WindowRecorder startFromEnv() {
        int fps = 8;
        try { String f = System.getenv("RECORD_FPS"); if (f != null) fps = Math.max(1, Math.min(30, Integer.parseInt(f.trim()))); }
        catch (Exception ignore) { Swallow.note("LlmSpikeGui.startFromEnv#1", ignore); }
        String out = System.getenv("RECORD_OUT");
        if (out == null || out.isEmpty())
            out = System.getProperty("user.home") + "/Downloads/forge-game-" + System.currentTimeMillis() + ".mp4";
        WindowRecorder r = new WindowRecorder(fps, out);
        return r.start() ? r : null;
    }

    private boolean start() {
        try {
            FFrame frame = waitForFrame(20000);
            if (frame == null) { System.out.println("[REC] no Forge frame appeared; recording disabled"); return false; }
            int[] wh = sizeOf(frame);
            w = wh[0]; h = wh[1];
            ProcessBuilder pb = new ProcessBuilder("ffmpeg", "-y",
                    "-f", "image2pipe", "-framerate", String.valueOf(fps), "-i", "-",
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", outPath);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(new java.io.File(outPath + ".ffmpeg.log")));
            ff = pb.start();
            ffIn = ff.getOutputStream();
            running = true;
            thread = new Thread(this::loop, "window-recorder");
            thread.setDaemon(true);
            thread.start();
            System.out.println("[REC] recording Forge window " + w + "x" + h + " @ " + fps + "fps -> " + outPath);
            return true;
        } catch (Exception e) {
            System.out.println("[REC] failed to start: " + e);
            return false;
        }
    }

    private void loop() {
        long frameNs = 1_000_000_000L / fps;
        while (running && ff.isAlive()) {
            long t0 = System.nanoTime();
            try {
                BufferedImage img = capture();
                if (img != null) { ImageIO.write(img, "png", ffIn); ffIn.flush(); }
            } catch (Exception e) { Swallow.note("LlmSpikeGui.loop#r1", e); break; } // broken pipe / ffmpeg gone
            long restMs = (frameNs - (System.nanoTime() - t0)) / 1_000_000L;
            if (restMs > 0) { try { Thread.sleep(restMs); } catch (InterruptedException ie) { Swallow.note("LlmSpikeGui.loop#r2 (expected)", ie); break; } }
        }
    }

    private BufferedImage capture() throws Exception {
        final FFrame frame = FView.SINGLETON_INSTANCE.getFrame();
        if (frame == null || !frame.isShowing()) return null;
        final BufferedImage[] out = new BufferedImage[1];
        Runnable r = () -> {
            try {
                int cw = Math.max(2, frame.getWidth() & ~1), ch = Math.max(2, frame.getHeight() & ~1);
                BufferedImage bi = new BufferedImage(cw, ch, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = bi.createGraphics();
                frame.printAll(g); // render the whole frame (skinned title bar + match view) into the image
                g.dispose();
                out[0] = bi;
            } catch (Exception ignore) { Swallow.note("LlmSpikeGui.capture#1", ignore); }
        };
        if (SwingUtilities.isEventDispatchThread()) r.run(); else SwingUtilities.invokeAndWait(r);
        BufferedImage bi = out[0];
        if (bi == null) return null;
        if (bi.getWidth() != w || bi.getHeight() != h) { // window resized -> scale to the fixed encode size
            BufferedImage fixed = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = fixed.createGraphics();
            g.drawImage(bi, 0, 0, w, h, null);
            g.dispose();
            return fixed;
        }
        return bi;
    }

    void stop() {
        if (!running && ff == null) return;
        running = false;
        try { if (thread != null) thread.join(3000); } catch (Exception ignore) { Swallow.note("LlmSpikeGui.stop#1", ignore); }
        try { if (ffIn != null) { ffIn.flush(); ffIn.close(); } } catch (Exception ignore) { Swallow.note("LlmSpikeGui.stop#2", ignore); } // EOF -> ffmpeg finalizes moov
        try { if (ff != null) ff.waitFor(); } catch (Exception ignore) { Swallow.note("LlmSpikeGui.stop#3", ignore); }
        System.out.println("[REC] recording finalized -> " + outPath);
    }

    private static int[] sizeOf(FFrame frame) throws Exception {
        final int[] wh = new int[2];
        Runnable r = () -> { wh[0] = Math.max(2, frame.getWidth() & ~1); wh[1] = Math.max(2, frame.getHeight() & ~1); };
        if (SwingUtilities.isEventDispatchThread()) r.run(); else SwingUtilities.invokeAndWait(r);
        return wh;
    }

    private static FFrame waitForFrame(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                FFrame f = FView.SINGLETON_INSTANCE.getFrame();
                if (f != null && f.isShowing() && f.getWidth() > 0) return f;
            } catch (Exception ignore) { Swallow.note("LlmSpikeGui.waitForFrame#1", ignore); }
            try { Thread.sleep(200); } catch (InterruptedException ie) { Swallow.note("LlmSpikeGui.waitForFrame#r1 (expected)", ie); return null; }
        }
        return null;
    }
}
