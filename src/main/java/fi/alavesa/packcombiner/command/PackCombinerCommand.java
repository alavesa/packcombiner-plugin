package fi.alavesa.packcombiner.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import fi.alavesa.packcombiner.PackCombinerPlugin;
import fi.alavesa.packcombiner.source.SourceRegistry;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * /packcombiner reload [--no-push] | status | list | conflicts [page] | add &lt;id&gt; &lt;path&gt; [priority] | remove &lt;id&gt; |
 * enable|disable &lt;id&gt; | priority &lt;id&gt; &lt;n&gt; | send &lt;player|all&gt; | apply | doctor.
 * Everything except apply needs packcombiner.admin; apply needs packcombiner.apply (default: everyone).
 */
public final class PackCombinerCommand {
    private static final int PAGE = 12;
    private final PackCombinerPlugin plugin;

    public PackCombinerCommand(PackCombinerPlugin plugin) { this.plugin = plugin; }

    public void register() {
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
            e -> e.registrar().register(build().build(), "Merge every plugin's resource pack into one", List.of("pcombiner")));
    }

    private static Predicate<CommandSourceStack> admin() { return s -> s.getSender().hasPermission("packcombiner.admin"); }

    private SuggestionProvider<CommandSourceStack> sourceIds() {
        return (ctx, b) -> { for (SourceRegistry.Spec s : plugin.sources().all()) if (s.id().startsWith(b.getRemainingLowerCase())) b.suggest(s.id()); return b.buildFuture(); };
    }

    private SuggestionProvider<CommandSourceStack> players(boolean all) {
        return (ctx, b) -> {
            if (all && "all".startsWith(b.getRemainingLowerCase())) b.suggest("all");
            for (Player p : Bukkit.getOnlinePlayers()) if (p.getName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(p.getName());
            return b.buildFuture();
        };
    }

    private LiteralArgumentBuilder<CommandSourceStack> build() {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("packcombiner");
        root.requires(s -> s.getSender().hasPermission("packcombiner.admin") || s.getSender().hasPermission("packcombiner.apply")).executes(this::status);
        root.then(Commands.literal("status").requires(admin()).executes(this::status));
        root.then(Commands.literal("list").requires(admin()).executes(this::list));
        root.then(Commands.literal("conflicts").requires(admin()).executes(c -> conflicts(c, 1))
            .then(Commands.argument("page", IntegerArgumentType.integer(1)).executes(c -> conflicts(c, IntegerArgumentType.getInteger(c, "page")))));
        root.then(Commands.literal("reload").requires(admin()).executes(c -> reload(c, true))
            .then(Commands.literal("--no-push").executes(c -> reload(c, false))));
        root.then(Commands.literal("add").requires(admin())
            .then(Commands.argument("id", StringArgumentType.word())
                .then(Commands.argument("path", StringArgumentType.string()).executes(c -> add(c, null))
                    .then(Commands.argument("priority", IntegerArgumentType.integer(-1000, 100000)).executes(c -> add(c, IntegerArgumentType.getInteger(c, "priority")))))));
        root.then(Commands.literal("remove").requires(admin()).then(Commands.argument("id", StringArgumentType.word()).suggests(sourceIds()).executes(this::remove)));
        root.then(Commands.literal("enable").requires(admin()).then(Commands.argument("id", StringArgumentType.word()).suggests(sourceIds()).executes(c -> enable(c, true))));
        root.then(Commands.literal("disable").requires(admin()).then(Commands.argument("id", StringArgumentType.word()).suggests(sourceIds()).executes(c -> enable(c, false))));
        root.then(Commands.literal("priority").requires(admin()).then(Commands.argument("id", StringArgumentType.word()).suggests(sourceIds())
            .then(Commands.argument("priority", IntegerArgumentType.integer(-1000, 100000)).executes(this::priority))));
        root.then(Commands.literal("send").requires(admin())
            .then(Commands.argument("target", StringArgumentType.word()).suggests(players(true)).executes(this::send)));
        root.then(Commands.literal("apply").requires(s -> s.getSender().hasPermission("packcombiner.apply")).executes(this::apply));
        root.then(Commands.literal("doctor").requires(admin()).executes(this::doctor));
        root.then(Commands.literal("verify").requires(admin()).executes(this::verify));
        root.then(Commands.literal("bloat").requires(admin()).executes(this::bloat));
        // self-test of the push filter: pushes a throwaway pack id to the player; with the filter working it must be held back
        root.then(Commands.literal("selftest-push").requires(admin()).then(Commands.argument("player", com.mojang.brigadier.arguments.StringArgumentType.word()).executes(c -> {
            org.bukkit.entity.Player p = Bukkit.getPlayerExact(com.mojang.brigadier.arguments.StringArgumentType.getString(c, "player"));
            if (p == null) { c.getSource().getSender().sendMessage("No such player."); return 0; }
            java.util.UUID id = java.util.UUID.nameUUIDFromBytes("packcombiner:selftest".getBytes());
            p.sendResourcePacks(net.kyori.adventure.resource.ResourcePackRequest.resourcePackRequest().packs(net.kyori.adventure.resource.ResourcePackInfo.resourcePackInfo(id, java.net.URI.create("http://127.0.0.1:1/selftest.zip"), "0000000000000000000000000000000000000000")).replace(false).build());
            c.getSource().getSender().sendMessage("Pushed a throwaway pack " + id + "; with the filter working it is held back (see logging.debug).");
            return 1; })));
        return root;
    }

    // ------------------------------------------------------------------ output helpers

    private void say(CommandContext<CommandSourceStack> c, Component m) { c.getSource().getSender().sendMessage(plugin.config().msg("prefix").append(m)); }
    private void say(CommandSender s, Component m) { s.sendMessage(plugin.config().msg("prefix").append(m)); }
    private void raw(CommandSender s, String text, NamedTextColor color) { s.sendMessage(Component.text(text, color)); }

    private static String mb(long bytes) { return String.format(Locale.ROOT, "%.2f", bytes / 1048576.0); }

    // ------------------------------------------------------------------ commands

    private int status(CommandContext<CommandSourceStack> c) {
        CommandSender s = c.getSource().getSender();
        if (!s.hasPermission("packcombiner.admin")) { if (s instanceof Player p) { plugin.delivery().send(p, false); say(c, plugin.config().msg("apply-sent")); } return 1; }
        PackCombinerPlugin.Built b = plugin.built();
        raw(s, "PackCombiner " + plugin.getPluginMeta().getVersion() + " - delivery: " + plugin.config().httpMode() + " (" + (plugin.deliveryReady() ? "ready" : "NOT ready") + ")"
            + (plugin.httpProblem().isEmpty() ? "" : " - " + plugin.httpProblem()), NamedTextColor.GOLD);
        if (b == null) raw(s, "No combined pack yet" + (plugin.building() ? " (building)" : "") + ".", NamedTextColor.YELLOW);
        else {
            var info = plugin.getActivePackInfo();
            raw(s, "Active: sha1 " + b.sha1() + ", " + mb(b.file().length()) + " MB, " + b.files() + " files, built " + java.time.Instant.ofEpochMilli(b.at()), NamedTextColor.GRAY);
            raw(s, "URL: " + (info == null || info.url().isEmpty() ? "-" : info.url()), NamedTextColor.GRAY);
            raw(s, b.sources() + " source(s) in priority order: " + String.join(", ", b.sourceNames()), NamedTextColor.GRAY);
        }
        var lb = plugin.lastBuild();
        if (lb != null) raw(s, "Last build: " + (lb.ok() ? "ok" : "FAILED - " + lb.error()) + ", " + lb.millis() + " ms, " + lb.merged() + " merged, " + lb.conflicts() + " clash(es), " + lb.warnings() + " warning(s)", lb.ok() ? NamedTextColor.GRAY : NamedTextColor.RED);
        int[] t = plugin.delivery().tally();
        raw(s, "Players: " + t[0] + " loaded / " + t[1] + " pending / " + t[2] + " failed", NamedTextColor.GRAY);
        var ded = plugin.dedicated();
        if (ded != null) raw(s, "HTTP: port " + ded.port() + ", served " + ded.served() + ", rejected " + ded.rejected(), NamedTextColor.GRAY);
        return 1;
    }

    private int list(CommandContext<CommandSourceStack> c) {
        CommandSender s = c.getSource().getSender();
        raw(s, "Sources (highest priority first; higher wins a clash):", NamedTextColor.GOLD);
        List<SourceRegistry.Spec> all = plugin.sources().all();
        if (all.isEmpty()) raw(s, "(none) - drop packs into plugins/PackCombiner/manual-packs/ or install pack-producing plugins", NamedTextColor.YELLOW);
        for (SourceRegistry.Spec sp : all) {
            String detail = sp.file() == null ? "(no file registered)" : sp.exists() ? (sp.file().isDirectory() ? "folder, " : mb(sp.file().length()) + " MB, ") + java.time.Instant.ofEpochMilli(sp.file().lastModified()) : "MISSING";
            raw(s, String.format(Locale.ROOT, "%5d  %-26s %-10s %s  %s%s", sp.priority(), sp.id(), sp.type(), sp.enabled() ? "on " : "OFF", detail, sp.required() ? "  [required]" : ""), sp.enabled() && sp.exists() ? NamedTextColor.GRAY : NamedTextColor.DARK_GRAY);
            if (sp.file() != null) raw(s, "         " + sp.file(), NamedTextColor.DARK_GRAY);
        }
        return 1;
    }

    private int conflicts(CommandContext<CommandSourceStack> c, int page) {
        CommandSender s = c.getSource().getSender();
        var lb = plugin.lastBuild();
        if (lb == null || !lb.ok()) { raw(s, "No successful build yet.", NamedTextColor.YELLOW); return 1; }
        List<String> lines = new ArrayList<>();
        for (var e : lb.entries()) lines.add(e.line());
        for (String w : lb.warningLines()) if (!lines.contains(w)) lines.add("warning: " + w);
        int pages = Math.max(1, (lines.size() + PAGE - 1) / PAGE);
        int p = Math.min(page, pages);
        raw(s, "Latest build report, page " + p + "/" + pages + " (" + lines.size() + " lines; full: plugins/PackCombiner/reports/latest_merge_report.txt)", NamedTextColor.GOLD);
        for (int i = (p - 1) * PAGE; i < Math.min(lines.size(), p * PAGE); i++) {
            String l = lines.get(i);
            raw(s, l, l.contains("[SHADER CONFLICT]") || l.contains("[FONT GLYPH COLLISION]") || l.contains("[DANGLING") ? NamedTextColor.RED : l.startsWith("merged") ? NamedTextColor.GREEN : NamedTextColor.GRAY);
        }
        return 1;
    }

    /** /packcombiner bloat: where the bytes are and what each optimisation pass saved (the full tables: reports/latest_size_report.txt). */
    private int bloat(CommandContext<CommandSourceStack> c) {
        CommandSender s = c.getSource().getSender();
        var r = plugin.lastSize();
        if (r == null) { raw(s, "No successful build yet" + (plugin.building() ? " (building: " + plugin.progressLine() + ")" : "") + ".", NamedTextColor.YELLOW); return 1; }
        raw(s, "Size of the combined pack (full tables: plugins/PackCombiner/reports/latest_size_report.txt)", NamedTextColor.GOLD);
        for (String l : r.summaryLines()) raw(s, "  " + l, NamedTextColor.GRAY);
        raw(s, "Per source (final MB, raw MB):", NamedTextColor.GOLD);
        r.finalPerSource.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(12)
            .forEach(e -> raw(s, "  " + e.getKey() + "  " + mb(e.getValue()) + "  (raw " + mb(r.rawPerSource.getOrDefault(e.getKey(), 0L)) + ")", NamedTextColor.GRAY));
        raw(s, "Per file type (after, in the zip):", NamedTextColor.GOLD);
        r.perType.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[2], a.getValue()[2])).limit(6)
            .forEach(e -> raw(s, "  " + e.getKey() + "  " + e.getValue()[0] + " files  " + mb(e.getValue()[2]) + " MB  zip " + mb(e.getValue()[3]) + " MB", NamedTextColor.GRAY));
        raw(s, "Largest files:", NamedTextColor.GOLD);
        for (var f : r.top.subList(0, Math.min(15, r.top.size()))) raw(s, "  " + mb(f.bytes()) + " MB  " + f.path() + "  [" + f.source() + "]", NamedTextColor.GRAY);
        if (!r.largeTextures.isEmpty()) raw(s, r.largeTextures.size() + " texture(s) above the size guard, largest " + r.largeTextures.get(0).width() + "x" + r.largeTextures.get(0).height() + " " + r.largeTextures.get(0).path(), NamedTextColor.YELLOW);
        raw(s, "Audio: " + r.audioFiles + " files, " + mb(r.audioBytes) + " MB, " + r.audioStereo + " stereo, " + r.audioDuplicateFiles + " duplicates", NamedTextColor.GRAY);
        if (!r.archivesSkipped.isEmpty()) raw(s, r.archivesSkipped.size() + " archive/backup file(s) inside source packs were left out, e.g. " + r.archivesSkipped.get(0), NamedTextColor.YELLOW);
        return 1;
    }

    private int reload(CommandContext<CommandSourceStack> c, boolean push) {
        CommandSender s = c.getSource().getSender();
        List<String> problems = plugin.reloadAll();
        if (!problems.isEmpty()) { say(s, plugin.config().msg("reload-problems", "count", String.valueOf(problems.size()))); for (String p : problems) raw(s, "  " + p, NamedTextColor.YELLOW); }
        say(s, plugin.config().msg("reload-ok", "count", String.valueOf(plugin.sources().active().size())));
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            plugin.build(push);
            var lb = plugin.lastBuild();
            var b = plugin.built();
            if (lb != null && lb.ok() && b != null)
                say(s, plugin.config().msg("build-done", "sources", String.valueOf(b.sources()), "files", String.valueOf(b.files()), "size", mb(b.file().length()), "sha1", b.sha1(),
                    "warnings", String.valueOf(lb.warnings()), "conflicts", String.valueOf(lb.conflicts()), "ms", String.valueOf(lb.millis())));
            else say(s, plugin.config().msg("build-failed", "error", lb == null ? "unknown" : lb.error()));
        });
        return 1;
    }

    private int add(CommandContext<CommandSourceStack> c, Integer priority) {
        String id = StringArgumentType.getString(c, "id"), path = StringArgumentType.getString(c, "path");
        try {
            String err = plugin.sources().add(id, path, priority);
            if (err != null) { say(c, Component.text(err, NamedTextColor.RED)); return 0; }
        } catch (IOException e) { say(c, Component.text("could not write sources.yml: " + e.getMessage(), NamedTextColor.RED)); return 0; }
        say(c, plugin.config().msg("source-added", "id", SourceRegistry.normalise(id), "priority", String.valueOf(priority == null ? plugin.config().sources.getInt("manual-base-priority", 600) : priority)));
        plugin.requestBuild(true);
        return 1;
    }

    private int remove(CommandContext<CommandSourceStack> c) {
        String id = StringArgumentType.getString(c, "id");
        try { String err = plugin.sources().remove(id); if (err != null) { say(c, Component.text(err, NamedTextColor.RED)); return 0; } }
        catch (IOException e) { say(c, Component.text("could not write sources.yml: " + e.getMessage(), NamedTextColor.RED)); return 0; }
        say(c, plugin.config().msg("source-removed", "id", SourceRegistry.normalise(id)));
        plugin.requestBuild(true);
        return 1;
    }

    private int enable(CommandContext<CommandSourceStack> c, boolean on) {
        String id = StringArgumentType.getString(c, "id");
        try { String err = plugin.sources().setEnabled(id, on); if (err != null) { say(c, plugin.config().msg("unknown-source", "id", id)); return 0; } }
        catch (IOException e) { say(c, Component.text("could not write sources.yml: " + e.getMessage(), NamedTextColor.RED)); return 0; }
        say(c, plugin.config().msg(on ? "source-enabled" : "source-disabled", "id", SourceRegistry.normalise(id)));
        plugin.requestBuild(true);
        return 1;
    }

    private int priority(CommandContext<CommandSourceStack> c) {
        String id = StringArgumentType.getString(c, "id");
        int n = IntegerArgumentType.getInteger(c, "priority");
        try { String err = plugin.sources().setPriority(id, n); if (err != null) { say(c, plugin.config().msg("unknown-source", "id", id)); return 0; } }
        catch (IOException e) { say(c, Component.text("could not write sources.yml: " + e.getMessage(), NamedTextColor.RED)); return 0; }
        say(c, plugin.config().msg("priority-set", "id", SourceRegistry.normalise(id), "priority", String.valueOf(n)));
        plugin.requestBuild(true);
        return 1;
    }

    private int send(CommandContext<CommandSourceStack> c) {
        String target = StringArgumentType.getString(c, "target");
        if (plugin.built() == null || !plugin.deliveryReady()) { say(c, plugin.config().msg("no-pack")); return 0; }
        if (target.equalsIgnoreCase("all")) { say(c, plugin.config().msg("sent-all", "count", String.valueOf(plugin.delivery().sendAll(true)))); return 1; }
        Player p = Bukkit.getPlayerExact(target);
        if (p == null) { say(c, plugin.config().msg("no-player")); return 0; }
        plugin.delivery().send(p, true);
        say(c, plugin.config().msg("sent-one", "player", p.getName()));
        return 1;
    }

    private int apply(CommandContext<CommandSourceStack> c) {
        if (!(c.getSource().getSender() instanceof Player p)) { say(c, Component.text("Players only.", NamedTextColor.RED)); return 0; }
        if (plugin.built() == null || !plugin.deliveryReady()) { say(c, plugin.config().msg("no-pack")); return 0; }
        plugin.delivery().send(p, false);
        say(c, plugin.config().msg("apply-sent"));
        return 1;
    }

    // ------------------------------------------------------------------ verify

    /** /packcombiner verify: the active zip read back from disk + a real HTTP GET/HEAD of the URL players are given, PASS/FAIL. */
    private int verify(CommandContext<CommandSourceStack> c) {
        CommandSender s = c.getSource().getSender();
        var b = plugin.built();
        if (b == null) { fail(s, "no combined pack built yet"); return 0; }
        raw(s, "Verifying " + b.file().getName() + " ...", NamedTextColor.GOLD);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            List<String> lines = new ArrayList<>();   // "P|text", "W|text", "F|text"
            var r = fi.alavesa.packcombiner.merge.PackVerifier.verify(b.file().toPath(), b.sha1());
            r.passes().forEach(x -> lines.add("P|" + x));
            r.warnings().forEach(x -> lines.add("W|" + x));
            r.failures().forEach(x -> lines.add("F|" + x));
            lines.add("P|size " + r.size() + " bytes, " + r.entries() + " entries");
            // the same URL path a client uses, from this machine
            String mode = plugin.config().httpMode();
            String sha = b.sha1();
            String base = mode.equals("dedicated") ? "http://127.0.0.1:" + plugin.config().httpPort() + "/pack/" : "http://127.0.0.1:" + Bukkit.getPort() + "/packcombiner/";
            if (mode.equals("url")) lines.add("W|delivery is 'url': the file is served by you; the checks above cover the zip itself");
            else {
                try {
                    java.net.http.HttpClient hc = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();
                    var head = hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + sha + ".zip")).method("HEAD", java.net.http.HttpRequest.BodyPublishers.noBody()).timeout(java.time.Duration.ofSeconds(10)).build(), java.net.http.HttpResponse.BodyHandlers.discarding());
                    long cl = head.headers().firstValueAsLong("content-length").orElse(-1);
                    lines.add((head.statusCode() == 200 && cl == r.size() ? "P|" : "F|") + "HEAD " + base + sha.substring(0, 8) + "...: HTTP " + head.statusCode() + ", Content-Length " + cl + " (file " + r.size() + ")");
                    var get = hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + sha + ".zip")).timeout(java.time.Duration.ofSeconds(60)).build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
                    String got = java.util.HexFormat.of().formatHex(md.digest(get.body()));
                    lines.add((get.statusCode() == 200 && got.equals(sha) ? "P|" : "F|") + "GET: HTTP " + get.statusCode() + ", " + get.body().length + " bytes, SHA-1 of the download " + (got.equals(sha) ? "equals the advertised hash" : got + " != " + sha));
                    var stale = hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "0000000000000000000000000000000000000000.zip")).timeout(java.time.Duration.ofSeconds(10)).build(), java.net.http.HttpResponse.BodyHandlers.discarding());
                    lines.add((stale.statusCode() == 404 ? "P|" : "W|") + "a stale hash answers HTTP " + stale.statusCode() + (stale.statusCode() == 404 ? "" : " (expected 404)"));
                } catch (Exception ex) { lines.add("F|HTTP self-test failed: " + ex.getClass().getSimpleName() + ": " + ex.getMessage()); }
            }
            for (String w : plugin.hostWarnings()) lines.add("W|" + w);
            Bukkit.getScheduler().runTask(plugin, () -> {
                int failed = 0;
                for (String l : lines) {
                    String t = l.substring(2);
                    switch (l.charAt(0)) { case 'P' -> ok(s, t); case 'W' -> warn(s, t); default -> { fail(s, t); failed++; } }
                }
                int online = Bukkit.getOnlinePlayers().size(), held = 0;
                for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) if (fi.alavesa.packcombiner.delivery.PushFilter.pipelineNames(p).contains("packcombiner_push_filter")) held++;
                if (online > 0) { if (held == online || !plugin.config().suppressOthers()) ok(s, "push filter installed for " + held + "/" + online + " online player(s)"); else warn(s, "push filter installed for only " + held + "/" + online + " online player(s)"); }
                raw(s, failed == 0 ? "VERIFY: PASS" : "VERIFY: FAIL (" + failed + " problem(s))", failed == 0 ? NamedTextColor.GREEN : NamedTextColor.RED);
            });
        });
        return 1;
    }

    // ------------------------------------------------------------------ doctor

    private int doctor(CommandContext<CommandSourceStack> c) {
        CommandSender s = c.getSource().getSender();
        raw(s, "PackCombiner doctor - checking (network checks run in the background)...", NamedTextColor.GOLD);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> runDoctor(s));
        return 1;
    }

    private void ok(CommandSender s, String m) { raw(s, "[ OK ] " + m, NamedTextColor.GREEN); }
    private void warn(CommandSender s, String m) { raw(s, "[WARN] " + m, NamedTextColor.YELLOW); }
    private void fail(CommandSender s, String m) { raw(s, "[FAIL] " + m, NamedTextColor.RED); }

    private void runDoctor(CommandSender s) {
        var b = plugin.built();
        var cfg = plugin.config();
        // config
        List<String> problems = cfg.validate();
        if (problems.isEmpty()) ok(s, "config files valid"); else for (String p : problems) warn(s, p);
        // pack
        if (b == null) { fail(s, "no combined pack built yet" + (plugin.lastBuild() != null && !plugin.lastBuild().ok() ? ": " + plugin.lastBuild().error() : "")); return; }
        ok(s, "active pack " + b.sha1().substring(0, 10) + ", " + mb(b.file().length()) + " MB, " + b.sources() + " source(s)");
        if (!java.nio.file.Files.isRegularFile(plugin.store().lastKnownGood())) warn(s, "no last_known_good.zip in build/"); else ok(s, "last_known_good.zip present (rollback available)");
        if (b.file().length() > (long) (cfg.rules.getLong("max-size-mb", 245)) << 20) fail(s, "pack is over the size ceiling");
        // pack.mcmeta 97.1
        try (var z = new java.util.zip.ZipFile(b.file())) {
            var e = z.getEntry("pack.mcmeta");
            if (e == null) fail(s, "pack.mcmeta missing");
            else {
                var pack = com.google.gson.JsonParser.parseString(new String(z.getInputStream(e).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonObject("pack");
                String min = String.valueOf(pack.get("min_format")), max = String.valueOf(pack.get("max_format"));
                if (((min.equals("[97,1]") && max.equals("[97,1]")) || (min.equals("97") && max.equals("97") && pack.has("pack_format"))) && !pack.has("supported_formats")) ok(s, "pack.mcmeta declares format 97.1 (min_format " + min + ", max_format " + max + ")");
                else warn(s, "pack.mcmeta declares min_format " + min + " max_format " + max + (pack.has("supported_formats") ? " + supported_formats" : "") + " - not the 26.3 form (97 / [97,1])");
            }
            long shaders = z.stream().filter(x -> x.getName().equals("assets/minecraft/shaders/core/text.vsh")).count();
            if (shaders > 0) {
                String vsh = new String(z.getInputStream(z.getEntry("assets/minecraft/shaders/core/text.vsh")).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                for (String hook : new String[]{"CCTV", "INTERCOM", "RADIO", "SCP079", "SCP049", "SCPACCESS"}) {
                    boolean installed = Bukkit.getPluginManager().isPluginEnabled(hook.equals("SCPACCESS") ? "ScpAccess" : hook.charAt(0) + hook.substring(1).toLowerCase(Locale.ROOT).replace("scp", "SCP"))
                        || Bukkit.getPluginManager().isPluginEnabled(hook) || Bukkit.getPluginManager().isPluginEnabled(hook.equals("SCP079") ? "SCP079" : hook);
                    boolean has = vsh.contains("// ===== " + hook + " BEGIN =====");
                    if (installed && !has) fail(s, hook + " is installed but its text-shader hooks are NOT in the combined pack (its HUD / captions would not draw)");
                    else if (has) ok(s, hook + " text-shader hooks are in the combined pack" + (hook.equals("SCP079") ? " (captions)" : ""));
                }
            }
            if (Bukkit.getPluginManager().isPluginEnabled("SCP079")) {
                boolean inc = z.getEntry("assets/scp079/shaders/include/scp079_text_vertex.glsl") != null;
                if (inc) ok(s, "SCP-079 caption shader include present"); else warn(s, "SCP-079 is installed but assets/scp079/shaders/include/scp079_text_vertex.glsl is not in the pack");
            }
        } catch (Exception e) { fail(s, "cannot read the active pack: " + e.getMessage()); }
        // build report findings
        var lb = plugin.lastBuild();
        if (lb != null && lb.ok()) {
            long glyph = lb.entries().stream().filter(e -> e.type().equals("FONT_GLYPH_COLLISION")).count(), dang = lb.entries().stream().filter(e -> e.type().equals("DANGLING")).count(),
                 shad = lb.entries().stream().filter(e -> e.type().equals("SHADER_CONFLICT")).count(), bad = lb.entries().stream().filter(e -> e.type().equals("QUARANTINED") || e.type().equals("INVALID_JSON")).count();
            if (glyph > 0) fail(s, glyph + " font glyph collision(s) - see /packcombiner conflicts"); else ok(s, "no font glyph collisions");
            if (dang > 0) warn(s, dang + " dangling reference(s) (font/model/post-effect files that are not in the pack)"); else ok(s, "no dangling references");
            if (shad > 0) warn(s, shad + " shader conflict(s)"); else ok(s, "no shader conflicts");
            if (bad > 0) warn(s, bad + " JSON file(s) quarantined or skipped"); else ok(s, "all source JSON valid");
        }
        // delivery
        reachability(s, b);
        // child plugins registered through the service
        Set<String> reg = plugin.sources().registeredIds();
        for (String child : new String[]{"firearms", "superbvehicles", "scp079", "cctv"}) {
            var pl = Bukkit.getPluginManager().getPlugin(child.equals("superbvehicles") ? "SuperbVehicles" : child.equals("scp079") ? "SCP079" : child.equals("cctv") ? "CCTV" : "Firearms");
            if (pl == null || !pl.isEnabled()) { raw(s, "[ -- ] " + child + " is not installed", NamedTextColor.DARK_GRAY); continue; }
            boolean viaService = reg.stream().anyMatch(r -> r.equals(child) || r.startsWith(child + "-") || r.startsWith(child + "/"));
            if (viaService) ok(s, child + " is registered through the PackCombinerService"); else warn(s, child + " is installed but NOT registered through the service (merged through auto-discovery only; update it for live rebuild notifications)");
        }
        // other plugins still holding an HTTP port
        extraPorts(s);
        // hygiene
        Runtime rt = Runtime.getRuntime();
        long used = rt.totalMemory() - rt.freeMemory();
        int threads = (int) Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("packcombiner")).count();
        if (used > rt.maxMemory() * 0.9) warn(s, "heap " + (used >> 20) + "/" + (rt.maxMemory() >> 20) + " MB is above 90%"); else ok(s, "heap " + (used >> 20) + "/" + (rt.maxMemory() >> 20) + " MB");
        ok(s, threads + " PackCombiner worker thread(s), build " + (plugin.building() ? "running" : "idle"));
    }

    private void reachability(CommandSender s, PackCombinerPlugin.Built b) {
        String mode = plugin.config().httpMode();
        try {
            switch (mode) {
                case "same-port" -> {
                    if (!plugin.sameportInstalled()) { fail(s, "same-port delivery is not installed on the Minecraft port" + (plugin.httpProblem().isEmpty() ? "" : ": " + plugin.httpProblem())); return; }
                    int code = head(URI.create("http://127.0.0.1:" + Bukkit.getPort() + "/packcombiner/" + b.sha1() + ".zip"));
                    if (code == 200) ok(s, "same-port download answers HTTP 200 on the Minecraft port " + Bukkit.getPort()); else fail(s, "same-port download answered HTTP " + code + " (another plugin answering on the Minecraft port?)");
                }
                case "dedicated" -> {
                    if (plugin.dedicated() == null || !plugin.dedicated().running()) { fail(s, "dedicated HTTP server is not running" + (plugin.httpProblem().isEmpty() ? "" : ": " + plugin.httpProblem())); return; }
                    int code = head(URI.create("http://127.0.0.1:" + plugin.dedicated().port() + "/health"));
                    if (code == 200) ok(s, "dedicated HTTP /health answers 200 on port " + plugin.dedicated().port() + " (this port must also be open to players)"); else fail(s, "dedicated HTTP /health answered " + code);
                }
                case "url" -> {
                    int code = head(URI.create(plugin.config().externalUrl()));
                    if (code == 200) ok(s, "external URL answers 200"); else fail(s, "external URL answered HTTP " + code + " - upload build/last_known_good.zip there");
                }
                default -> warn(s, "http.yml mode is off: nothing is delivered");
            }
        } catch (Exception e) { fail(s, "delivery check failed: " + e.getMessage()); }
    }

    private static int head(URI uri) throws IOException {
        HttpURLConnection con = (HttpURLConnection) uri.toURL().openConnection();
        con.setRequestMethod("HEAD");
        con.setConnectTimeout(4000);
        con.setReadTimeout(4000);
        try { return con.getResponseCode(); } finally { con.disconnect(); }
    }

    /** Ports near the usual plugin pack ports that accept connections (other plugins hosting their own pack), plus config hints. */
    private void extraPorts(CommandSender s) {
        List<String> open = new ArrayList<>();
        int mc = Bukkit.getPort(), own = plugin.dedicated() == null ? -1 : plugin.dedicated().port();
        for (int port = 25575; port <= 25600; port++) {
            if (port == mc || port == own) continue;
            try (Socket sock = new Socket()) { sock.connect(new InetSocketAddress("127.0.0.1", port), 150); open.add(String.valueOf(port)); } catch (IOException ignored) { }
        }
        List<String> hints = new ArrayList<>();
        for (var pl : Bukkit.getPluginManager().getPlugins()) {
            if (pl == plugin) continue;
            java.io.File cf = new java.io.File(pl.getDataFolder(), "config.yml");
            if (!cf.isFile()) continue;
            try {
                for (String line : java.nio.file.Files.readAllLines(cf.toPath())) {
                    String l = line.strip().toLowerCase(Locale.ROOT);
                    if (l.matches("(mode|delivery)\\s*:\\s*['\"]?(self|http)['\"]?.*") && !l.startsWith("#")) { hints.add(pl.getName() + " (" + line.strip() + ")"); break; }
                }
            } catch (IOException ignored) { }
        }
        if (open.isEmpty() && hints.isEmpty()) ok(s, "no other plugin holds an extra HTTP port (checked 25575-25600 and plugin configs)");
        else {
            if (!open.isEmpty()) warn(s, "port(s) " + String.join(", ", open) + " accept connections on this machine - a plugin may still host its own pack there");
            if (!hints.isEmpty()) warn(s, "plugin config(s) set their own HTTP pack hosting: " + String.join("; ", hints));
        }
    }
}
