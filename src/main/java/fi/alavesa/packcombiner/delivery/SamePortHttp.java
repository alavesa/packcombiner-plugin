package fi.alavesa.packcombiner.delivery;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.util.concurrent.ScheduledFuture;
import fi.alavesa.packcombiner.http.HttpRange;
import org.bukkit.Server;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Serves the pack zip on the Minecraft port itself (the only NMS-touching code, kept here): the game server's
 * listening socket is a netty channel; a handler at the front of every accepted connection reads the first bytes -
 * a Minecraft handshake starts with a packet length, an HTTP download with {@code GET } or {@code HEAD }. Downloads
 * get the zip streamed back and never reach the game's handlers; everything else passes through untouched. Found by
 * reflection on {@code MinecraftServer.getConnection().channels} (field matched by its generic type), so it survives
 * mapping changes. Several plugins can do this on one port: a request whose path is not under /&lt;pathMarker&gt;/ is
 * passed on unchanged to the next handler (the same class in SuperbVehicles and Lighting does the same). Does not work behind a Velocity/Bungee proxy (they forward only the game protocol).
 */
public final class SamePortHttp {
    private static final String PARENT = "packcombiner_http_accept", CHILD = "packcombiner_http";
    private static final int CHUNK = 64 * 1024;
    /** A request that never completes its headers, or a download whose client stops reading, is cut off after this. */
    private static final int REQUEST_TIMEOUT_SECONDS = 60, WRITE_STALL_SECONDS = 120;
    private final Server server;
    private final String pathMarker;
    private final Function<String, File> files;   // request path -> file to serve (null = 404)
    private final List<Channel> parents = new ArrayList<>();
    private volatile long served;

    public SamePortHttp(Server server, String pathMarker, Function<String, File> files) { this.server = server; this.pathMarker = pathMarker; this.files = files; }

    /** Hook the listening channel(s). Returns null on success, else why not. */
    @SuppressWarnings("unchecked")
    public String install() {
        try {
            Object mc = server.getClass().getMethod("getServer").invoke(server);
            Object conn = mc.getClass().getMethod("getConnection").invoke(mc);
            if (conn == null) return "the server has no network listener yet";
            Field f = null;
            for (Class<?> c = conn.getClass(); c != null && f == null; c = c.getSuperclass())
                for (Field x : c.getDeclaredFields()) if (List.class.isAssignableFrom(x.getType()) && x.getGenericType().getTypeName().contains("ChannelFuture")) { f = x; break; }
            if (f == null) return "ServerConnectionListener has no channel list (server version not supported)";
            f.setAccessible(true);
            List<ChannelFuture> list = (List<ChannelFuture>) f.get(conn);
            int n = 0;
            synchronized (list) {
                for (ChannelFuture cf : list) {
                    Channel ch = cf.channel();
                    if (ch == null || !ch.isOpen()) continue;
                    hook(ch);
                    n++;
                }
            }
            return n == 0 ? "no open listening channel found" : null;
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    /** Put the sniffer in front of every connection a listening channel accepts (install() does this for the game's own listeners). */
    void hook(Channel listening) {
        if (listening.pipeline().get(PARENT) == null) listening.pipeline().addFirst(PARENT, new Acceptor());
        parents.add(listening);
    }

    public void uninstall() {
        for (Channel ch : parents) try { if (ch.pipeline().get(PARENT) != null) ch.pipeline().remove(PARENT); } catch (Throwable ignored) { }
        parents.clear();
    }

    public long served() { return served; }

    @ChannelHandler.Sharable
    private final class Acceptor extends ChannelInboundHandlerAdapter {
        @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof Channel child) {
                try { if (child.pipeline().get(CHILD) == null) child.pipeline().addFirst(CHILD, new Sniffer()); } catch (Throwable ignored) { }
            }
            ctx.fireChannelRead(msg);
        }
    }

