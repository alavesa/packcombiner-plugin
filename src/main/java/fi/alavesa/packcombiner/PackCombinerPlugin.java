package fi.alavesa.packcombiner;

import com.sun.net.httpserver.HttpServer;
import fi.alavesa.packcombiner.api.PackCombinerService;
import fi.alavesa.packcombiner.command.PackCombinerCommand;
import fi.alavesa.packcombiner.delivery.PushFilter;
import fi.alavesa.packcombiner.delivery.SamePortHttp;
import fi.alavesa.packcombiner.merge.PackMerger;
import fi.alavesa.packcombiner.merge.PackSource;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipFile;

/**
 * PackCombiner: finds the resource packs of the other plugins, merges them into ONE pack (JSON files merged by type,
 * core shaders merged block by block, see {@link PackMerger}) and delivers that single pack to every player. The other
 * plugins' own pack pushes are dropped on the way ({@link PushFilter}), and the "pack loaded" events they wait for
 * are replayed when the combined pack has loaded, so they keep working unchanged.
 */
public final class PackCombinerPlugin extends JavaPlugin implements Listener, PackCombinerService {
    public static final UUID PACK_ID = UUID.nameUUIDFromBytes("fi.alavesa.packcombiner:pack".getBytes(StandardCharsets.UTF_8));

    /** A finished build. */
    public record Built(String sha1, File file, int sources, int files, int merged, int conflicts, List<String> sourceNames, long at) { }

    /** A pack to merge: where it is and who it belongs to. */
    record Spec(String id, File file, int priority) { }

    private volatile Built built;
    private final AtomicBoolean building = new AtomicBoolean();
    private volatile String signature = "", pendingSignature = "";
    private volatile boolean loaded;
    private BukkitTask poll;
    private SamePortHttp samePort;
    private HttpServer http;
    private final Map<String, Spec> registered = new ConcurrentHashMap<>();   // id -> source registered through the service
    private final Map<UUID, PlayerResourcePackStatusEvent.Status> status = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> suppressed = new ConcurrentHashMap<>();             // player -> pack ids of dropped pushes
    private volatile List<String> lastWarnings = List.of(), lastReport = List.of();
    private volatile String delivery = "";

    @Override public void onEnable() {
        saveDefaultConfig();
        String problem = PushFilter.check();
        if (problem != null) getLogger().warning("Other plugins' packs cannot be held back: " + problem + ". Players will get them next to the combined pack.");
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getServicesManager().register(PackCombinerService.class, this, this, org.bukkit.plugin.ServicePriority.Normal);
        new PackCombinerCommand(this).register();
        // plugins write their packs while they enable: wait until the server is up, then watch for changes
        getServer().getScheduler().runTaskLater(this, this::startDelivery, 1L);
        poll = getServer().getScheduler().runTaskTimerAsynchronously(this, this::check, 100L, Math.max(20L, getConfig().getLong("check-seconds", 5) * 20L));
        getLogger().info("PackCombiner " + getPluginMeta().getVersion() + " enabled. The first combined pack is built once the server has started.");
    }

    @Override public void onDisable() {
        if (poll != null) poll.cancel();
        if (samePort != null) { samePort.uninstall(); samePort = null; }
        if (http != null) { http.stop(0); http = null; }
        for (Player p : getServer().getOnlinePlayers()) PushFilter.uninstall(p);
        getServer().getServicesManager().unregisterAll(this);
    }

    // ------------------------------------------------------------------ configuration

    public File plugins() { return getDataFolder().getParentFile(); }
    public File packFile() { return new File(getDataFolder(), "packcombiner-pack.zip"); }
    public File reportFile() { return new File(getDataFolder(), "merge-report.txt"); }
    public Built built() { return built; }
    public String delivery() { return delivery; }
    public List<String> warnings() { return lastWarnings; }
    public List<String> report() { return lastReport; }
    private boolean suppress() { return getConfig().getBoolean("suppress-other-packs", true); }

    public void reload() {
        reloadConfig();
        startDelivery();
        rebuild(true);
    }

    // ------------------------------------------------------------------ pipeline: which packs

    @Override public void registerSource(String pluginId, java.nio.file.Path zipOrDir, int priority) {
        String id = pluginId.toLowerCase(Locale.ROOT);
        registered.put(id, new Spec(id, zipOrDir.toFile(), priority));
    }
    @Override public void unregisterSource(String pluginId) { registered.remove(pluginId.toLowerCase(Locale.ROOT)); }
    @Override public void notifySourceUpdated(String pluginId, boolean pushToOnlinePlayers) { getServer().getScheduler().runTaskAsynchronously(this, () -> rebuild(false)); }
    @Override public ActivePackInfo getActivePackInfo() {
        Built b = built;
        return b == null ? null : new ActivePackInfo("http://localhost:" + getServer().getPort() + "/packcombiner/" + b.sha1() + ".zip", b.sha1(), PACK_ID, b.file().length(), b.at());
    }
    @Override public boolean isCombinerHandlingDelivery() { return built != null && built.sources() > 0 && suppress(); }

