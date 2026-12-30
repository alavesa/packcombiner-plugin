package fi.alavesa.packcombiner.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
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

    public record Settings(String bindHost, int port, int threads, int timeoutSeconds, int maxConcurrentPerIp, int maxRequestsPerMinute, boolean trustProxyHeaders) { }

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
        System.setProperty("sun.net.httpserver.maxRspTime", String.valueOf(Math.max(cfg.timeoutSeconds(), 120)));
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
            if (n.incrementAndGet() > cfg.maxConcurrentPerIp() || !allowed(ip)) { rejected.incrementAndGet(); reply(ex, 429, "too many requests"); return; }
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
            if (etag.equals(ex.getRequestHeaders().getFirst("If-None-Match"))) { ex.sendResponseHeaders(304, -1); return; }
            if (method.equals("HEAD")) { ex.getResponseHeaders().set("Content-Length", String.valueOf(a.size())); ex.sendResponseHeaders(200, -1); return; }
            ex.sendResponseHeaders(200, a.size());
            try (InputStream in = Files.newInputStream(a.file()); OutputStream os = ex.getResponseBody()) {
                byte[] buf = new byte[CHUNK];
                for (int r; (r = in.read(buf)) > 0; ) os.write(buf, 0, r);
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