    private final class Sniffer extends ChannelInboundHandlerAdapter {
        private ByteBuf head;
        private boolean http, answered;
        private ScheduledFuture<?> requestTimer;

        @Override public void handlerAdded(ChannelHandlerContext ctx) {
            // a connection that neither speaks Minecraft nor finishes an HTTP request (a slowloris) is dropped; handlerRemoved cancels this
            requestTimer = ctx.executor().schedule(() -> { if (!answered && ctx.channel().isOpen()) ctx.close(); }, REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf buf)) { ctx.fireChannelRead(msg); return; }
            if (!http) {
                if (head == null && buf.readableBytes() >= 4) {
                    if (!looksLikeHttp(buf)) { ctx.pipeline().remove(this); ctx.fireChannelRead(buf); return; }
                    http = true;
                } else if (head == null) {
                    head = Unpooled.buffer(); head.writeBytes(buf); buf.release();
                    if (head.readableBytes() >= 4) { if (!looksLikeHttp(head)) { ByteBuf h = head; head = null; ctx.pipeline().remove(this); ctx.fireChannelRead(h); return; } http = true; }
                    else return;
                }
            }
            if (head == null) head = Unpooled.buffer();
            if (buf.isReadable()) head.writeBytes(buf);
            buf.release();
            if (answered) return;
            String text = head.toString(StandardCharsets.US_ASCII);
            int end = text.indexOf("\r\n\r\n");
            if (end < 0) { if (head.readableBytes() > 16384) ctx.close(); return; }
            String line = text.substring(0, text.indexOf("\r\n"));
            String[] parts = line.split(" ");
            String method = parts.length > 0 ? parts[0] : "", path = parts.length > 1 ? parts[1] : "";
            if (!path.contains("/" + pathMarker + "/")) {
                // not ours: another plugin's same-port handler (CCTV, Lighting...) may serve it - hand the bytes on
                ByteBuf h = head; head = null;
                ctx.pipeline().remove(this);
                ctx.fireChannelRead(h);
                return;
            }
            answered = true;
            head.release(); head = null;
            if (requestTimer != null) requestTimer.cancel(false);
            ChannelPipeline p = ctx.pipeline();
            for (String name : new ArrayList<>(p.names())) if (!name.equals(CHILD) && p.get(name) != null) try { p.remove(name); } catch (Throwable ignored) { }
            String query = path.indexOf('?') >= 0 ? path.substring(0, path.indexOf('?')) : path;
            File f = query.endsWith(".zip") ? files.apply(query) : null;
            boolean headOnly = method.equals("HEAD");
            if (!query.endsWith(".zip") || f == null || !f.isFile()) { reply(ctx, "404 Not Found", 0, null, 0, null, headOnly, null, null); return; }
            long size = f.length();
            String sha = query.substring(query.lastIndexOf('/') + 1, query.length() - 4);
            String etag = "\"" + sha + "\"";
            String inm = header(text, "If-None-Match"), range = header(text, "Range"), ifRange = header(text, "If-Range");
            if (etag.equals(inm)) { reply(ctx, "304 Not Modified", 0, null, 0, null, true, etag, null); return; }
            HttpRange.Span span = HttpRange.ifRangeMatches(ifRange, etag) ? HttpRange.parse(range, size) : null;
            if (span == HttpRange.UNSATISFIABLE) { reply(ctx, "416 Range Not Satisfiable", 0, null, 0, null, true, etag, "bytes */" + size); return; }
            if (span == null) reply(ctx, "200 OK", size, f, 0, null, headOnly, etag, null);
            else reply(ctx, "206 Partial Content", span.length(), f, span.start(), span, headOnly, etag, "bytes " + span.start() + "-" + span.end() + "/" + size);
        }

        private String header(String request, String name) {
            for (String l : request.split("\r\n")) {
                int c = l.indexOf(':');
                if (c > 0 && l.substring(0, c).trim().equalsIgnoreCase(name)) return l.substring(c + 1).trim();
            }
            return null;
        }

