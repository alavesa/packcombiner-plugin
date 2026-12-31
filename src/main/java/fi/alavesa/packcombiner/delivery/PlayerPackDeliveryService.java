package fi.alavesa.packcombiner.delivery;

import fi.alavesa.packcombiner.PackCombinerPlugin;
import fi.alavesa.packcombiner.config.PcConfig;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent;
import net.kyori.adventure.resource.ResourcePackCallback;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.resource.ResourcePackStatus;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;

import java.net.URI;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Gets the combined pack to every player. Per delivery.yml it is pushed while the player is still on the loading screen
 * (AsyncPlayerConnectionConfigureEvent) or right after joining; a new build is pushed to everyone online with replace(true).
 * Also: holds back the other plugins' pack pushes (only while a good pack exists), replays their pack-status events when
 * the combined pack settles, and enforces {@code required} by disconnecting a player whose client could not load it.
 * Per-player state lives in one concurrent map keyed by UUID and is dropped on quit and on disable.
 */
public final class PlayerPackDeliveryService implements Listener {
    private static final Set<Status> FAILED = Set.of(Status.DECLINED, Status.FAILED_DOWNLOAD, Status.INVALID_URL, Status.FAILED_RELOAD, Status.DISCARDED);

    /** What is known about one player's pack. */
    static final class State {
        volatile String sentSha1 = "";
        volatile boolean sentInConfig, holding;
        volatile Status status;
        volatile long sentAt, created = System.currentTimeMillis();
        volatile int attempts;
        final Set<UUID> suppressed = ConcurrentHashMap.newKeySet();
    }

    private final PackCombinerPlugin plugin;
    private final Map<UUID, State> states = new ConcurrentHashMap<>();

    public PlayerPackDeliveryService(PackCombinerPlugin plugin) { this.plugin = plugin; }

    private PcConfig cfg() { return plugin.config(); }
    private State state(UUID id) { return states.computeIfAbsent(id, k -> new State()); }

    public void clear() { states.clear(); recentlyFired.clear(); }

    /** Drop state of players that started the connection but never joined. */
    public void purgeStale() {
        long now = System.currentTimeMillis();
        states.entrySet().removeIf(e -> Bukkit.getPlayer(e.getKey()) == null && now - e.getValue().created > 5 * 60_000);
    }

    public Status statusOf(Player p) { State s = states.get(p.getUniqueId()); return s == null ? null : s.status; }
    public int suppressedCount(Player p) { State s = states.get(p.getUniqueId()); return s == null ? 0 : s.suppressed.size(); }

