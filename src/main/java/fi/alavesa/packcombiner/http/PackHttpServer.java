package fi.alavesa.packcombiner.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Dedicated single-port HTTP host for the combined pack (the alternative to serving it on the Minecraft port).
 * <ul>
 * <li>{@code GET|HEAD /pack/<sha1>.zip}: the active pack, streamed from disk in 64 KB chunks with Content-Length, ETag and
 * immutable cache headers; 404 for any other hash, 405 for other methods</li>
 * <li>{@code GET /health}: JSON status for uptime monitors</li>
 * <li>bounded daemon thread pool, per-IP concurrent and per-minute caps (429), socket timeouts</li>
 * <li>the active pack is swapped in place ({@link #activate}); the socket never rebinds</li>
 * </ul>
 */
public final class PackHttpServer {
    /** What is served. */
    public record ActivePack(String sha1, Path file, long size, long builtAt) { }

    /**
     * @param maxDownloadSeconds hard cap of one response (the JDK server closes a download that takes longer; 63 MB at 100 KB/s is 10 min)
     * @param minBytesPerSecond  a client that averages less than this after 30 s is cut off so it cannot hold a worker thread for the whole cap
     */
    public record Settings(String bindHost, int port, int threads, int timeoutSeconds, int maxConcurrentPerIp, int maxRequestsPerMinute, boolean trustProxyHeaders,
                           int maxDownloadSeconds, int minBytesPerSecond) {
        public Settings(String bindHost, int port, int threads, int timeoutSeconds, int maxConcurrentPerIp, int maxRequestsPerMinute, boolean trustProxyHeaders) {
            this(bindHost, port, threads, timeoutSeconds, maxConcurrentPerIp, maxRequestsPerMinute, trustProxyHeaders, 3600, 4096);
        }
    }

    private static final int CHUNK = 64 * 1024;
    private final Settings cfg;
    private final AtomicReference<ActivePack> active = new AtomicReference<>();
    private final Map<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();
    private final Map<String, long[]> perMinute = new ConcurrentHashMap<>();   // ip -> {windowStartMillis, count}
    private final AtomicLong served = new AtomicLong(), rejected = new AtomicLong();
    private HttpServer server;
    private ThreadPoolExecutor pool;

    public PackHttpServer(Settings cfg) { this.cfg = cfg; }

    public void start() throws IOException {
        // sun.net.httpserver reads these when the server is created: a stalled or slowloris client is cut off
        System.setProperty("sun.net.httpserver.maxReqTime", String.valueOf(cfg.timeoutSeconds()));
        System.setProperty("sun.net.httpserver.maxRspTime", String.valueOf(Math.max(cfg.timeoutSeconds(), cfg.maxDownloadSeconds())));   // JVM-wide, read once when the JDK server class initialises
        System.setProperty("sun.net.httpserver.idleInterval", String.valueOf(cfg.timeoutSeconds()));
        pool = new ThreadPoolExecutor(cfg.threads(), cfg.threads(), 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(256), r -> {
            Thread t = new Thread(r, "packcombiner-http");
            t.setDaemon(true);
            return t;
        }, (r, ex) -> rejected.incrementAndGet());   // a full queue drops the connection (the idle timeout closes it) instead of throwing into the dispatcher
        pool.allowCoreThreadTimeOut(true);
        server = HttpServer.create(new InetSocketAddress(cfg.bindHost(), cfg.port()), 64);
        server.setExecutor(pool);
        server.createContext("/", this::handle);
        server.start();
    }

    public void stop() {
        if (server != null) { server.stop(0); server = null; }
        if (pool != null) { pool.shutdownNow(); pool = null; }
        inFlight.clear();
        perMinute.clear();
    }

    public boolean running() { return server != null; }
    public int port() { return server == null ? cfg.port() : server.getAddress().getPort(); }
    public void activate(ActivePack pack) { active.set(pack); }
    public ActivePack active() { return active.get(); }
    public long served() { return served.get(); }
    public long rejected() { return rejected.get(); }

    private String ip(HttpExchange ex) {
        if (cfg.trustProxyHeaders()) {
            String f = ex.getRequestHeaders().getFirst("X-Forwarded-For");
            if (f != null && !f.isBlank()) return f.split(",")[0].trim();
        }
        return ex.getRemoteAddress().getAddress().getHostAddress();
    }

    private boolean allowed(String ip) {
        long now = System.currentTimeMillis();
        if (perMinute.size() > 10_000) perMinute.entrySet().removeIf(e -> now - e.getValue()[0] > 60_000);
        long[] w = perMinute.compute(ip, (k, v) -> {
            if (v == null || now - v[0] > 60_000) return new long[]{now, 1};
            v[1]++;
            return v;
        });
        return cfg.maxRequestsPerMinute() <= 0 || w[1] <= cfg.maxRequestsPerMinute();
    }

    private void handle(HttpExchange ex) throws IOException {
        String ip = ip(ex);
        AtomicInteger n = inFlight.computeIfAbsent(ip, k -> new AtomicInteger());
        try {
            if (n.incrementAndGet() > cfg.maxConcurrentPerIp() || !allowed(ip)) { rejected.incrementAndGet(); ex.getResponseHeaders().set("Retry-After", "2"); reply(ex, 429, "too many requests"); return; }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (path.equals("/health")) {
                if (!method.equals("GET") && !method.equals("HEAD")) { reply(ex, 405, "method not allowed"); return; }
                ActivePack a = active.get();
                String json = "{\"status\":\"" + (a == null ? "no-pack" : "ok") + "\",\"sha1\":\"" + (a == null ? "" : a.sha1()) + "\",\"size\":" + (a == null ? 0 : a.size()) + ",\"served\":" + served.get() + "}";
                byte[] b = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.getResponseHeaders().set("Cache-Control", "no-store");
                if (method.equals("HEAD")) { ex.getResponseHeaders().set("Content-Length", String.valueOf(b.length)); ex.sendResponseHeaders(200, -1); return; }
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
                return;
            }
            if (!path.startsWith("/pack/") || !path.endsWith(".zip")) { reply(ex, 404, "not found"); return; }
            if (!method.equals("GET") && !method.equals("HEAD")) { ex.getResponseHeaders().set("Allow", "GET, HEAD"); reply(ex, 405, "method not allowed"); return; }
            ActivePack a = active.get();
            String hash = path.substring("/pack/".length(), path.length() - ".zip".length());
            if (a == null || !a.sha1().equals(hash) || !Files.isRegularFile(a.file())) { reply(ex, 404, "unknown or stale pack hash"); return; }
            String etag = "\"" + a.sha1() + "\"";
            ex.getResponseHeaders().set("ETag", etag);
            ex.getResponseHeaders().set("Content-Type", "application/zip");
            ex.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
            ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            if (etag.equals(ex.getRequestHeaders().getFirst("If-None-Match"))) { ex.sendResponseHeaders(304, -1); return; }
            long size = a.size();
            HttpRange.Span span = HttpRange.ifRangeMatches(ex.getRequestHeaders().getFirst("If-Range"), etag) ? HttpRange.parse(ex.getRequestHeaders().getFirst("Range"), size) : null;
            if (span == HttpRange.UNSATISFIABLE) { ex.getResponseHeaders().set("Content-Range", "bytes */" + size); ex.sendResponseHeaders(416, -1); return; }
            if (method.equals("HEAD")) { ex.getResponseHeaders().set("Content-Length", String.valueOf(span == null ? size : span.length())); ex.sendResponseHeaders(span == null ? 200 : 206, -1); return; }
            long from = span == null ? 0 : span.start(), count = span == null ? size : span.length();
            // the file is opened BEFORE any header goes out: a build that was cleaned up under us is a clean 404, never a half answer
            java.nio.channels.FileChannel ch;
            try { ch = java.nio.channels.FileChannel.open(a.file(), java.nio.file.StandardOpenOption.READ); }
            catch (java.nio.file.NoSuchFileException gone) { ex.getResponseHeaders().remove("ETag"); ex.getResponseHeaders().remove("Accept-Ranges"); reply(ex, 404, "pack file is gone"); return; }
            try (ch) {
                if (span != null) ex.getResponseHeaders().set("Content-Range", "bytes " + span.start() + "-" + span.end() + "/" + size);
                ex.sendResponseHeaders(span == null ? 200 : 206, count);
                // streamed from disk in 64 KB chunks: never the whole file in memory; the channel and the response body are closed on every exit path
                try (OutputStream os = ex.getResponseBody()) {
                    ch.position(from);
                    java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(CHUNK);
                    long sent = 0, t0 = System.nanoTime();
                    while (sent < count) {
                        buf.clear();
                        buf.limit((int) Math.min(CHUNK, count - sent));
                        int r = ch.read(buf);
                        if (r <= 0) throw new IOException("the pack file ended early (it was replaced while being served?)");
                        os.write(buf.array(), 0, r);
                        sent += r;
                        long secs = (System.nanoTime() - t0) / 1_000_000_000L;
                        if (secs >= 30 && sent / Math.max(1, secs) < cfg.minBytesPerSecond()) { rejected.incrementAndGet(); throw new IOException("client too slow (" + sent / secs + " B/s)"); }
                    }
                }
            }
            served.incrementAndGet();
        } catch (IOException e) {
            // a client that hung up mid-download is normal
        } finally {
            if (n.decrementAndGet() <= 0) inFlight.remove(ip, n);
            ex.close();
        }
    }

    private void reply(HttpExchange ex, int code, String text) throws IOException {
        byte[] b = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }
}