        private boolean looksLikeHttp(ByteBuf b) {
            int i = b.readerIndex();
            return (b.getByte(i) == 'G' && b.getByte(i + 1) == 'E' && b.getByte(i + 2) == 'T' && b.getByte(i + 3) == ' ')
                || (b.getByte(i) == 'H' && b.getByte(i + 1) == 'E' && b.getByte(i + 2) == 'A' && b.getByte(i + 3) == 'D');
        }

        private void reply(ChannelHandlerContext ctx, String status, long length, File body, long offset, HttpRange.Span span, boolean headOnly, String etag, String contentRange) {
            RandomAccessFile raf = null;
            FileChannel fc = null;
            if (body != null && !headOnly && length > 0) {
                // opened before any header is written: a build deleted under us answers 404, never a half response
                try { raf = new RandomAccessFile(body, "r"); fc = raf.getChannel(); fc.position(offset); }
                catch (Exception gone) { if (raf != null) try { raf.close(); } catch (Exception ignored) { } reply(ctx, "404 Not Found", 0, null, 0, null, headOnly, null, null); return; }
            }
            StringBuilder h = new StringBuilder("HTTP/1.1 ").append(status).append("\r\nContent-Type: application/zip\r\nContent-Length: ").append(length)
                .append("\r\nAccept-Ranges: bytes\r\nCache-Control: no-cache\r\nConnection: close\r\n");
            if (etag != null) h.append("ETag: ").append(etag).append("\r\n");
            if (contentRange != null) h.append("Content-Range: ").append(contentRange).append("\r\n");
            h.append("\r\n");
            ChannelFuture hf = ctx.writeAndFlush(Unpooled.copiedBuffer(h.toString(), StandardCharsets.US_ASCII));
            if (raf == null) { hf.addListener(x -> ctx.close()); return; }
            served++;
            final RandomAccessFile file = raf;
            final FileChannel channel = fc;
            long[] remaining = {length};
            // the channel closing for ANY reason (client hung up, timeout, server stop) also closes the file
            ctx.channel().closeFuture().addListener(x -> { try { file.close(); } catch (Exception ignored) { } });
            hf.addListener(x -> { if (x.isSuccess()) writeChunk(ctx, file, channel, remaining); else { closeQuietly(file); ctx.close(); } });
        }

        /** One chunk at a time: the next is read only when the previous was written, so a slow client never makes the server buffer the file. */
        private void writeChunk(ChannelHandlerContext ctx, RandomAccessFile raf, FileChannel fc, long[] remaining) {
            try {
                if (!ctx.channel().isActive()) { closeQuietly(raf); return; }
                if (remaining[0] <= 0) { closeQuietly(raf); ctx.close(); return; }
                ByteBuffer bb = ByteBuffer.allocate((int) Math.min(CHUNK, remaining[0]));
                int n = fc.read(bb);
                if (n <= 0) { closeQuietly(raf); ctx.close(); return; }
                bb.flip();
                remaining[0] -= n;
                ScheduledFuture<?> stall = ctx.executor().schedule(() -> { closeQuietly(raf); ctx.close(); }, WRITE_STALL_SECONDS, TimeUnit.SECONDS);   // the client stopped reading
                ctx.writeAndFlush(Unpooled.wrappedBuffer(bb)).addListener(x -> {
                    stall.cancel(false);
                    if (x.isSuccess()) writeChunk(ctx, raf, fc, remaining); else { closeQuietly(raf); ctx.close(); }
                });
            } catch (Exception e) { closeQuietly(raf); ctx.close(); }
        }

        private void closeQuietly(RandomAccessFile raf) { try { raf.close(); } catch (Exception ignored) { } }

        @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { if (http) ctx.close(); else ctx.fireExceptionCaught(cause); }
        @Override public void handlerRemoved(ChannelHandlerContext ctx) {
            if (requestTimer != null) requestTimer.cancel(false);
            if (head != null) { head.release(); head = null; }
        }
    }
}