    /** Everything that will be merged, in priority order. */
    List<Spec> specs() {
        List<String> order = getConfig().getStringList("priority").stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
        Map<String, Spec> byId = new TreeMap<>();
        List<String> exclude = getConfig().getStringList("exclude");
        if (getConfig().getBoolean("auto-discover", true)) {
            for (Plugin p : getServer().getPluginManager().getPlugins()) {
                if (p == this || !p.getDataFolder().isDirectory()) continue;
                for (File zip : zipsIn(p.getDataFolder(), 2)) {
                    String rel = plugins().toPath().relativize(zip.toPath()).toString().replace(File.separatorChar, '/');
                    if (exclude.stream().anyMatch(rel::contains) || derived(zip.getName()) || !looksLikePack(zip)) continue;
                    String id = p.getName().toLowerCase(Locale.ROOT);
                    if (byId.containsKey(id)) id = id + "/" + zip.getName().replaceFirst("(?i)\\.zip$", "").toLowerCase(Locale.ROOT);
                    byId.put(id, new Spec(id, zip, 1000));
                }
            }
        }
        for (Map<?, ?> m : getConfig().getMapList("sources")) {
            Object path = m.get("path");
            if (path == null) continue;
            File f = new File(String.valueOf(path));
            if (!f.isAbsolute()) f = new File(plugins(), String.valueOf(path));
            String id = m.get("id") == null ? f.getName() : String.valueOf(m.get("id"));
            int prio = m.get("priority") instanceof Number n ? n.intValue() : 500;
            byId.put(id.toLowerCase(Locale.ROOT), new Spec(id.toLowerCase(Locale.ROOT), f, prio));
        }
        byId.putAll(registered);
        List<Spec> out = new ArrayList<>();
        for (Spec s : byId.values()) {
            int i = order.indexOf(s.id());
            if (i < 0) i = order.indexOf(s.id().contains("/") ? s.id().substring(0, s.id().indexOf('/')) : s.id());
            out.add(new Spec(s.id(), s.file(), i >= 0 ? i : s.priority()));
        }
        out.sort(Comparator.comparingInt(Spec::priority).thenComparing(Spec::id));
        return out;
    }

    /** Files other tools derive from a plugin's real pack, or leftovers - merging them would double content. */
    private static boolean derived(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("served") || n.contains("backup") || n.contains(".bak") || n.contains("-old") || n.contains("prev") || n.contains("tmp") || n.contains("combined") || n.startsWith("packcombiner");
    }

