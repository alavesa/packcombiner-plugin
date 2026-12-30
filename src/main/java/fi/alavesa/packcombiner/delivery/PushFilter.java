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
    private static final String PUSH = "net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket";
    private static final String POP = "net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket";

    private final UUID ownId;
    private final Predicate<String[]> allow;               // {uuid, url} -> let this push through?
    private final BiConsumer<UUID, String> onSuppressed;   // (pack id, url) of a dropped push

    private PushFilter(UUID ownId, Predicate<String[]> allow, BiConsumer<UUID, String> onSuppressed) {
        this.ownId = ownId; this.allow = allow; this.onSuppressed = onSuppressed;
    }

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

    @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        String type = msg.getClass().getName();
        if (type.equals(PUSH)) {
            UUID id = (UUID) call(msg, "id");
            String url = String.valueOf(call(msg, "url"));
            if (!id.equals(ownId) && !allow.test(new String[]{id.toString(), url})) {
                onSuppressed.accept(id, url);
                promise.setSuccess();   // the sender thinks it went out
                return;
            }
        } else if (type.equals(POP)) {
            Object id = call(msg, "id");
            UUID popped = id instanceof Optional<?> o ? (UUID) o.orElse(null) : (UUID) id;
            // "remove every pack" would take the combined pack with it; removing another plugin's pack id is moot
            if (popped == null || !popped.equals(ownId)) { promise.setSuccess(); return; }
        }
        super.write(ctx, msg, promise);
    }

    private static Object call(Object o, String method) throws Exception {
        Method m = o.getClass().getMethod(method);
        return m.invoke(o);
    }
}
