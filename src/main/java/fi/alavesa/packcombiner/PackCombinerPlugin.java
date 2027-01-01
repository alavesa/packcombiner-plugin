package fi.alavesa.packcombiner;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import fi.alavesa.packcombiner.api.PackCombinerService;
import fi.alavesa.packcombiner.build.BuildStore;
import fi.alavesa.packcombiner.command.PackCombinerCommand;
import fi.alavesa.packcombiner.config.PcConfig;
import fi.alavesa.packcombiner.delivery.PlayerPackDeliveryService;
import fi.alavesa.packcombiner.delivery.PushFilter;
import fi.alavesa.packcombiner.delivery.SamePortHttp;
import fi.alavesa.packcombiner.http.PackHttpServer;
import fi.alavesa.packcombiner.merge.MergeRules;
import fi.alavesa.packcombiner.merge.PackMerger;
import fi.alavesa.packcombiner.merge.PackSource;
import fi.alavesa.packcombiner.source.SourceRegistry;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PackCombiner: finds the resource packs of the other plugins (service, sources.yml, manual-packs/, auto-discovery),
 * merges them into ONE pack (JSON merged by type, core shaders merged block by block, see {@link PackMerger}), checks it,
 * keeps a last-known-good copy and delivers that single pack to every player. The other plugins' own pack pushes are
 * dropped on the way ({@link PushFilter}) and the "pack loaded" events they wait for are replayed.
 */
public final class PackCombinerPlugin extends JavaPlugin implements PackCombinerService {
    /** The id the combined pack is sent under. Stable on purpose: child plugins' hook bridges key on it. */
    public static final UUID PACK_ID = UUID.nameUUIDFromBytes("fi.alavesa.packcombiner:pack".getBytes(StandardCharsets.UTF_8));
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** The pack being served. */
    public record Built(String sha1, java.io.File file, int sources, int files, int merged, int conflicts, List<String> sourceNames, long at) { }

    /** What the last build attempt did (kept for status / conflicts / doctor). */
    public record BuildInfo(boolean ok, long at, long millis, String error, int warnings, int conflicts, int merged,
                            List<PackMerger.Entry> entries, List<String> warningLines) { }

    private PcConfig cfg;
    private SourceRegistry sources;
    private BuildStore store;
    private PlayerPackDeliveryService delivery;
    private SamePortHttp samePort;
    private PackHttpServer dedicated;
    private volatile Built built;
    private volatile BuildInfo lastBuild;
    private volatile fi.alavesa.packcombiner.optimize.SizeReport lastSize;
    /** The parsed sources of the last build, by id: a source whose file did not change is not read again (soft: the JVM drops them under memory pressure). */
    private record CachedSource(String signature, int format, java.lang.ref.SoftReference<PackSource> source) { }
    private final Map<String, CachedSource> sourceCache = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile fi.alavesa.packcombiner.build.BuildProgress currentProgress;
    private volatile String httpProblem = "";
    private final AtomicBoolean building = new AtomicBoolean(), again = new AtomicBoolean();
    private volatile boolean pendingPush;
    private BukkitTask debounceTask, pollTask;
    private volatile String settledSignature = "", candidateSignature = "";
    private volatile boolean firstBuildDone;

    @Override public void onEnable() {
        cfg = new PcConfig(this);
        for (String problem : cfg.load()) getLogger().warning(problem);
        for (String w : hostWarnings()) getLogger().warning(w);
        sources = new SourceRegistry(this, cfg);
        try { store = new BuildStore(cfg.dir("build").toPath()); } catch (IOException e) { getLogger().severe("cannot use build/: " + e); getServer().getPluginManager().disablePlugin(this); return; }
        if (config().debug()) PushFilter.probe = m -> getLogger().info("[probe] " + m);
        String why = PushFilter.check();
        if (why != null) getLogger().warning("Other plugins' packs cannot be held back: " + why + ". Players will get them next to the combined pack.");

        // serve what the last run served straight away: a restart never leaves players without the pack while a rebuild runs
        BuildStore.Active previous = store.loadPrevious();
        if (previous != null) { adopt(previous); getLogger().info("Serving the last good pack (" + previous.sha1().substring(0, 8) + ") until the first build finishes."); }

        delivery = new PlayerPackDeliveryService(this);
        getServer().getPluginManager().registerEvents(delivery, this);
        getServer().getServicesManager().register(PackCombinerService.class, this, this, ServicePriority.Normal);
        new PackCombinerCommand(this).register();
        // one tick later: the Minecraft port is bound and other plugins have enabled
        getServer().getScheduler().runTask(this, () -> { startHttp(); getServer().getScheduler().runTaskLaterAsynchronously(this, () -> build(false), cfg.firstBuildDelayTicks()); });
        pollTask = getServer().getScheduler().runTaskTimerAsynchronously(this, this::poll, 100L, cfg.checkSeconds() * 20L);
        getLogger().info("PackCombiner " + getPluginMeta().getVersion() + " enabled; the first combined pack is built " + cfg.firstBuildDelayTicks() / 20 + " s after startup.");
    }