    private static List<File> zipsIn(File dir, int depth) {
        List<File> out = new ArrayList<>();
        File[] list = dir.listFiles();
        if (list == null) return out;
        java.util.Arrays.sort(list);
        for (File f : list) {
            if (f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".zip")) out.add(f);
            else if (f.isDirectory() && depth > 1) out.addAll(zipsIn(f, depth - 1));
        }
        return out;
    }

    private static boolean looksLikePack(File zip) {
        try (ZipFile z = new ZipFile(zip)) {
            var en = z.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n.equals("pack.mcmeta") || n.startsWith("assets/") || n.matches("[^/]+/pack\\.mcmeta")) return true;
            }
        } catch (IOException ignored) { }
        return false;
    }

    // ------------------------------------------------------------------ building

    /** Async, every few seconds: has any source pack changed (and stopped changing)? */
    private void check() {
        if (!loaded || building.get()) return;
        StringBuilder sig = new StringBuilder();
        for (Spec s : specs()) sig.append(s.id()).append('=').append(PackSource.signature(s.file())).append(';');
        sig.append(getConfig().getInt("format", 97)).append(getConfig().getStringList("priority"));
        String now = sig.toString();
        if (now.equals(signature)) { pendingSignature = ""; return; }
        if (!now.equals(pendingSignature)) { pendingSignature = now; return; }   // still moving: wait for the next check
        rebuild(false);
    }

    /** Builds the combined pack (call from any thread; takes seconds). */
    public void rebuild(boolean force) {
        if (!building.compareAndSet(false, true)) return;
        try {
            List<Spec> specs = specs();
            StringBuilder sig = new StringBuilder();
            for (Spec s : specs) sig.append(s.id()).append('=').append(PackSource.signature(s.file())).append(';');
            sig.append(getConfig().getInt("format", 97)).append(getConfig().getStringList("priority"));
            List<String> warnings = new ArrayList<>();
            List<PackSource> sources = new ArrayList<>();
            List<String> names = new ArrayList<>();
            int format = getConfig().getInt("format", 97);
            for (Spec s : specs) {
                try {
                    sources.add(PackSource.read(s.id(), s.priority(), s.file(), format, warnings::add));
                    names.add(s.id());
                } catch (IOException | RuntimeException e) {
                    warnings.add(s.id() + ": not merged - " + e.getMessage());
                }
            }
            PackMerger.Result r = new PackMerger(format, "PackCombiner: " + String.join(", ", names)).merge(sources);
            warnings.addAll(r.warnings());
            Files.createDirectories(getDataFolder().toPath());
            File tmp = new File(getDataFolder(), "packcombiner-pack.zip.tmp");
            Files.write(tmp.toPath(), r.zip());
            Files.move(tmp.toPath(), packFile().toPath(), StandardCopyOption.REPLACE_EXISTING);
            writeReport(names, r, warnings);
            Built old = built;
            Built now = new Built(r.sha1(), packFile(), sources.size(), r.files(), r.merged(), r.conflicts(), names, System.currentTimeMillis());
            built = now;
            signature = sig.toString();
            pendingSignature = "";
            lastWarnings = warnings;
            lastReport = r.report();
            getLogger().info("Combined pack: " + sources.size() + " pack(s) " + names + " -> " + r.files() + " files, " + r.zip().length / 1024 + " KB, "
                + r.merged() + " merged, " + r.conflicts() + " clash(es) resolved by priority, " + warnings.size() + " warning(s), sha1 " + r.sha1());
            if (!warnings.isEmpty()) getLogger().info("Warnings are listed in " + reportFile().getName() + " (/packcombiner report).");
            if (old == null || !old.sha1().equals(now.sha1()) || force) getServer().getScheduler().runTask(this, () -> { for (Player p : getServer().getOnlinePlayers()) { hold(p); send(p); } });
        } catch (Throwable t) {
            getLogger().severe("Building the combined pack failed: " + t + " - other plugins' packs are NOT held back until a build succeeds.");
            t.printStackTrace();
        } finally {
            building.set(false);
        }
    }

    private void writeReport(List<String> names, PackMerger.Result r, List<String> warnings) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("PackCombiner " + getPluginMeta().getVersion() + " - combined pack " + r.sha1() + ", " + r.files() + " files");
        lines.add("Sources (highest priority first): " + String.join(", ", names));
        lines.add("");
        lines.add("== Merged and clashing files ==");
        lines.addAll(r.report());
        lines.add("");
        lines.add("== Warnings ==");
        lines.addAll(warnings);
        Files.write(reportFile().toPath(), lines, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ delivery

    private void startDelivery() {
        if (samePort != null) { samePort.uninstall(); samePort = null; }
        if (http != null) { http.stop(0); http = null; }
        delivery = getConfig().getString("delivery", "same-port").toLowerCase(Locale.ROOT).trim();
        switch (delivery) {
            case "same-port" -> {
                samePort = new SamePortHttp(getServer(), "packcombiner", path -> built == null ? null : built.file());
                String why = samePort.install();
                if (why != null) { getLogger().warning("same-port delivery unavailable (" + why + ") - set delivery: self or url"); samePort = null; }
                else getLogger().info("Pack host: same-port - the pack is served on the Minecraft port (" + getServer().getPort() + "). Nothing to open.");
            }
            case "self" -> {
                int port = getConfig().getInt("http-port", 25581);
                try {
                    http = HttpServer.create(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 0);
                    http.createContext("/packcombiner/", ex -> {
                        Built b = built;
                        if (b == null || !ex.getRequestURI().getPath().endsWith(".zip")) { ex.sendResponseHeaders(404, -1); ex.close(); return; }
                        byte[] data = Files.readAllBytes(b.file().toPath());
                        ex.getResponseHeaders().add("Content-Type", "application/zip");
                        ex.sendResponseHeaders(200, data.length);
                        try (var out = ex.getResponseBody()) { out.write(data); }
                    });
                    http.start();
                    getLogger().info("Pack host: self - serving on port " + port + ", which must be open to players.");
                } catch (IOException e) { getLogger().warning("Could not open HTTP port " + port + ": " + e.getMessage()); http = null; }
            }
            case "url" -> getLogger().info("Pack host: url - players get " + getConfig().getString("url", "") + " (upload plugins/PackCombiner/packcombiner-pack.zip there after each build).");
            default -> getLogger().warning("Unknown delivery '" + delivery + "' (same-port, self, url)");
        }
        if (!loaded) {
            loaded = true;
            getServer().getScheduler().runTaskLaterAsynchronously(this, () -> rebuild(false), 60L);
        }
    }

    /** Drop the other plugins' pack pushes for this player - only while a good combined pack exists to replace them. */
    private void hold(Player p) {
        if (!suppress() || built == null || built.sources() == 0) return;
        List<String> allow = getConfig().getStringList("allow-through");
        String why = PushFilter.install(p, PACK_ID,
            a -> allow.stream().anyMatch(x -> a[0].equalsIgnoreCase(x) || a[1].contains(x)),
            (id, url) -> {
                suppressed.computeIfAbsent(p.getUniqueId(), k -> ConcurrentHashMap.newKeySet()).add(id);
                if (getConfig().getBoolean("mirror-status", true)) {
                    var st = status.get(p.getUniqueId());
                    // our pack is already settled: the plugin that pushed late gets its answer now
                    if (st != null && terminal(st)) getServer().getScheduler().runTask(this, () -> fire(p, id, st));
                }
            });
        if (why != null) getLogger().warning("Could not hold back other packs for " + p.getName() + ": " + why);
    }

    @EventHandler(priority = EventPriority.LOWEST) public void onJoinFirst(PlayerJoinEvent e) {
        status.remove(e.getPlayer().getUniqueId());
        suppressed.remove(e.getPlayer().getUniqueId());
        hold(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR) public void onJoin(PlayerJoinEvent e) { send(e.getPlayer()); }

    @EventHandler public void onQuit(PlayerQuitEvent e) { status.remove(e.getPlayer().getUniqueId()); suppressed.remove(e.getPlayer().getUniqueId()); }

    @EventHandler public void onStatus(PlayerResourcePackStatusEvent e) {
        if (!e.getID().equals(PACK_ID)) return;
        Player p = e.getPlayer();
        status.put(p.getUniqueId(), e.getStatus());
        if (!getConfig().getBoolean("mirror-status", true)) return;
        // the other plugins wait for THEIR pack's status (SCP079 only draws captions once its pack "loaded"): answer for them
        for (UUID id : new ArrayList<>(suppressed.getOrDefault(p.getUniqueId(), Set.of()))) fire(p, id, e.getStatus());
    }

    private void fire(Player p, UUID id, PlayerResourcePackStatusEvent.Status st) {
        if (!p.isOnline()) return;
        getServer().getPluginManager().callEvent(new PlayerResourcePackStatusEvent(p, id, st));
    }

    private static boolean terminal(PlayerResourcePackStatusEvent.Status s) {
        return s != PlayerResourcePackStatusEvent.Status.ACCEPTED && s != PlayerResourcePackStatusEvent.Status.DOWNLOADED;
    }

    /** Send (or re-send after a rebuild) the combined pack. The same pack id replaces the old copy on the client. */
    public void send(Player p) {
        Built b = built;
        if (b == null) return;
        URI uri = uri(p, b);
        if (uri == null) return;
        status.remove(p.getUniqueId());
        ResourcePackRequest.Builder req = ResourcePackRequest.resourcePackRequest()
            .packs(ResourcePackInfo.resourcePackInfo(PACK_ID, uri, b.sha1()))
            .replace(false)
            .required(getConfig().getBoolean("required", false));
        String prompt = getConfig().getString("prompt", "");
        if (prompt != null && !prompt.isBlank()) req.prompt(MiniMessage.miniMessage().deserialize(prompt));
        p.sendResourcePacks(req.build());
    }

    public URI uri(Player p, Built b) {
        if (delivery.equals("url")) {
            String u = getConfig().getString("url", "");
            if (u == null || u.isBlank()) { getLogger().warning("delivery is url but url is empty; not sending the pack"); return null; }
            return URI.create(u);
        }
        String host = getConfig().getString("public-host", "");
        InetSocketAddress vh = p.getVirtualHost();
        if (host.isBlank()) {
            host = vh == null ? "" : vh.getHostString();
            int nul = host.indexOf('\0');
            if (nul >= 0) host = host.substring(0, nul);   // Forge/FML marker
            if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        }
        if (host.isBlank()) host = Bukkit.getIp().isBlank() ? "localhost" : Bukkit.getIp();
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";   // IPv6 literal
        int port = getConfig().getInt("http-port", 25581);
        if (delivery.equals("same-port")) {
            port = Bukkit.getPort();
            if (getConfig().getString("public-host", "").isBlank() && vh != null && vh.getPort() > 0) port = vh.getPort();
        }
        return URI.create("http://" + host + ":" + port + "/packcombiner/" + b.sha1() + ".zip");
    }

    public PlayerResourcePackStatusEvent.Status statusOf(Player p) { return status.get(p.getUniqueId()); }
    public int suppressedCount(Player p) { return suppressed.getOrDefault(p.getUniqueId(), Set.of()).size(); }
    public List<String> sourceLines() {
        List<String> out = new ArrayList<>();
        for (Spec s : specs()) out.add(s.priority() + "  " + s.id() + "  <-  " + plugins().toPath().relativize(s.file().toPath()));
        return out;
    }
}
