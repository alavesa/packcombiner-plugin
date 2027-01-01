package fi.alavesa.packcombiner.config;

import fi.alavesa.packcombiner.merge.MergeRules;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The six config files of plugins/PackCombiner/. Each is copied from the jar on first run (with its comments) and read
 * with a default for every key, so a missing or wrong value never stops the plugin: {@link #validate} lists what it
 * replaced. Only sources.yml is ever rewritten by the plugin (by the add/remove/enable/disable/priority commands).
 */
public final class PcConfig {
    public static final String[] FILES = {"config.yml", "http.yml", "sources.yml", "merge-rules.yml", "optimize.yml", "delivery.yml", "messages.yml"};

    private final JavaPlugin plugin;
    public YamlConfiguration main, http, sources, rules, optimize, delivery, messages;
    private YamlConfiguration messageDefaults;
    private static final MiniMessage MM = MiniMessage.miniMessage();

    public PcConfig(JavaPlugin plugin) { this.plugin = plugin; }

    public File dir() { return plugin.getDataFolder(); }
    public File dir(String sub) { File f = new File(plugin.getDataFolder(), sub); f.mkdirs(); return f; }

    /** Create missing files and folders, load everything; returns the problems found (each already replaced by its default). */
    public List<String> load() {
        dir().mkdirs();
        // a 0.1.0 config.yml (delivery: at the root, no pack: section) is kept as a backup and replaced
        File old = new File(dir(), "config.yml");
        if (old.isFile()) {
            YamlConfiguration probe = YamlConfiguration.loadConfiguration(old);
            if (probe.contains("delivery") && !probe.contains("pack")) {
                try { Files.move(old.toPath(), new File(dir(), "config.yml.0.1.bak").toPath(), StandardCopyOption.REPLACE_EXISTING); plugin.getLogger().warning("config.yml is the 0.1.0 layout: saved as config.yml.0.1.bak, the six 0.2.0 files are created (priorities now: HIGHER wins)."); }
                catch (IOException e) { plugin.getLogger().warning("could not back up the 0.1.0 config.yml: " + e.getMessage()); }
            }
        }
        for (String f : FILES) if (!new File(dir(), f).exists()) plugin.saveResource(f, false);
        for (String d : new String[]{"manual-packs", "overrides", "build", "reports"}) dir(d);
        main = read("config.yml");
        http = read("http.yml");
        sources = read("sources.yml");
        rules = read("merge-rules.yml");
        optimize = read("optimize.yml");
        delivery = read("delivery.yml");
        messages = read("messages.yml");
        try (var in = plugin.getResource("messages.yml")) { messageDefaults = in == null ? new YamlConfiguration() : YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)); }
        catch (IOException e) { messageDefaults = new YamlConfiguration(); }
        return validate();
    }

    private YamlConfiguration read(String name) {
        File f = new File(dir(), name);
        YamlConfiguration y = new YamlConfiguration();
        try { y.load(f); }
        catch (Exception e) {
            plugin.getLogger().severe(name + " is not valid YAML (" + e.getMessage().split("\n")[0] + ") - using its defaults for this run; fix or delete the file.");
            try (var in = plugin.getResource(name)) { if (in != null) y.loadFromString(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)); } catch (Exception ignored) { }
        }
        return y;
    }

    // ------------------------------------------------------------------ typed access

    public int formatMajor() { return list2(main, "pack.format", 0, 97); }
    public int formatMinor() { return list2(main, "pack.format", 1, 1); }
    private static int list2(YamlConfiguration y, String key, int i, int def) {
        List<?> l = y.getList(key);
        if (l != null && l.size() == 2 && l.get(i) instanceof Number n) return n.intValue();
        return def;
    }
    public String description() { return main.getString("pack.description", "PackCombiner"); }
    public int debounceTicks() { return Math.max(1, main.getInt("build.debounce-ticks", 30)); }
    public int checkSeconds() { return Math.max(1, main.getInt("build.check-seconds", 5)); }
    public int firstBuildDelayTicks() { return Math.max(1, main.getInt("build.first-build-delay-ticks", 60)); }
    public int keepBuilds() { return Math.max(1, main.getInt("build.keep-builds", 3)); }
    public boolean autoDiscover() { return main.getBoolean("build.auto-discover", true); }
    public int discoverDepth() { return Math.min(4, Math.max(1, main.getInt("build.discover-depth", 2))); }
    public List<String> exclude() { return main.getStringList("build.exclude"); }
    public boolean debug() { return main.getBoolean("logging.debug", false); }

    public String httpMode() { return http.getString("mode", "same-port").toLowerCase(Locale.ROOT).trim(); }
    public String publicUrl() { return trimSlash(http.getString("public-url", "")); }
    public String publicHost() { return http.getString("public-host", ""); }
    public String externalUrl() { return http.getString("external-url", ""); }
    public int httpPort() { return http.getInt("port", 25581); }

    public String sendPhase() { return delivery.getString("send-phase", "CONFIGURATION").toUpperCase(Locale.ROOT).trim(); }
    public int joinDelayTicks() { return Math.max(0, delivery.getInt("join-delay-ticks", 0)); }
    public boolean required() { return delivery.getBoolean("required", false); }
    public String prompt() { return delivery.getString("prompt", ""); }
    public boolean kickOnFailure() { return delivery.getBoolean("kick-on-failure", true); }
    public int kickGraceTicks() { return Math.max(0, delivery.getInt("kick-grace-ticks", 20)); }
    public String bypassPermission() { return delivery.getString("bypass-permission", "packcombiner.bypass"); }
    public boolean suppressOthers() { return delivery.getBoolean("suppress-other-packs", true); }
    public List<String> allowThrough() { return delivery.getStringList("allow-through"); }
    public boolean mirrorStatus() { return delivery.getBoolean("mirror-status", true); }
    public int retryAttempts() { return Math.max(0, delivery.getInt("retry-attempts", 1)); }
    public int retryDelayTicks() { return Math.max(1, delivery.getInt("retry-delay-ticks", 100)); }
    public int configWaitSeconds() { return Math.max(0, delivery.getInt("config-phase-wait-seconds", 0)); }

    /** The merge engine's settings from merge-rules.yml and config.yml. */
    public MergeRules mergeRules() {
        MergeRules d = MergeRules.defaults();
        MergeRules.ShaderPolicy sp = parse(MergeRules.ShaderPolicy.class, rules.getString("shader-policy", "BLOCK_MERGE"), d.shaderPolicy());
        MergeRules.SoundsPolicy so = parse(MergeRules.SoundsPolicy.class, rules.getString("sounds-policy", "APPEND_SOUNDS_ARRAY"), d.soundsPolicy());
        MergeRules.InvalidJson ij = parse(MergeRules.InvalidJson.class, rules.getString("on-invalid-json", "QUARANTINE_FILE"), d.onInvalidJson());
        Map<String, String> pins = new LinkedHashMap<>();
        var sec = rules.getConfigurationSection("shader-pins");
        if (sec != null) for (String k : sec.getKeys(false)) pins.put(k, String.valueOf(sec.get(k)).toLowerCase(Locale.ROOT));
        long max = Math.min(MergeRules.MAX_SIZE_CEILING, Math.max(1, rules.getLong("max-size-mb", 245)) << 20);
        Set<String> stored = new java.util.HashSet<>();
        for (String e : rules.getStringList("stored-extensions")) stored.add(e.toLowerCase(Locale.ROOT).replace(".", ""));
        if (!rules.contains("stored-extensions")) stored = d.storedExtensions();
        MergeRules.UnmergeableShader us = parse(MergeRules.UnmergeableShader.class, rules.getString("on-unmergeable-shader", "PRIORITY"), MergeRules.UnmergeableShader.PRIORITY);
        MergeRules.ShaderCheckPolicy sc = parse(MergeRules.ShaderCheckPolicy.class, rules.getString("shader-check", "WARN"), MergeRules.ShaderCheckPolicy.WARN);
        Map<String, String> owners = new LinkedHashMap<>();
        var osec = rules.getConfigurationSection("namespace-owners");
        if (osec != null) for (String k : osec.getKeys(false)) owners.put(k, String.valueOf(osec.get(k)));
        return new MergeRules(description(), formatMajor(), formatMinor(), Math.max(0, main.getInt("pack.legacy-pack-format", 97)), sp, pins, so, ij, rules.getStringList("exclude-globs"), max, stored,
            rules.getBoolean("namespace-ownership", true), owners, us, sc);
    }

    /** optimize.yml as plain values (every key has a default). */
    public fi.alavesa.packcombiner.optimize.OptimizeConfig optimizeConfig() {
        var d = fi.alavesa.packcombiner.optimize.OptimizeConfig.defaults();
        int threads = optimize.getInt("threads", 0);
        if (threads <= 0) threads = d.threads();
        List<String> prot = optimize.contains("protected") ? optimize.getStringList("protected") : d.protectedGlobs();
        return new fi.alavesa.packcombiner.optimize.OptimizeConfig(optimize.getBoolean("enabled", true), optimize.getBoolean("minify-json", true), optimize.getBoolean("png.enabled", true),
            optimize.getBoolean("png.skip-animated", true), optimize.getBoolean("dedupe", true),
            fi.alavesa.packcombiner.optimize.OptimizeConfig.parseTreeShake(optimize.getString("tree-shake", "REPORT"), fi.alavesa.packcombiner.optimize.OptimizeConfig.TreeShake.REPORT),
            optimize.getBoolean("audit", true), Math.max(16, optimize.getInt("png.max-texture-size", 512)), optimize.getBoolean("png.downscale", false), prot,
            Math.max(1, optimize.getLong("ogg-warn-kb", 500)) * 1024L, Math.min(9, Math.max(1, optimize.getInt("zip.text-level", 9))), Math.min(9, Math.max(1, optimize.getInt("zip.binary-level", 6))),
            optimize.getBoolean("zip.store-incompressible", true), Math.min(16, threads), Math.min(9, Math.max(1, optimize.getInt("zip.text-level-large", 6))), Math.max(1000, optimize.getInt("zip.large-pack-files", 30000)),
            Math.max(4096, optimize.getInt("png.max-pixels", 2097152)), Math.max(0, optimize.getInt("png.time-budget-seconds", 60)), optimize.getBoolean("png.cache", true) ? dir("build").toPath().resolve("opt-cache") : null);
    }

    /** sources.yml exclude-files: source id -> globs of files of that source left out of the build. */
    public Map<String, List<String>> excludeFiles() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        var sec = sources.getConfigurationSection("exclude-files");
        if (sec != null) for (String k : sec.getKeys(false)) out.put(k.toLowerCase(Locale.ROOT), sec.getStringList(k));
        return out;
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String s, E def) {
        try { return Enum.valueOf(type, s.trim().toUpperCase(Locale.ROOT).replace('-', '_')); } catch (RuntimeException e) { return def; }
    }

    private static String trimSlash(String s) { s = s == null ? "" : s.trim(); while (s.endsWith("/")) s = s.substring(0, s.length() - 1); return s; }

    /** What was wrong in the files (each value falls back to its default). */
    public List<String> validate() {
        List<String> p = new ArrayList<>();
        List<?> fmt = main.getList("pack.format");
        if (fmt == null || fmt.size() != 2 || !(fmt.get(0) instanceof Number) || !(fmt.get(1) instanceof Number)) p.add("config.yml pack.format must be [major, minor], e.g. [97, 1]; using [97, 1]");
        if (!Set.of("same-port", "dedicated", "url", "off").contains(httpMode())) p.add("http.yml mode '" + httpMode() + "' is not same-port, dedicated, url or off; using same-port");
        if (httpPort() < 1 || httpPort() > 65535) p.add("http.yml port " + httpPort() + " is out of range");
        if (http.getInt("threads", 4) < 1 || http.getInt("threads", 4) > 64) p.add("http.yml threads must be 1-64");
        if (httpMode().equals("url") && externalUrl().isBlank()) p.add("http.yml mode url needs external-url");
        if (!Set.of("CONFIGURATION", "JOIN").contains(sendPhase())) p.add("delivery.yml send-phase '" + sendPhase() + "' is not CONFIGURATION or JOIN; using CONFIGURATION");
        for (String[] e : new String[][]{{"shader-policy", "BLOCK_MERGE|PRIORITY"}, {"sounds-policy", "HIGHEST_PRIORITY_WINS|APPEND_SOUNDS_ARRAY"}, {"on-invalid-json", "QUARANTINE_FILE|SKIP_SOURCE"}}) {
            String v = rules.getString(e[0], "");
            if (!v.isEmpty() && !List.of(e[1].split("\\|")).contains(v.trim().toUpperCase(Locale.ROOT).replace('-', '_'))) p.add("merge-rules.yml " + e[0] + " '" + v + "' is not one of " + e[1] + "; using the default");
        }
        if (rules.getLong("max-size-mb", 245) > 250) p.add("merge-rules.yml max-size-mb is above Minecraft's 250 MB limit; capped at 250");
        var prio = sources.getConfigurationSection("priorities");
        if (prio != null) for (String k : prio.getKeys(false)) if (!(prio.get(k) instanceof Number)) p.add("sources.yml priorities." + k + " is not a number");
        return p;
    }

    // ------------------------------------------------------------------ messages

    /** A messages.yml entry as a component; {@code {name}} style placeholders are given as name,value pairs. */
    public Component msg(String key, String... pairs) {
        String raw = messages.getString(key, messageDefaults.getString(key, "<red>[missing message " + key + "]"));
        List<TagResolver> r = new ArrayList<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) r.add(Placeholder.unparsed(pairs[i], pairs[i + 1]));
        return MM.deserialize(raw, r.toArray(new TagResolver[0]));
    }

    public Component prefixed(String key, String... pairs) { return msg("prefix").append(msg(key, pairs)); }

    public Component promptComponent() { String p = prompt(); return p == null || p.isBlank() ? null : MM.deserialize(p); }

    public void saveSources() throws IOException { sources.save(new File(dir(), "sources.yml")); }
}