    @Override public void onDisable() {
        if (pollTask != null) pollTask.cancel();
        if (debounceTask != null) debounceTask.cancel();
        stopHttp();
        if (delivery != null) { delivery.releaseAll(); delivery.clear(); }
        getServer().getServicesManager().unregisterAll(this);
    }

    // ------------------------------------------------------------------ accessors

    public PcConfig config() { return cfg; }

    /** Settings that make the download URL unreachable for real players: loopback / wildcard addresses in public-url or public-host. */
    public List<String> hostWarnings() {
        List<String> out = new ArrayList<>();
        for (String v : new String[]{cfg.publicUrl(), cfg.publicHost()}) {
            String t = v == null ? "" : v.toLowerCase(java.util.Locale.ROOT);
            if (t.contains("0.0.0.0") || t.contains("127.0.0.1") || t.contains("localhost") || t.contains("[::1]"))
                out.add("http.yml public-url/public-host is '" + v + "': that address only reaches this machine - players cannot download the pack from it. Use the server's public name or leave it empty.");
        }
        if (cfg.httpMode().equals("dedicated") && cfg.publicUrl().isEmpty() && cfg.publicHost().isEmpty() && Bukkit.getIp().isBlank())
            out.add("dedicated mode with no public-host: players are sent the name they typed to connect, which is right for most setups; set public-host if they connect through a proxy or a different name");
        return out;
    }
    public SourceRegistry sources() { return sources; }
    public BuildStore store() { return store; }
    public PlayerPackDeliveryService delivery() { return delivery; }
    public PackHttpServer dedicated() { return dedicated; }
    public Built built() { return built; }
    public BuildInfo lastBuild() { return lastBuild; }
    public fi.alavesa.packcombiner.optimize.SizeReport lastSize() { return lastSize; }
    public String progressLine() { var p = currentProgress; return p == null ? "" : p.describe(); }
    public String httpProblem() { return httpProblem; }
    public boolean building() { return building.get(); }
    public boolean sameportInstalled() { return samePort != null; }

    private void adopt(BuildStore.Active a) {
        built = new Built(a.sha1(), a.file().toFile(), a.sources(), a.files(), 0, 0, a.sourceNames(), a.builtAtMillis());
        if (dedicated != null) dedicated.activate(new PackHttpServer.ActivePack(a.sha1(), a.file(), a.sizeBytes(), a.builtAtMillis()));
    }

    // ------------------------------------------------------------------ PackCombinerService

    @Override public void registerSource(String pluginId, Path zipOrDir, int priority) { sources.register(pluginId, zipOrDir.toFile(), priority); }
    @Override public void unregisterSource(String pluginId) { sources.unregister(pluginId); requestBuild(false); }

    /** Debounced: ten plugins announcing their packs during startup cause one build. */
    @Override public void notifySourceUpdated(String pluginId, boolean pushToOnlinePlayers) { requestBuild(pushToOnlinePlayers); }

    @Override public ActivePackInfo getActivePackInfo() {
        Built b = built;
        if (b == null) return null;
        String url = deliveryReady() ? String.valueOf(urlFor(null, b.sha1())) : "";
        return new ActivePackInfo(url, b.sha1(), PACK_ID, b.file().length(), b.at());
    }

    /** True only while a good combined pack is being delivered: children then skip their own push (and extra port). */
    @Override public boolean isCombinerHandlingDelivery() { return handlingDelivery(); }

    public boolean handlingDelivery() { Built b = built; return b != null && b.sources() > 0 && deliveryReady(); }

    public boolean deliveryReady() {
        return switch (cfg.httpMode()) {
            case "same-port" -> samePort != null;
            case "dedicated" -> dedicated != null && dedicated.running();
            case "url" -> !cfg.externalUrl().isBlank();
            default -> false;
        };
    }

