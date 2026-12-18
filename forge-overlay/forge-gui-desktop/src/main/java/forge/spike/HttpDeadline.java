package forge.spike;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One HTTP exchange bounded by a real wall-clock deadline -- headers AND body.
 *
 * <p>Why this exists as its own class rather than an inline {@code client.send(...)}:
 * {@link HttpRequest.Builder#timeout} bounds only the wait for the response HEADERS. Once a 200 is
 * on the wire the body read is unbounded, so a server that answers instantly and then dribbles is
 * never cut off. OpenRouter does exactly that -- it emits headers up front and keepalive bytes for
 * the duration of a long generation -- which made every per-model {@code timeoutMs} in
 * {@code ModelCfg} advisory on that lane. Measured: 339101 ms and 309920 ms replies under a
 * configured 90000 ms, no {@code HttpTimeoutException}
 * (runs/pzl/llm/fail-0b5e9844fb067ab9.log, fail-75b8f1921281fffb.log). Consequence: the PZL LLM arm
 * ran every puzzle past its 600 s wall-clock cap, scored them all INVALID, and produced zero rows --
 * the axis's first model score, still PENDING in RESULTS.md.
 *
 * <p>The Claude CLI lane never had this hole: it runs a deadline loop and calls
 * {@code destroyForcibly()} on expiry. Extracting this makes the HTTP lane mean the same thing by
 * the same word, and -- unlike the bridge itself, whose base URL is a {@code static final} read of
 * {@code OPENROUTER_BASE_URL} at class-init and therefore cannot be pointed at a test server --
 * leaves something a test can actually drive. See OpenRouterTimeoutTest.
 */
final class HttpDeadline {
    private HttpDeadline() { }

    /** How long a connection may stay silent before it is treated as stalled (OPENROUTER_IDLE_MS, 0 turns it off).
     *  3 to 5 calls in each C3 game (2026-10-16) got nothing back until the 300 s deadline, once "header parser
     *  received no bytes": 15-25 minutes of every game spent waiting on dead connections. Not final only so a test
     *  can shorten it around one bridge call (and put it back); play reads the environment's value. */
    static volatile long IDLE_MS = idleFromEnv();

    private static long idleFromEnv() {
        try { return Math.max(0, Long.parseLong(System.getenv().getOrDefault("OPENROUTER_IDLE_MS", "90000"))); }
        catch (NumberFormatException e) { return 90000; }
    }

    /** How far past the loop's deadline the request's own {@link HttpRequest.Builder#timeout} (the headers phase)
     *  fires (issue #388). Were the two the same number, the client's {@code HttpTimeoutException} (an {@code error}
     *  row) would race the poll loop's {@code left <= 0} check (a {@code stop="deadline"} row) at the deadline; the
     *  margin lets the loop always get there first, and leaves the request timeout as the backstop for a loop that is
     *  not running. The client's connect timeout is not given the margin: it equals the deadline. */
    static final long REQUEST_MARGIN_MS = 2000;

    /** The value for {@code HttpRequest.Builder.timeout} when {@link #send} is given {@code remainingMs}. */
    static java.time.Duration requestTimeout(long remainingMs) {
        return java.time.Duration.ofMillis(remainingMs + REQUEST_MARGIN_MS);
    }

    /** Why the last {@link #send} on this thread returned null: "deadline", "no-headers" or "silent", or null. */
    static final ThreadLocal<String> LAST_STOP = new ThreadLocal<>();
    /** The connection gave no reply (no headers, or it went silent): the transport failed (issue #369). A "deadline"
     *  stop is the model's time spent. */
    static boolean gaveNoReply(String stop) { return "no-headers".equals(stop) || "silent".equals(stop); }
    /** An exception from a send that is the transport failing (connection refused or reset, an IO error); not the
     *  request's own deadline (HttpTimeoutException: the model's time), nor a reply that could not be read. */
    static boolean transportError(Exception e) {
        // A connect timeout made no connection at all: transport. Its parent, the request's own timeout, is the deadline.
        return e instanceof java.net.http.HttpConnectTimeoutException
                || (e instanceof java.io.IOException && !(e instanceof java.net.http.HttpTimeoutException));
    }
    /** The status and headers of the last {@link #send} on this thread, once they arrived (null before): a call cut
     *  off after its headers still has them, for the run's record (Transcript). */
    static final ThreadLocal<HttpResponse.ResponseInfo> LAST_INFO = new ThreadLocal<>();

    /**
     * Sends {@code req} and returns the response, or {@code null} if {@code remainingMs} elapses
     * first (the in-flight exchange is cancelled). A transport failure is rethrown unwrapped, so
     * callers log the real fault rather than an {@link ExecutionException} wrapper.
     */
    static <T> HttpResponse<T> send(HttpClient client, HttpRequest req,
                                    HttpResponse.BodyHandler<T> handler, long remainingMs)
            throws Exception {
        return send(client, req, handler, remainingMs, IDLE_MS);
    }

    /**
     * As above, and also gives up early on a connection that has gone silent, so the caller can retry at once instead
     * of waiting out the whole deadline. Two signs, each safe for a model that reasons for minutes:
     * <ul>
     *   <li>no response headers after {@code idleMs}: OpenRouter sends them at once for a live request;</li>
     *   <li>body bytes arrived (OpenRouter's keep-alive whitespace) and then none for {@code idleMs}. A reply that sends
     *       nothing until it is done is never cut by this: the rule waits for a first keep-alive byte.</li>
     * </ul>
     */
    static <T> HttpResponse<T> send(HttpClient client, HttpRequest req,
                                    HttpResponse.BodyHandler<T> handler, long remainingMs, long idleMs)
            throws Exception {
        return send(client, req, handler, remainingMs, idleMs, 0, null);
    }

    /** How long a request may go without a content byte (keep-alive whitespace does not count) before one identical
     *  second request is sent beside it and the first 2xx answer of the two is taken (OPENROUTER_HEDGE_MS, a condition
     *  stamped openrouter_hedge_ms; run_batch.py --hedge-ms). Default 0, off: replies are not streamed, so a reply's
     *  first content byte is its whole answer, and a call that thinks longer than the delay is hedged and billed twice.
     *  Real answers past 60 s are on record (GAME-LOOP-LOG.md: 4.4 minutes in g01; ModelCfg: 16000 tokens took 80-130
     *  s), and the share of calls past any delay is not measured for the game model. Not final only so a test can set
     *  it; play reads the environment's value. A loopback endpoint is never hedged (OpenRouterBridge). */
    static volatile long HEDGE_MS = hedgeFromEnv();

    static long hedgeFromEnv() {
        try { return Math.max(0, Long.parseLong(System.getenv().getOrDefault("OPENROUTER_HEDGE_MS", "0").trim())); }
        catch (NumberFormatException e) { return 0; }
    }

    /** What the hedge did on the last {@link #send} on this thread: null when no second request was sent. */
    static final class Hedge {
        /** "first" or "hedge": which request's 2xx reply was returned; null when neither gave one. */
        String winner;
        /** When the second request was sent, in ms after the first was sent. */
        long sentAtMs;
        /** The deadline left when the hedge's reply was taken: the most a stall that never answered would have cost. */
        long savedMs;
        /** The other request's reply when it also completed (it was billed), else null. */
        HttpResponse<?> loser;
        /** The other request was cancelled before it answered: what it was billed is not known. */
        boolean loserCancelled;
    }
    static final ThreadLocal<Hedge> LAST_HEDGE = new ThreadLocal<>();

    /** One request in flight, with what its connection has sent so far. */
    private static final class Attempt<T> {
        /** When the idle rule's clock started: the first request's send, for both (a hedge does not restart it). */
        final long start;
        final java.util.concurrent.atomic.AtomicLong last;
        final java.util.concurrent.atomic.AtomicBoolean headers = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean bytes = new java.util.concurrent.atomic.AtomicBoolean();
        /** A byte that is not whitespace arrived: the reply itself, not a keep-alive. */
        final java.util.concurrent.atomic.AtomicBoolean content = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicReference<HttpResponse.ResponseInfo> seen =
                new java.util.concurrent.atomic.AtomicReference<>();
        final CompletableFuture<HttpResponse<T>> pending;

        Attempt(HttpClient client, HttpRequest req, HttpResponse.BodyHandler<T> handler, long start) {
            this.start = start;
            this.last = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
            HttpResponse.BodyHandler<T> tracking = info -> {
                seen.set(info);
                headers.set(true);
                last.set(System.currentTimeMillis());
                HttpResponse.BodySubscriber<T> inner = handler.apply(info);
                return new HttpResponse.BodySubscriber<T>() {
                    @Override public java.util.concurrent.CompletionStage<T> getBody() { return inner.getBody(); }
                    @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { inner.onSubscribe(s); }
                    @Override public void onNext(java.util.List<java.nio.ByteBuffer> item) {
                        bytes.set(true);
                        last.set(System.currentTimeMillis());
                        if (!content.get()) for (java.nio.ByteBuffer b : item)
                            for (int i = b.position(); i < b.limit(); i++)
                                if (!Character.isWhitespace(b.get(i))) { content.set(true); break; }
                        inner.onNext(item);
                    }
                    @Override public void onError(Throwable t) { inner.onError(t); }
                    @Override public void onComplete() { inner.onComplete(); }
                };
            };
            pending = client.sendAsync(req, tracking);
        }

        /** "no-headers" or "silent" when this connection has stalled by the idle rule, else null. */
        String stalled(long now, long idleMs) {
            if (idleMs > 0 && !headers.get() && now - start > idleMs) return "no-headers";
            if (idleMs > 0 && bytes.get() && now - last.get() > idleMs) return "silent";
            return null;
        }
    }

    /**
     * As above, and with {@code hedgeMs > 0}: once the first request has sent no content byte for {@code hedgeMs}, one
     * identical second request is sent on {@code hedgeClient} (its own connection, never multiplexed on the first's),
     * at most one; both race under the one deadline and one idle clock, the first 2xx reply is returned and the other
     * cancelled. A request that fails, stalls or answers non-2xx while the other is in flight is set aside; when no 2xx
     * arrives, the last one set aside is what the call returns or throws. {@code onHedge} runs when the second request
     * is sent (the transcript's sent row). {@link #LAST_HEDGE} says what happened.
     */
    static <T> HttpResponse<T> send(HttpClient client, HttpClient hedgeClient, HttpRequest req,
                                    HttpResponse.BodyHandler<T> handler, long remainingMs, long idleMs, long hedgeMs,
                                    Runnable onHedge) throws Exception {
        LAST_STOP.remove();
        LAST_INFO.remove();
        LAST_HEDGE.remove();
        final long start = System.currentTimeMillis();
        final Attempt<T> first = new Attempt<>(client, req, handler, start);
        final long deadline = start + remainingMs;
        Hedge hedge = null;
        HttpResponse<T> setAsideResp = null;   // a non-2xx reply set aside while the other request was in flight
        Exception setAsideError = null;        // a failure set aside likewise
        java.util.List<Attempt<T>> live = new java.util.ArrayList<>(java.util.List.of(first));
        while (true) {
            long now = System.currentTimeMillis();
            long left = deadline - now;
            if (left <= 0) {
                for (Attempt<T> a : live) a.pending.cancel(true);
                if (hedge != null) hedge.loserCancelled = true;
                LAST_STOP.set("deadline"); LAST_INFO.set(first.seen.get());
                return null;
            }
            if (hedgeMs > 0 && hedge == null && live.contains(first) && !first.pending.isDone() && !first.content.get()
                    && now - start >= hedgeMs) {
                if (onHedge != null) onHedge.run();
                live.add(new Attempt<>(hedgeClient == null ? client : hedgeClient, req, handler, start));
                hedge = new Hedge();
                hedge.sentAtMs = now - start;
                LAST_HEDGE.set(hedge);
            }
            Attempt<T> done = null;
            for (Attempt<T> a : live) if (a.pending.isDone()) { done = a; break; }
            if (done == null) {
                try {
                    // Wait on whichever finishes first, polling at most every 250 ms for the stall rules.
                    CompletableFuture.anyOf(live.stream().map(a -> a.pending).toArray(CompletableFuture[]::new))
                            .get(Math.min(left, 250), TimeUnit.MILLISECONDS);
                } catch (TimeoutException | ExecutionException | java.util.concurrent.CancellationException ignore) {
                    // A finished or failed attempt is read below; a timeout falls through to the stall rules.
                }
                now = System.currentTimeMillis();
                for (Attempt<T> a : new java.util.ArrayList<>(live)) {
                    if (a.pending.isDone()) continue;
                    String stop = a.stalled(now, idleMs);
                    if (stop == null) continue;
                    a.pending.cancel(true);
                    live.remove(a);
                    if (live.isEmpty()) {
                        if (setAsideError != null) throw setAsideError;
                        if (setAsideResp != null) return setAsideResp;
                        LAST_STOP.set(stop); LAST_INFO.set(a.seen.get());
                        return null;
                    }
                }
                continue;
            }
            live.remove(done);
            HttpResponse<T> resp;
            try {
                resp = done.pending.get();
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                Exception e = cause instanceof Exception ? (Exception) cause : new RuntimeException(cause);
                if (!live.isEmpty()) { setAsideError = e; continue; }   // the other request is still in flight
                if (setAsideResp != null) return setAsideResp;
                throw e;
            }
            if (resp.statusCode() / 100 != 2 && !live.isEmpty()) { setAsideResp = resp; setAsideError = null; continue; }
            if (hedge != null && resp.statusCode() / 100 == 2) {
                now = System.currentTimeMillis();
                hedge.winner = done == first ? "first" : "hedge";
                hedge.savedMs = done == first ? 0 : Math.max(0, deadline - now);
                for (Attempt<T> other : live) {
                    // A reply already arriving is billed whatever happens: read it to the end (2 s at most) and keep it.
                    if (other.content.get() || other.pending.isDone()) {
                        try { hedge.loser = other.pending.get(Math.min(2000, Math.max(1, deadline - now)), TimeUnit.MILLISECONDS); }
                        catch (Exception ignore) { other.pending.cancel(true); hedge.loserCancelled = true; }
                    } else { other.pending.cancel(true); hedge.loserCancelled = true; }
                }
            }
            return resp;
        }
    }

    /** {@link #send} with the hedge on the request's own client. */
    static <T> HttpResponse<T> send(HttpClient client, HttpRequest req, HttpResponse.BodyHandler<T> handler,
                                    long remainingMs, long idleMs, long hedgeMs, Runnable onHedge) throws Exception {
        return send(client, null, req, handler, remainingMs, idleMs, hedgeMs, onHedge);
    }
}