    /** loaded / pending / failed among the players online. */
    public int[] tally() {
        int loaded = 0, pending = 0, failed = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            Status s = statusOf(p);
            if (s == Status.SUCCESSFULLY_LOADED) loaded++; else if (s != null && FAILED.contains(s)) failed++; else pending++;
        }
        return new int[]{loaded, pending, failed};
    }

    // ------------------------------------------------------------------ configuration phase

    @EventHandler
    public void onConfigure(AsyncPlayerConnectionConfigureEvent e) {
        if (!cfg().sendPhase().equals("CONFIGURATION") || !plugin.handlingDelivery()) return;
        PlayerConfigurationConnection conn = e.getConnection();
        UUID id = conn.getProfile().getId();
        PackCombinerPlugin.Built b = plugin.built();
        URI uri = id == null || b == null ? null : plugin.urlFor(conn.getVirtualHost(), b.sha1());
        if (uri == null) return;
        State st = state(id);
        CountDownLatch done = new CountDownLatch(1);
        ResourcePackRequest.Builder req = request(b.sha1(), uri).callback(new ResourcePackCallback() {
            @Override public void packEventReceived(UUID packId, ResourcePackStatus status, net.kyori.adventure.audience.Audience audience) {
                if (!packId.equals(PackCombinerPlugin.PACK_ID)) return;
                Status s = Status.valueOf(status.name());
                st.status = s;
                if (!status.intermediate()) done.countDown();
                Bukkit.getScheduler().runTask(plugin, () -> afterStatus(id, s));
                if (FAILED.contains(s) && cfg().required() && cfg().kickOnFailure() && Bukkit.getPlayer(id) == null && s != Status.DISCARDED) {
                    // still on the loading screen: nobody to check bypass for yet, so the join handler decides
                }
            }
        });
        st.sentSha1 = b.sha1();
        st.sentInConfig = true;
        st.sentAt = System.currentTimeMillis();
        conn.getAudience().sendResourcePacks(req.build());
        int wait = cfg().configWaitSeconds();
        if (wait > 0) {
            try { done.await(wait, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
    }

    // ------------------------------------------------------------------ in game

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoinFirst(PlayerJoinEvent e) {
        State st = state(e.getPlayer().getUniqueId());
        st.suppressed.clear();
        st.holding = false;
        hold(e.getPlayer(), st);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        int delay = cfg().sendPhase().equals("JOIN") ? cfg().joinDelayTicks() : 0;
        Runnable r = () -> {
            if (!p.isOnline() || !plugin.handlingDelivery()) return;
            State st = state(p.getUniqueId());
            PackCombinerPlugin.Built b = plugin.built();
            boolean satisfied = st.sentInConfig && b != null && b.sha1().equals(st.sentSha1) && (st.status == null || st.status == Status.SUCCESSFULLY_LOADED || st.status == Status.ACCEPTED || st.status == Status.DOWNLOADED);
            if (satisfied) { enforce(p, st); return; }   // the loading screen already delivered it
            send(p, false);
        };
        if (delay == 0) r.run(); else Bukkit.getScheduler().runTaskLater(plugin, r, delay);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { states.remove(e.getPlayer().getUniqueId()); }

    @EventHandler
    public void onStatus(PlayerResourcePackStatusEvent e) {
        if (!e.getID().equals(PackCombinerPlugin.PACK_ID)) return;
        Player p = e.getPlayer();
        State st = state(p.getUniqueId());
        st.status = e.getStatus();
        afterStatus(p.getUniqueId(), e.getStatus());
    }

    /** The pack settled (or failed) for a player: replay it for the plugins whose packs were held back, retry, enforce. */
    private void afterStatus(UUID id, Status s) {
        Player p = Bukkit.getPlayer(id);
        State st = states.get(id);
        if (p == null || st == null) return;
        if (s == Status.SUCCESSFULLY_LOADED) st.attempts = 0;
        if (cfg().mirrorStatus()) for (UUID other : new ArrayList<>(st.suppressed)) fire(p, other, s);
        if ((s == Status.FAILED_DOWNLOAD || s == Status.INVALID_URL) && st.attempts < cfg().retryAttempts()) {
            st.attempts++;
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline()) send(p, false); }, cfg().retryDelayTicks());
            return;
        }
        enforce(p, st);
    }

    /** required: true makes Paper only change the prompt; the kick is ours. */
    private void enforce(Player p, State st) {
        Status s = st.status;
        if (!cfg().required() || !cfg().kickOnFailure() || s == null || !FAILED.contains(s)) return;
        if (s == Status.DISCARDED && System.currentTimeMillis() - st.sentAt < 10_000) return;   // our own re-send replaced the old copy
        if (p.hasPermission(cfg().bypassPermission())) return;
        String key = s == Status.DECLINED ? "kick-declined" : "kick-failed";
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (p.isOnline() && st.status == s) p.kick(cfg().msg(key, "status", s.name()));
        }, cfg().kickGraceTicks());
    }

    /**
     * Two things can answer "did my pack load" for a plugin whose own pack was replaced by the combined one:
     * this mirror (the plugin DID push, we held the push back) and the plugin's own hook bridge (it skipped its push because
     * isCombinerHandlingDelivery() was true). They cover different plugins by construction; the recorder below makes sure
     * that where they overlap anyway the same status is not delivered twice within a few seconds.
     */
    private final Map<String, Object[]> recentlyFired = new ConcurrentHashMap<>();

    @EventHandler(priority = EventPriority.MONITOR)
    public void recordOthers(PlayerResourcePackStatusEvent e) {
        if (!e.getID().equals(PackCombinerPlugin.PACK_ID)) recentlyFired.put(e.getPlayer().getUniqueId() + "/" + e.getID(), new Object[]{e.getStatus(), System.currentTimeMillis()});
        if (recentlyFired.size() > 2000) { long now = System.currentTimeMillis(); recentlyFired.values().removeIf(v -> now - (long) v[1] > 10_000); }
    }

    private void fire(Player p, UUID packId, Status s) {
        if (!p.isOnline()) return;
        Object[] last = recentlyFired.get(p.getUniqueId() + "/" + packId);
        if (last != null && last[0] == s && System.currentTimeMillis() - (long) last[1] < 3000) return;   // the plugin's bridge already told it
        Bukkit.getPluginManager().callEvent(new PlayerResourcePackStatusEvent(p, packId, s));
    }

    // ------------------------------------------------------------------ pushing

    private ResourcePackRequest.Builder request(String sha1, URI uri) {
        ResourcePackRequest.Builder req = ResourcePackRequest.resourcePackRequest()
            .packs(ResourcePackInfo.resourcePackInfo(PackCombinerPlugin.PACK_ID, uri, sha1))
            .replace(false)
            .required(cfg().required());
        var prompt = cfg().promptComponent();
        if (prompt != null) req.prompt(prompt);
        return req;
    }

    /** Send (or re-send after a rebuild) the pack. {@code hot}: replace the copy the client has. */
    public boolean send(Player p, boolean hot) {
        PackCombinerPlugin.Built b = plugin.built();
        if (b == null || !plugin.deliveryReady()) return false;
        URI uri = plugin.urlFor(p.getVirtualHost(), b.sha1());
        if (uri == null) return false;
        State st = state(p.getUniqueId());
        st.status = null;
        st.sentSha1 = b.sha1();
        st.sentAt = System.currentTimeMillis();
        // replace(true) also asks the client to drop its other packs; the connection filter turns that into "just replace ours"
        // when it is installed, otherwise it could remove the server's own pack
        ResourcePackRequest.Builder req = request(b.sha1(), uri).replace(hot && st.holding);
        p.sendResourcePacks(req.build());
        return true;
    }

    public int sendAll(boolean hot) {
        int n = 0;
        for (Player p : Bukkit.getOnlinePlayers()) if (send(p, hot)) n++;
        return n;
    }

    // ------------------------------------------------------------------ holding back the other plugins' packs

    private void hold(Player p, State st) {
        if (!cfg().suppressOthers() || !plugin.handlingDelivery()) return;
        java.util.List<String> allow = cfg().allowThrough();
        String why = PushFilter.install(p, PackCombinerPlugin.PACK_ID,
            a -> allow.stream().anyMatch(x -> a[0].equalsIgnoreCase(x) || a[1].contains(x)),
            (id, url) -> {
                st.suppressed.add(id);
                if (plugin.config().debug()) plugin.getLogger().info("held back " + p.getName() + "'s pack " + id + " (" + url + ")");
                Status settled = st.status;
                // our pack is already settled: whoever pushed late gets its answer now
                if (cfg().mirrorStatus() && settled != null && settled != Status.ACCEPTED && settled != Status.DOWNLOADED)
                    Bukkit.getScheduler().runTask(plugin, () -> fire(p, id, settled));
            });
        if (why != null) plugin.getLogger().warning("Could not hold back other packs for " + p.getName() + ": " + why);
        else { st.holding = true; if (plugin.config().debug()) plugin.getLogger().info("holding back other packs for " + p.getName() + ", pipeline " + PushFilter.pipelineNames(p)); }
    }

    public void releaseAll() { for (Player p : Bukkit.getOnlinePlayers()) PushFilter.uninstall(p); }
}