    // ------------------------------------------------------------------ building

    /** Schedule a build after the debounce window. {@code push}: also send the result to everyone online. */
    public void requestBuild(boolean push) {
        if (!isEnabled()) return;
        pendingPush |= push;
        getServer().getScheduler().runTask(this, () -> {
            if (debounceTask != null) debounceTask.cancel();
            debounceTask = getServer().getScheduler().runTaskLaterAsynchronously(this, () -> { boolean p = pendingPush; pendingPush = false; build(p); }, cfg.debounceTicks());
        });
    }

    /** Async, every few seconds: has a source changed (and stopped changing)? */
    private void poll() {
        if (!firstBuildDone || building.get()) return;
        delivery.purgeStale();
        String now = sources.signature();
        if (now.equals(settledSignature)) { candidateSignature = ""; return; }
        if (!now.equals(candidateSignature)) { candidateSignature = now; return; }   // still moving: the next check decides
        build(true);
    }

    /** Re-read the config files and restart the HTTP side (the /packcombiner reload path); the caller then builds. */
    public List<String> reloadAll() {
        List<String> problems = cfg.load();
        for (String p : problems) getLogger().warning(p);
        startHttp();
        return problems;
    }

    /** One build, off the main thread: read sources, merge, validate, promote atomically, swap, push. Keeps the last good pack on any failure. */
    public void build(boolean push) {
        if (!building.compareAndSet(false, true)) { again.set(true); pendingPush |= push; return; }
        long t0 = System.currentTimeMillis();
        String signatureAtStart = sources.signature();
        fi.alavesa.packcombiner.build.BuildProgress bp = new fi.alavesa.packcombiner.build.BuildProgress();
        currentProgress = bp;
        org.bukkit.scheduler.BukkitTask heartbeat = getServer().getScheduler().runTaskTimerAsynchronously(this, () -> getLogger().info(bp.describe()), 200L, 200L);
        try {
            MergeRules rules = cfg.mergeRules();
            List<String> warnings = new ArrayList<>();
            List<PackSource> read = new ArrayList<>();
            List<SourceRegistry.Spec> enabled = new ArrayList<>();
            for (SourceRegistry.Spec s : sources.all()) if (s.enabled()) enabled.add(s);
            bp.stage("reading sources", enabled.size());
            Map<String, List<String>> excludeFiles = cfg.excludeFiles();
            for (SourceRegistry.Spec s : enabled) {
                if (!s.exists()) {
                    if (s.required()) throw new IOException("required source " + s.id() + " is missing: " + s.file());
                    if (s.file() != null) warnings.add(s.id() + ": " + s.file() + " does not exist, skipped");
                    bp.tick();
                    continue;
                }
                try {
                    String sig = PackSource.signature(s.file());
                    CachedSource cached = sourceCache.get(s.id());
                    PackSource hit = cached != null && cached.signature().equals(sig) && cached.format() == rules.formatMajor() * 1000 + rules.formatMinor() ? cached.source().get() : null;
                    PackSource ps;
                    if (hit != null) {
                        ps = new PackSource(hit.id(), s.priority(), hit.files(), hit.rawBytes(), hit.skipped());   // same files, the priority may have changed
                        if (cfg.debug()) getLogger().info(s.id() + ": unchanged since the last build, not read again");
                    } else {
                        ps = PackSource.read(s.id(), s.priority(), s.file(), rules.formatMajor(), rules.formatMinor(), warnings::add);
                        sourceCache.put(s.id(), new CachedSource(sig, rules.formatMajor() * 1000 + rules.formatMinor(), new java.lang.ref.SoftReference<>(ps)));
                    }
                    List<String> globs = excludeFiles.get(s.id());
                    if (globs != null && !globs.isEmpty()) {
                        var drop = MergeRules.globs(globs);
                        Map<String, byte[]> kept = new java.util.HashMap<>(ps.files());
                        int before = kept.size();
                        kept.keySet().removeIf(drop);
                        if (kept.size() != before) warnings.add(s.id() + ": " + String.format(java.util.Locale.ROOT, "%,d", before - kept.size()) + " file(s) left out by sources.yml exclude-files");
                        ps = new PackSource(ps.id(), ps.priority(), kept, ps.rawBytes(), ps.skipped());
                    }
                    read.add(ps);
                } catch (IOException | RuntimeException e) {
                    if (s.required()) throw new IOException("required source " + s.id() + " could not be read: " + e.getMessage(), e);
                    warnings.add(s.id() + ": not merged - " + e.getMessage());
                }
                bp.tick();
            }
            // two sources that ship byte-identical content (a backup copy of a plugin's pack) would only double the work and the report
            Map<String, PackSource> byShape = new java.util.HashMap<>();
            for (PackSource ps : new ArrayList<>(read)) {
                String shape = ps.files().size() + ":" + ps.raw();
                PackSource other = byShape.get(shape);
                if (other != null && other.contentHash().equals(ps.contentHash())) {
                    PackSource drop = other.priority() >= ps.priority() ? ps : other;
                    read.remove(drop);
                    warnings.add("[BLOAT] source " + drop.id() + " is byte-identical to " + (drop == ps ? other.id() : ps.id()) + " and was ignored");
                    if (drop == other) byShape.put(shape, ps);
                } else byShape.put(shape, ps);
            }
            Path tmp = store.tmpFile();
            PackMerger.Result r;
            try { r = new PackMerger(rules).optimize(cfg.optimizeConfig()).progress(bp).mergeToFile(read, tmp); }
            catch (RuntimeException | IOException e) { Files.deleteIfExists(tmp); throw e; }
            // read the finished file back from disk like a client would (CRCs, names, pack.mcmeta, every JSON, shader includes)
            // before it is allowed to replace anything; the SHA-1 is computed over the bytes on disk and must equal the streamed one
            bp.stage("verifying the file", 0);
            fi.alavesa.packcombiner.merge.PackVerifier.Report vr = fi.alavesa.packcombiner.merge.PackVerifier.verify(tmp, r.sha1(), false);
            if (!vr.ok()) { Files.deleteIfExists(tmp); throw new IOException("the built pack failed verification: " + String.join("; ", vr.failures().stream().limit(5).toList())); }
            for (String w : vr.warnings()) if (!warnings.contains(w)) warnings.add(w);
            warnings.addAll(r.warnings());
            BuildStore.Active a = store.promote(tmp, r.sha1(), r.sourceIds(), r.files(), cfg.keepBuilds());
            Built old = built;
            built = new Built(a.sha1(), a.file().toFile(), a.sources(), a.files(), r.merged(), r.conflicts(), a.sourceNames(), a.builtAtMillis());
            if (dedicated != null) dedicated.activate(new PackHttpServer.ActivePack(a.sha1(), a.file(), a.sizeBytes(), a.builtAtMillis()));
            long ms = System.currentTimeMillis() - t0;
            lastBuild = new BuildInfo(true, System.currentTimeMillis(), ms, "", warnings.size(), r.conflicts(), r.merged(), r.entries(), warnings);
            bp.done();
            r.size().stageMillis.clear();
            r.size().stageMillis.putAll(bp.timings());
            lastSize = r.size();
            PackSource.forgetSignatures();
            writeReports(r, warnings, ms, a);
            settledSignature = signatureAtStart;
            candidateSignature = "";
            getLogger().info("Combined pack: " + r.sourceIds().size() + " pack(s) " + r.sourceIds() + " -> " + r.files() + " files, " + a.sizeBytes() / 1024 + " KB, "
                + r.merged() + " merged, " + r.conflicts() + " clash(es) by priority, " + warnings.size() + " warning(s), " + ms + " ms, sha1 " + r.sha1());
            for (String line : r.size().summaryLines()) getLogger().info("Size: " + line);
            if (!warnings.isEmpty()) getLogger().info("Warnings: plugins/PackCombiner/reports/latest_merge_report.txt (/packcombiner conflicts).");
            boolean changed = old == null || !old.sha1().equals(a.sha1());
            if (changed && push) getServer().getScheduler().runTask(this, () -> { int n = delivery.sendAll(true); if (cfg.debug()) getLogger().info("pushed the new pack to " + n + " player(s)"); });
        } catch (Throwable t) {
            long ms = System.currentTimeMillis() - t0;
            lastBuild = new BuildInfo(false, System.currentTimeMillis(), ms, String.valueOf(t.getMessage()), 0, 0, 0, List.of(), List.of());
            settledSignature = signatureAtStart;   // do not rebuild-loop on the same broken input
            getLogger().severe("Building the combined pack failed: " + t.getMessage() + (built != null ? " - still serving the last good pack " + built.sha1().substring(0, 8) + "." : " - no pack to serve yet; other plugins' packs are NOT held back."));
            if (cfg.debug()) t.printStackTrace();
        } finally {
            heartbeat.cancel();
            currentProgress = null;
            firstBuildDone = true;
            building.set(false);
            if (again.getAndSet(false)) { boolean p = pendingPush; pendingPush = false; getServer().getScheduler().runTaskAsynchronously(this, () -> build(p)); }
        }
    }

