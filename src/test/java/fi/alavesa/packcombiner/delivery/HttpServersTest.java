package fi.alavesa.packcombiner.delivery;

import fi.alavesa.packcombiner.http.HttpRange;
import fi.alavesa.packcombiner.http.PackHttpServer;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** The two ways the pack is served - the dedicated server and the handler on the game port - answer ranges, HEAD, ETag and survive aborted and slow clients. */
class HttpServersTest {
    static byte[] data;
    static String sha1;
    static Path file;
    static EventLoopGroup group;
    static Channel listening;
    static PackHttpServer dedicated;
    static int samePort;

    @BeforeAll static void start(@TempDir Path dir) throws Exception {
        data = new byte[3 * 1024 * 1024 + 17];
        new Random(42).nextBytes(data);
        sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(data));
        file = Files.createTempFile("pack", ".zip");
        Files.write(file, data);
        dedicated = new PackHttpServer(new PackHttpServer.Settings("127.0.0.1", 0, 4, 10, 40, 0, false));
        dedicated.start();
        dedicated.activate(new PackHttpServer.ActivePack(sha1, file, data.length, 1L));
        // a stand-in for the Minecraft listener: anything that is not HTTP for the pack reaches this handler and is answered "MC"
        group = new NioEventLoopGroup(2);
        SamePortHttp same = new SamePortHttp(null, "packcombiner", path -> path.contains(sha1) ? file.toFile() : null);
        listening = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class).childHandler(new ChannelInitializer<SocketChannel>() {
            @Override protected void initChannel(SocketChannel ch) {
                ch.pipeline().addLast("game", new ChannelInboundHandlerAdapter() {
                    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ((ByteBuf) msg).release();
                        ctx.writeAndFlush(Unpooled.copiedBuffer("MC", StandardCharsets.US_ASCII)).addListener(x -> ctx.close());
                    }
                });
            }
        }).bind("127.0.0.1", 0).sync().channel();
        same.hook(listening);
        samePort = ((InetSocketAddress) listening.localAddress()).getPort();
    }

    @AfterAll static void stop() throws Exception {
        dedicated.stop();
        listening.close().sync();
        group.shutdownGracefully().sync();
        Files.deleteIfExists(file);
    }

    record Reply(int status, java.util.Map<String, List<String>> headers, byte[] body) {
        String header(String name) { for (var e : headers.entrySet()) if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue().get(0); return null; }
    }

    static Reply get(String url, String method, String... headers) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod(method);
        c.setReadTimeout(20000);
        for (int i = 0; i + 1 < headers.length; i += 2) c.setRequestProperty(headers[i], headers[i + 1]);
        int status = c.getResponseCode();
        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
        byte[] body = in == null ? new byte[0] : in.readAllBytes();
        if (in != null) in.close();
        return new Reply(status, c.getHeaderFields(), body);
    }

    static String dedicatedUrl() { return "http://127.0.0.1:" + dedicated.port() + "/pack/" + sha1 + ".zip"; }
    static String samePortUrl() { return "http://127.0.0.1:" + samePort + "/packcombiner/" + sha1 + ".zip"; }

    static byte[] slice(long from, long to) { return java.util.Arrays.copyOfRange(data, (int) from, (int) to + 1); }

    // ------------------------------------------------------------------ the range parser

    @Test void rangeParserTable() {
        assertNull(HttpRange.parse(null, 100));
        assertNull(HttpRange.parse("items=0-5", 100));
        assertNull(HttpRange.parse("bytes=0-5,10-20", 100), "several ranges: the whole file is served");
        assertNull(HttpRange.parse("bytes=abc-def", 100));
        assertNull(HttpRange.parse("bytes=9-3", 100), "syntactically invalid is ignored");
        assertEquals(new HttpRange.Span(0, 9), HttpRange.parse("bytes=0-9", 100));
        assertEquals(new HttpRange.Span(90, 99), HttpRange.parse("bytes=90-", 100));
        assertEquals(new HttpRange.Span(90, 99), HttpRange.parse("bytes=90-5000", 100), "an end past the file is clamped");
        assertEquals(new HttpRange.Span(95, 99), HttpRange.parse("bytes=-5", 100));
        assertEquals(new HttpRange.Span(0, 99), HttpRange.parse("bytes=-500", 100));
        assertSame(HttpRange.UNSATISFIABLE, HttpRange.parse("bytes=100-", 100));
        assertSame(HttpRange.UNSATISFIABLE, HttpRange.parse("bytes=-0", 100));
        assertNull(HttpRange.parse("bytes=0-5", 0));
        assertEquals(10, HttpRange.parse("bytes=5-14", 100).length());
        assertTrue(HttpRange.ifRangeMatches(null, "\"a\""));
        assertTrue(HttpRange.ifRangeMatches("\"a\"", "\"a\""));
        assertFalse(HttpRange.ifRangeMatches("\"b\"", "\"a\""));
    }

    // ------------------------------------------------------------------ both servers, same expectations

    void contract(String url) throws Exception {
        Reply full = get(url, "GET");
        assertEquals(200, full.status());
        assertArrayEquals(data, full.body(), "the download is byte for byte the file (sha1 " + sha1 + ")");
        assertEquals(String.valueOf(data.length), full.header("Content-Length"));
        assertEquals("bytes", full.header("Accept-Ranges"));
        assertEquals("\"" + sha1 + "\"", full.header("ETag"));

        Reply head = get(url, "HEAD");
        assertEquals(200, head.status());
        assertEquals(String.valueOf(data.length), head.header("Content-Length"));
        assertEquals(0, head.body().length);

        Reply part = get(url, "GET", "Range", "bytes=1000-1999");
        assertEquals(206, part.status());
        assertArrayEquals(slice(1000, 1999), part.body());
        assertEquals("bytes 1000-1999/" + data.length, part.header("Content-Range"));
        assertEquals("1000", part.header("Content-Length"));

        Reply resume = get(url, "GET", "Range", "bytes=" + (data.length - 5000) + "-");
        assertEquals(206, resume.status());
        assertArrayEquals(slice(data.length - 5000, data.length - 1), resume.body());

        Reply suffix = get(url, "GET", "Range", "bytes=-321");
        assertEquals(206, suffix.status());
        assertArrayEquals(slice(data.length - 321, data.length - 1), suffix.body());

        Reply bad = get(url, "GET", "Range", "bytes=" + data.length + "-");
        assertEquals(416, bad.status());
        assertEquals("bytes */" + data.length, bad.header("Content-Range"));

        Reply ignored = get(url, "GET", "Range", "bytes=0-5,10-20");
        assertEquals(200, ignored.status());
        assertEquals(data.length, ignored.body().length);

        Reply ifRange = get(url, "GET", "Range", "bytes=0-9", "If-Range", "\"some-other-etag\"");
        assertEquals(200, ifRange.status(), "a stale If-Range gets the whole file");
        assertEquals(data.length, ifRange.body().length);
        Reply ifRangeOk = get(url, "GET", "Range", "bytes=0-9", "If-Range", "\"" + sha1 + "\"");
        assertEquals(206, ifRangeOk.status());

        Reply cached = get(url, "GET", "If-None-Match", "\"" + sha1 + "\"");
        assertEquals(304, cached.status());
        assertEquals(0, cached.body().length);

        Reply headRange = get(url, "HEAD", "Range", "bytes=0-99");
        assertEquals(206, headRange.status());
        assertEquals("100", headRange.header("Content-Length"));
    }

    @Test void dedicatedServerContract() throws Exception {
        contract(dedicatedUrl());
        assertEquals(404, get("http://127.0.0.1:" + dedicated.port() + "/pack/" + "0".repeat(40) + ".zip", "GET").status(), "a stale hash is a 404");
        assertEquals(405, get(dedicatedUrl(), "DELETE").status());
        assertEquals(200, get("http://127.0.0.1:" + dedicated.port() + "/health", "GET").status());
    }

    @Test void samePortContract() throws Exception {
        contract(samePortUrl());
        assertEquals(404, get("http://127.0.0.1:" + samePort + "/packcombiner/" + "0".repeat(40) + ".zip", "GET").status(), "a stale hash is a 404");
    }

    @Test void samePortHandsNonPackTrafficOnToTheGame() throws Exception {
        // a Minecraft client (anything that is not an HTTP GET/HEAD) reaches the game handler untouched
        try (Socket s = new Socket("127.0.0.1", samePort)) {
            s.getOutputStream().write(new byte[]{0x10, 0x00, (byte) 0xfb, 0x05, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't', 0x63, (byte) 0xdd, 0x02});
            s.getOutputStream().flush();
            s.setSoTimeout(5000);
            assertEquals("MC", new String(s.getInputStream().readNBytes(2), StandardCharsets.US_ASCII));
        }
        // an HTTP request for somebody else's path (another plugin's same-port handler) is passed on as well
        try (Socket s = new Socket("127.0.0.1", samePort)) {
            s.getOutputStream().write("GET /cctv/abc.zip HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            s.setSoTimeout(5000);
            assertEquals("MC", new String(s.getInputStream().readNBytes(2), StandardCharsets.US_ASCII));
        }
    }

    // ------------------------------------------------------------------ hostile clients

    void abortThenStillServing(String host, int port, String path) throws Exception {
        for (int i = 0; i < 10; i++) {
            try (Socket s = new Socket(host, port)) {
                s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                s.setSoTimeout(5000);
                byte[] first = new byte[2048];
                assertTrue(s.getInputStream().read(first) > 0);
            }   // closed with ~3 MB still to send
        }
        Thread.sleep(300);
        Reply again = get("http://" + host + ":" + port + path, "GET");
        assertEquals(200, again.status());
        assertArrayEquals(data, again.body());
    }

    @Test void abortedDownloadsOnTheDedicatedServerDoNotLeakOrBlock() throws Exception { abortThenStillServing("127.0.0.1", dedicated.port(), "/pack/" + sha1 + ".zip"); }

    @Test void abortedDownloadsOnTheGamePortDoNotLeakOrBlock() throws Exception { abortThenStillServing("127.0.0.1", samePort, "/packcombiner/" + sha1 + ".zip"); }

    void parallel(String url) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<Future<byte[]>> all = new ArrayList<>();
            for (int i = 0; i < 20; i++) all.add(pool.submit(() -> get(url, "GET").body()));
            for (Future<byte[]> f : all) assertArrayEquals(data, f.get(60, java.util.concurrent.TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
    }

    @Test void twentyParallelDownloadsOnTheDedicatedServer() throws Exception { parallel(dedicatedUrl()); }

    @Test void twentyParallelDownloadsOnTheGamePort() throws Exception { parallel(samePortUrl()); }

    void slowReader(String host, int port, String path) throws Exception {
        // reads in small pieces with pauses (a modem-speed client): the server neither buffers the file nor gives up
        try (Socket s = new Socket(host, port)) {
            s.setReceiveBufferSize(4096);
            s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            s.setSoTimeout(20000);
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] buf = new byte[32 * 1024];
            int n, rounds = 0;
            long until = System.nanoTime() + 2_000_000_000L;
            while ((n = s.getInputStream().read(buf)) > 0) {
                all.write(buf, 0, n);
                if (System.nanoTime() < until && ++rounds % 3 == 0) Thread.sleep(50);   // slow for the first seconds, then at speed
            }
            byte[] bytes = all.toByteArray();
            int body = new String(bytes, 0, Math.min(bytes.length, 400), StandardCharsets.ISO_8859_1).indexOf("\r\n\r\n") + 4;
            assertEquals(data.length, bytes.length - body);
            assertArrayEquals(data, java.util.Arrays.copyOfRange(bytes, body, bytes.length));
        }
    }

    @Test void aSlowReaderStillGetsTheWholePackFromTheDedicatedServer() throws Exception { slowReader("127.0.0.1", dedicated.port(), "/pack/" + sha1 + ".zip"); }

    @Test void aSlowReaderStillGetsTheWholePackFromTheGamePort() throws Exception { slowReader("127.0.0.1", samePort, "/packcombiner/" + sha1 + ".zip"); }

    @Test void theFileSwappedDuringADownloadDoesNotBreakTheRunningTransfer(@TempDir Path dir) throws Exception {
        // a rebuild promotes a new pack and deletes old builds: a transfer that already opened its file keeps reading it
        Path own = dir.resolve("old.zip");
        Files.write(own, data);
        PackHttpServer s = new PackHttpServer(new PackHttpServer.Settings("127.0.0.1", 0, 2, 10, 5, 0, false));
        s.start();
        try {
            s.activate(new PackHttpServer.ActivePack(sha1, own, data.length, 1));
            try (Socket c = new Socket("127.0.0.1", s.port())) {
                c.getOutputStream().write(("GET /pack/" + sha1 + ".zip HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                c.getOutputStream().flush();
                c.setSoTimeout(10000);
                byte[] first = new byte[4096];
                assertTrue(c.getInputStream().read(first) > 0);
                Files.delete(own);   // the build was cleaned up under the running download
                ByteArrayOutputStream rest = new ByteArrayOutputStream();
                c.getInputStream().transferTo(rest);
                assertTrue(rest.size() > data.length / 2, "the running transfer kept going: " + rest.size());
            }
            assertEquals(404, get("http://127.0.0.1:" + s.port() + "/pack/" + sha1 + ".zip", "GET").status(), "a new request for a file that is gone is a 404, not a half answer");
        } finally { s.stop(); }
    }

    @SuppressWarnings("unused") static File unusedFile() { return null; }
}
