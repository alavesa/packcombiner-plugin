package fi.alavesa.packcombiner.delivery;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/**
 * The pipeline half of PackCombiner: sits in each player's connection and drops the resource-pack packets the OTHER
 * plugins send, so the player ends up with the one combined pack instead of N competing ones (Minecraft runs a single
 * copy of a core shader, so N packs means N-1 broken HUDs).
 * <p>
 * Works on the outgoing packet objects before they are encoded: {@code ClientboundResourcePackPushPacket} (id, url, hash)
 * and {@code ClientboundResourcePackPopPacket} (optional id). Found by class name and record accessors through
 * reflection; the server and client jars are unobfuscated since 26.1, so the names are stable.
 */
public final class PushFilter extends ChannelDuplexHandler {
    private static final String NAME = "packcombiner_push_filter";
    static String PUSH = "net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket";
    static String POP = "net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket";

    private final UUID ownId;
    private final Predicate<String[]> allow;               // {uuid, url} -> let this push through?
    private final BiConsumer<UUID, String> onSuppressed;   // (pack id, url) of a dropped push

    private PushFilter(UUID ownId, Predicate<String[]> allow, BiConsumer<UUID, String> onSuppressed) {
        this.ownId = ownId; this.allow = allow; this.onSuppressed = onSuppressed;
    }

    /** For tests: a filter that is not part of a live connection. */
    static PushFilter forTest(UUID ownId, Predicate<String[]> allow, BiConsumer<UUID, String> onSuppressed) { return new PushFilter(ownId, allow, onSuppressed); }

    /** Is the packet class available on this server? Checked once at startup so a mismatch is reported, not silent. */
    public static String check() {
        try { Class.forName(PUSH); Class.forName(POP); return null; }
        catch (Throwable t) { return "resource-pack packet classes not found (" + t + ")"; }
    }

    /** Install in the player's connection; returns null on success, else why not. */
    public static String install(Player p, UUID ownId, Predicate<String[]> allow, BiConsumer<UUID, String> onSuppressed) {
        try {
            Channel ch = channel(p);
            if (ch == null) return "no channel";
            if (ch.pipeline().get(NAME) != null) ch.pipeline().remove(NAME);
            PushFilter f = new PushFilter(ownId, allow, onSuppressed);
            // outbound events travel tail -> head: in front of the encoder, behind the connection, we see the Packet objects
            // anywhere behind the encoder the filter would only see bytes and silently do nothing, so no fallback position
            if (ch.pipeline().get("packet_handler") == null) return "the connection has no packet_handler (pipeline: " + ch.pipeline().names() + ")";
            ch.pipeline().addBefore("packet_handler", NAME, f);
            return null;
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    /** The handler names of the player's connection pipeline, head to tail (diagnostics: /packcombiner verify and debug logging). */
    public static String pipelineNames(Player p) {
        try { Channel ch = channel(p); return ch == null ? "(no channel)" : String.valueOf(ch.pipeline().names()); }
        catch (Throwable t) { return "(" + t + ")"; }
    }

    public static void uninstall(Player p) {
        try { Channel ch = channel(p); if (ch != null && ch.pipeline().get(NAME) != null) ch.pipeline().remove(NAME); } catch (Throwable ignored) { }
    }

    /** ServerPlayer.connection (ServerGamePacketListenerImpl) -> its Connection -> channel, matched by field type, not name. */
    private static Channel channel(Player p) throws Exception {
        Object handle = p.getClass().getMethod("getHandle").invoke(p);
        Object listener = fieldOfType(handle, "net.minecraft.server.network.ServerCommonPacketListenerImpl");
        Object connection = fieldOfType(listener, "net.minecraft.network.Connection");
        for (Class<?> c = connection.getClass(); c != null; c = c.getSuperclass())
            for (Field f : c.getDeclaredFields()) if (Channel.class.isAssignableFrom(f.getType())) { f.setAccessible(true); return (Channel) f.get(connection); }
        return null;
    }

    private static Object fieldOfType(Object o, String typeName) throws Exception {
        Class<?> want = Class.forName(typeName);
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass())
            for (Field f : c.getDeclaredFields()) if (want.isAssignableFrom(f.getType())) { f.setAccessible(true); Object v = f.get(o); if (v != null) return v; }
        throw new NoSuchFieldException(typeName + " in " + o.getClass().getName());
    }

    /** Debug aid: every distinct outbound message class seen, logged once (set from the plugin when logging.debug is on). */
    public static volatile java.util.function.Consumer<String> probe;
    private static final java.util.Set<String> SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static String BUNDLE = "net.minecraft.network.protocol.game.ClientboundBundlePacket";

    @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        String type = msg.getClass().getName();
        java.util.function.Consumer<String> pr = probe;
        if (pr != null && SEEN.add(type)) pr.accept("outbound " + type);
        if (type.equals(BUNDLE)) {
            // Paper's Player#sendResourcePacks sends the pack packets INSIDE a bundle (sendBundle); the unbundler that splits it
            // sits behind this handler, so the bundle has to be opened here and only the other plugins' pack packets dropped
            Object inner = msg.getClass().getMethod("subPackets").invoke(msg);
            java.util.List<Object> kept = new java.util.ArrayList<>();
            boolean changed = false;
            for (Object sub : (Iterable<?>) inner) {
                if (drop(sub)) changed = true; else kept.add(sub);
            }
            if (changed) {
                if (kept.isEmpty()) { promise.setSuccess(); return; }
                msg = msg.getClass().getConstructor(Iterable.class).newInstance(kept);
            }
        } else if (drop(msg)) {
            promise.setSuccess();   // the sender thinks it went out
            return;
        }
        super.write(ctx, msg, promise);
    }

    /** Should this packet be held back? Counts and reports every push it drops. */
    private boolean drop(Object packet) throws Exception {
        String type = packet.getClass().getName();
        if (type.equals(PUSH)) {
            UUID id = (UUID) call(packet, "id");
            String url = String.valueOf(call(packet, "url"));
            if (!id.equals(ownId) && !allow.test(new String[]{id.toString(), url})) { onSuppressed.accept(id, url); return true; }
        } else if (type.equals(POP)) {
            Object id = call(packet, "id");
            UUID popped = id instanceof Optional<?> o ? (UUID) o.orElse(null) : (UUID) id;
            // "remove every pack" would take the combined pack with it; removing another plugin's pack id is moot
            if (popped == null || !popped.equals(ownId)) return true;
        }
        return false;
    }

    private static Object call(Object o, String method) throws Exception {
        Method m = o.getClass().getMethod(method);
        return m.invoke(o);
    }
}