    private static final int MAX_WARNING_LINES = 200;

    private void writeReports(PackMerger.Result r, List<String> warnings, long millis, BuildStore.Active a) {
        try {
            java.io.File dir = cfg.dir("reports");
            List<String> lines = new ArrayList<>();
            lines.add("PackCombiner " + getPluginMeta().getVersion() + " - combined pack " + r.sha1() + ", " + String.format(java.util.Locale.ROOT, "%,d", r.files()) + " files, " + a.sizeBytes() + " bytes, built in " + millis + " ms");
            lines.add("Sources (highest priority first): " + String.join(", ", r.sourceIds()));
            lines.add("");
            // shader files that two packs both ship and that cannot be merged: the loudest thing in the report, because a wrong copy can stop a HUD
            // or (a shader that no longer compiles) make the client drop every server pack
            List<PackMerger.Entry> shaderConflicts = r.entries().stream().filter(e -> e.type().equals("SHADER_CONFLICT") || e.type().equals("SHADER_PIN") || e.type().equals("SHADER_CHECK")).toList();
            lines.add("== Unmergeable shader conflicts (" + shaderConflicts.size() + ") ==");
            if (shaderConflicts.isEmpty()) lines.add("none");
            for (PackMerger.Entry e : shaderConflicts) lines.add(e.detail());
            lines.add("");
            lines.add("== Namespace ownership (copies ignored) ==");
            boolean any = false;
            for (PackMerger.Entry e : r.entries()) if (e.type().equals("OWNERSHIP")) { lines.add(e.detail()); any = true; }
            if (!any) lines.add("none");
            lines.add("");
            lines.add("== Merged files, clashes, collisions (grouped by folder) ==");
            for (PackMerger.Entry e : r.entries()) if (!e.type().equals("OWNERSHIP") && !e.type().equals("SHADER_CONFLICT") && !e.type().equals("SHADER_PIN") && !e.type().equals("SHADER_CHECK")) lines.add(e.line());
            lines.add("");
            lines.add("== Warnings (" + warnings.size() + ") ==");
            for (int i = 0; i < Math.min(MAX_WARNING_LINES, warnings.size()); i++) lines.add(warnings.get(i));
            if (warnings.size() > MAX_WARNING_LINES) lines.add("... and " + (warnings.size() - MAX_WARNING_LINES) + " more (latest_merge_report.json has all of them)");
            lines.add("");
            lines.addAll(java.util.List.of(r.size().toText().split("\n")));
            Files.write(new java.io.File(dir, "latest_merge_report.txt").toPath(), lines, StandardCharsets.UTF_8);
            Files.write(new java.io.File(dir, "latest_size_report.txt").toPath(), java.util.List.of(r.size().toText().split("\n")), StandardCharsets.UTF_8);
            Files.writeString(new java.io.File(dir, "latest_size_report.json").toPath(), r.size().toJsonString(), StandardCharsets.UTF_8);
            JsonObject o = new JsonObject();
            o.addProperty("sha1", r.sha1());
            o.addProperty("sizeBytes", a.sizeBytes());
            o.addProperty("files", r.files());
            o.addProperty("builtAt", a.builtAtMillis());
            o.addProperty("millis", millis);
            JsonArray src = new JsonArray();
            r.sourceIds().forEach(src::add);
            o.add("sources", src);
            JsonArray en = new JsonArray();
            for (PackMerger.Entry e : r.entries()) {
                JsonObject j = new JsonObject();
                j.addProperty("type", e.type());
                j.addProperty("path", e.path());
                j.addProperty("detail", e.detail());
                JsonArray s = new JsonArray();
                e.sources().forEach(s::add);
                j.add("sources", s);
                en.add(j);
            }
            o.add("entries", en);
            JsonArray w = new JsonArray();
            warnings.forEach(w::add);
            o.add("warnings", w);
            Files.writeString(new java.io.File(dir, "latest_merge_report.json").toPath(), GSON.toJson(o), StandardCharsets.UTF_8);
        } catch (IOException e) { getLogger().warning("could not write the build report: " + e.getMessage()); }
    }

    // ------------------------------------------------------------------ http

    private synchronized void startHttp() {
        stopHttp();
        httpProblem = "";
        switch (cfg.httpMode()) {
            case "same-port" -> {
                samePort = new SamePortHttp(getServer(), "packcombiner", path -> {
                    Built b = built;
                    // only the active hash is served: a stale link answers 404 (the client then fetches the new URL it was told)
                    return b != null && path.contains("/" + b.sha1() + ".zip") ? b.file() : null;
                });
                String why = samePort.install();
                if (why != null) { httpProblem = "same-port delivery unavailable: " + why; getLogger().warning(httpProblem + " - set http.yml mode to dedicated or url"); samePort = null; }
                else getLogger().info("Pack host: same-port - served on the Minecraft port (" + getServer().getPort() + ") under /packcombiner/<sha1>.zip. Nothing to open.");
            }
            case "dedicated" -> {
                int threads = Math.max(1, Math.min(64, cfg.http.getInt("threads", 4)));
                PackHttpServer.Settings s = new PackHttpServer.Settings(cfg.http.getString("bind-host", "0.0.0.0"), cfg.httpPort(), threads, Math.max(5, cfg.http.getInt("socket-timeout-seconds", 30)),
                    Math.max(1, cfg.http.getInt("max-concurrent-per-ip", 16)), cfg.http.getInt("max-requests-per-minute-per-ip", 300), cfg.http.getBoolean("trust-proxy-headers", false),
                    Math.max(60, cfg.http.getInt("max-download-seconds", 3600)), Math.max(0, cfg.http.getInt("min-bytes-per-second", 4096)));
                PackHttpServer srv = new PackHttpServer(s);
                try {
                    srv.start();
                    dedicated = srv;
                    Built b = built;
                    if (b != null) srv.activate(new PackHttpServer.ActivePack(b.sha1(), b.file().toPath(), b.file().length(), b.at()));
                    getLogger().info("Pack host: dedicated - GET /pack/<sha1>.zip and /health on " + s.bindHost() + ":" + cfg.httpPort() + " (this port must be open to players).");
                } catch (IOException e) {
                    httpProblem = "could not open HTTP port " + cfg.httpPort() + ": " + e.getMessage();
                    getLogger().warning(httpProblem + " - nothing is delivered until this is fixed; other plugins' packs are NOT held back.");
                }
            }
            case "url" -> getLogger().info("Pack host: url - players get " + cfg.externalUrl() + " (upload plugins/PackCombiner/build/last_known_good.zip there after each build).");
            default -> getLogger().info("Pack host: off - PackCombiner builds the pack but delivers nothing.");
        }
    }

    private synchronized void stopHttp() {
        if (samePort != null) { samePort.uninstall(); samePort = null; }
        if (dedicated != null) { dedicated.stop(); dedicated = null; }
    }

    /** The URL a player downloads {@code sha1} from; {@code vhost} is the address the player typed (null: the server's own). */
    public URI urlFor(InetSocketAddress vhost, String sha1) {
        String mode = cfg.httpMode();
        if (mode.equals("url")) { String u = cfg.externalUrl(); return u == null || u.isBlank() ? null : URI.create(u); }
        String path = (mode.equals("dedicated") ? "/pack/" : "/packcombiner/") + sha1 + ".zip";
        String base = cfg.publicUrl();
        if (!base.isEmpty()) return URI.create(base + path);
        String host = cfg.publicHost();
        if (host.isBlank()) {
            host = vhost == null ? "" : vhost.getHostString();
            int nul = host.indexOf('\0');
            if (nul >= 0) host = host.substring(0, nul);   // Forge/FML marker
            if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        }
        if (host.isBlank()) host = Bukkit.getIp().isBlank() ? "localhost" : Bukkit.getIp();
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";   // IPv6 literal
        int port = cfg.httpPort();
        if (mode.equals("same-port")) {
            port = Bukkit.getPort();
            if (cfg.publicHost().isBlank() && vhost != null && vhost.getPort() > 0) port = vhost.getPort();
        }
        return URI.create("http://" + host + ":" + port + path);
    }
}
