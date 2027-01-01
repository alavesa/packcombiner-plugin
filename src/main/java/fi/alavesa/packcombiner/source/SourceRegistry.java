package fi.alavesa.packcombiner.source;

import fi.alavesa.packcombiner.config.PcConfig;
import fi.alavesa.packcombiner.merge.PackSource;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Where the packs come from, in one place. Four routes, merged into one list (an id is used once; earlier route wins):
 * <ol>
 * <li>the PackCombinerService ({@link #register}),</li>
 * <li>sources.yml {@code sources:} entries (any zip or folder, also of plugins that never heard of PackCombiner),</li>
 * <li>the manual-packs/ drop-in folder (and overrides/, always the highest priority),</li>
 * <li>auto-discovery of pack zips in other plugins' data folders.</li>
 * </ol>
 * Priority of an id: {@code priorities:} (set by /packcombiner priority) beats the explicit/manual/registered value, which
 * beats {@code default-priorities:}, which beats {@code auto-priority}. HIGHER wins a clash.
 */
public final class SourceRegistry {
    /** One resolved source. {@code type}: PLUGIN_API, ZIP, FOLDER, MANUAL, OVERRIDES, AUTO. */
    public record Spec(String id, File file, int priority, boolean enabled, boolean required, String type) {
        public boolean exists() { return file != null && file.exists(); }
    }

    private record Registered(String id, File file, int priority) { }

    private static final Pattern PREFIX = Pattern.compile("^(\\d{1,4})[_-](.+)$");
    private final JavaPlugin plugin;
    private final PcConfig cfg;
    private final Map<String, Registered> registered = new ConcurrentHashMap<>();

    public SourceRegistry(JavaPlugin plugin, PcConfig cfg) { this.plugin = plugin; this.cfg = cfg; }

    /** Ids are lower-case with - for spaces and _ for dots (a dot would nest in YAML paths). */
    public static String normalise(String id) { return id.trim().toLowerCase(Locale.ROOT).replace(' ', '-').replace('.', '_'); }

    public void register(String pluginId, File zipOrDir, int priority) { String id = normalise(pluginId); registered.put(id, new Registered(id, zipOrDir, priority)); }
    public void unregister(String pluginId) { registered.remove(normalise(pluginId)); }
    public boolean isRegistered(String id) { return registered.containsKey(normalise(id)); }
    public java.util.Set<String> registeredIds() { return java.util.Set.copyOf(registered.keySet()); }

    // ------------------------------------------------------------------ resolving

    private File resolve(String path) {
        File f = new File(path);
        return f.isAbsolute() ? f : new File(cfg.dir(), path);
    }

    private int priorityOf(String id, Integer explicit, boolean explicitBeatsDefaults) {
        return resolvePriority(section(cfg.sources.getConfigurationSection("priorities")), section(cfg.sources.getConfigurationSection("default-priorities")),
            id, explicit, explicitBeatsDefaults, cfg.sources.getInt("auto-priority", 450));
    }

    private static Map<String, Integer> section(ConfigurationSection s) {
        Map<String, Integer> m = new java.util.HashMap<>();
        if (s != null) for (String k : s.getKeys(false)) if (s.get(k) instanceof Number n) m.put(k, n.intValue());
        return m;
    }

    /**
     * Which priority an id gets: {@code overrides} (set by /packcombiner priority) always win. Then either the explicit value
     * (a sources.yml entry, a manual-packs filename prefix, overrides/) or {@code defaults} (by id, then by the part before a
     * "/") first, depending on {@code explicitBeatsDefaults}: a value an admin wrote down beats the shipped defaults, while the
     * priority a plugin passes to registerSource is only its suggestion and yields to sources.yml's default-priorities.
     */
    public static int resolvePriority(Map<String, Integer> overrides, Map<String, Integer> defaults, String id, Integer explicit, boolean explicitBeatsDefaults, int auto) {
        Integer over = overrides.get(id);
        if (over != null) return over;
        if (explicit != null && explicitBeatsDefaults) return explicit;
        String base = id.contains("/") ? id.substring(0, id.indexOf('/')) : id;
        Integer def = defaults.containsKey(id) ? defaults.get(id) : defaults.get(base);
        if (def != null) return def;
        return explicit != null ? explicit : auto;
    }

    /** Every known source, enabled or not, highest priority first. */
    public List<Spec> all() {
        Map<String, Spec> byId = new LinkedHashMap<>();
        List<String> disabled = cfg.sources.getStringList("disabled").stream().map(SourceRegistry::normalise).toList();

        // 1. service
        for (Registered r : registered.values()) {
            // a plugin may register under its own name AND a sources.yml entry may tune it: the entry only supplies priority/enabled
            byId.put(r.id(), new Spec(r.id(), r.file(), priorityOf(r.id(), r.priority(), false), !disabled.contains(r.id()), false, "PLUGIN_API"));
        }
        // 2. sources.yml
        ConfigurationSection src = cfg.sources.getConfigurationSection("sources");
        if (src != null) for (String key : src.getKeys(false)) {
            ConfigurationSection e = src.getConfigurationSection(key);
            if (e == null) continue;
            String id = normalise(key);
            String type = e.getString("type", "ZIP").toUpperCase(Locale.ROOT);
            boolean enabled = e.getBoolean("enabled", true) && !disabled.contains(id);
            if (type.equals("PLUGIN_API")) {   // tuning of a service-registered id: priority / enabled / required only
                Spec api = byId.get(id);
                int prio = priorityOf(id, e.contains("priority") ? Integer.valueOf(e.getInt("priority")) : api == null ? null : Integer.valueOf(api.priority()), e.contains("priority"));
                if (api != null) byId.put(id, new Spec(id, api.file(), prio, enabled, e.getBoolean("required", false), "PLUGIN_API"));
                else byId.put(id, new Spec(id, null, prio, enabled, e.getBoolean("required", false), "PLUGIN_API"));
                continue;
            }
            String path = e.getString("path", "");
            if (path.isBlank()) continue;
            byId.putIfAbsent(id, new Spec(id, resolve(path), priorityOf(id, e.contains("priority") ? Integer.valueOf(e.getInt("priority")) : null, true), enabled, e.getBoolean("required", false), type));
        }
        // 3. manual-packs/ and overrides/
        File[] manual = cfg.dir("manual-packs").listFiles();
        if (manual != null) {
            Arrays.sort(manual);
            for (File f : manual) {
                String n = f.getName();
                if (n.startsWith(".")) continue;
                if (!(f.isDirectory() || n.toLowerCase(Locale.ROOT).endsWith(".zip"))) continue;
                String stem = f.isFile() ? n.substring(0, n.length() - 4) : n;
                int prio = cfg.sources.getInt("manual-base-priority", 600);
                Integer prefix = prefixPriority(stem);
                if (prefix != null) { prio = prefix; stem = stripPrefix(stem); }
                String id = "manual/" + normalise(stem);
                byId.putIfAbsent(id, new Spec(id, f, priorityOf(id, prio, true), !disabled.contains(id), false, "MANUAL"));
            }
        }
        File overrides = cfg.dir("overrides");
        String[] inside = overrides.list((d, name) -> !name.startsWith("."));
        if (inside != null && inside.length > 0)
            byId.putIfAbsent("overrides", new Spec("overrides", overrides, priorityOf("overrides", cfg.sources.getInt("overrides-priority", 1000), true), !disabled.contains("overrides"), false, "OVERRIDES"));
        // 4. auto-discovery
        if (cfg.autoDiscover()) {
            List<String> exclude = cfg.exclude();
            for (Plugin p : plugin.getServer().getPluginManager().getPlugins()) {
                if (p == plugin || !p.getDataFolder().isDirectory()) continue;
                String name = normalise(p.getName());
                boolean viaService = registered.keySet().stream().anyMatch(r -> r.equals(name) || r.startsWith(name + "-") || r.startsWith(name + "/"));
                if (viaService || byId.containsKey(name)) continue;
                for (File zip : zipsIn(p.getDataFolder(), cfg.discoverDepth())) {
                    String rel = plugin.getDataFolder().getParentFile().toPath().relativize(zip.toPath()).toString().replace(File.separatorChar, '/');
                    if (exclude.stream().anyMatch(rel::contains) || derived(zip.getName()) || !looksLikePack(zip)) continue;
                    String id = name;
                    if (byId.containsKey(id)) id = name + "/" + normalise(zip.getName().replaceFirst("(?i)\\.zip$", ""));
                    byId.putIfAbsent(id, new Spec(id, zip, priorityOf(id, null, false), !disabled.contains(id), false, "AUTO"));
                }
            }
        }
        // never ingest our own output: build/ (merged_*.zip, last_known_good.zip, .tmp), reports/, or anything that is one of those by name
        byId.values().removeIf(sp -> sp.file() != null && selfInclusion(sp.file()));
        List<Spec> out = new ArrayList<>(byId.values());
        out.sort(Comparator.comparingInt(Spec::priority).reversed().thenComparing(Spec::id));
        return out;
    }

    /** Enabled sources whose file exists. */
    public List<Spec> active() { return all().stream().filter(s -> s.enabled() && s.exists()).toList(); }

    /** Changes when a source is added, removed, retuned, or its file is rewritten. */
    public String signature() {
        StringBuilder sb = new StringBuilder();
        for (Spec s : all()) sb.append(s.id()).append('|').append(s.priority()).append('|').append(s.enabled()).append('|').append(s.file() == null ? "-" : s.file().getPath() + ":" + PackSource.signature(s.file())).append(';');
        MergeKey.append(sb, cfg);
        return sb.toString();
    }

    /** The settings that change the merge result also change the signature. */
    private static final class MergeKey {
        static void append(StringBuilder sb, PcConfig cfg) {
            sb.append(cfg.formatMajor()).append('.').append(cfg.formatMinor()).append(cfg.description()).append(cfg.rules.saveToString().hashCode());
        }
    }

    // ------------------------------------------------------------------ discovery helpers

    /** Is this file PackCombiner's own output (or something that would put it inside the pack it is building)? */
    public boolean selfInclusion(File f) {
        String n = f.getName().toLowerCase(Locale.ROOT);
        if (n.startsWith("merged_") || n.equals("last_known_good.zip") || n.endsWith(".tmp") || n.equals("active.json")) return true;
        try {
            java.nio.file.Path own = cfg.dir().toPath().toRealPath(), p = f.toPath().toRealPath();
            for (String sub : new String[]{"build", "reports"}) if (p.startsWith(own.resolve(sub))) return true;
            return p.equals(own);   // the whole PackCombiner folder is never a source
        } catch (IOException | RuntimeException e) { return false; }
    }

    private static List<File> zipsIn(File dir, int depth) {
        List<File> out = new ArrayList<>();
        File[] list = dir.listFiles();
        if (list == null) return out;
        Arrays.sort(list);
        for (File f : list) {
            if (f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".zip")) out.add(f);
            else if (f.isDirectory() && depth > 1) out.addAll(zipsIn(f, depth - 1));
        }
        return out;
    }

    /** "100_base_ui" -> 100; no numeric prefix -> null. */
    public static Integer prefixPriority(String stem) {
        Matcher m = PREFIX.matcher(stem);
        return m.matches() ? Integer.valueOf(m.group(1)) : null;
    }

    /** "100_base_ui" -> "base_ui". */
    public static String stripPrefix(String stem) {
        Matcher m = PREFIX.matcher(stem);
        return m.matches() ? m.group(2) : stem;
    }

    /** Files other tools derive from a plugin's real pack, or leftovers: merging them would double content. */
    static boolean derived(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("served") || n.contains("backup") || n.contains(".bak") || n.contains("-old") || n.contains("prev") || n.contains("tmp") || n.contains("combined") || n.startsWith("packcombiner");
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

    // ------------------------------------------------------------------ editing (the /packcombiner commands)

    /** @return an error message, or null on success */
    public String add(String rawId, String path, Integer priority) throws IOException {
        String id = normalise(rawId);
        if (!id.matches("[a-z0-9_/-]+")) return "ids use a-z 0-9 _ - / only";
        File f = resolve(path);
        if (!f.exists()) return "no such file or folder: " + f.getPath();
        boolean zip = f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".zip");
        if (f.isFile() && !zip) return "not a .zip file: " + f.getName();
        if (zip && !looksLikePack(f)) return f.getName() + " has no pack.mcmeta or assets/ - not a resource pack";
        String base = "sources." + id;
        cfg.sources.set(base + ".type", zip ? "ZIP" : "FOLDER");
        cfg.sources.set(base + ".path", path);
        cfg.sources.set(base + ".priority", priority == null ? cfg.sources.getInt("manual-base-priority", 600) : priority);
        cfg.sources.set(base + ".enabled", true);
        cfg.sources.set(base + ".required", false);
        cfg.saveSources();
        return null;
    }

    public String remove(String rawId) throws IOException {
        String id = normalise(rawId);
        boolean found = false;
        ConfigurationSection src = cfg.sources.getConfigurationSection("sources");
        if (src != null) for (String k : src.getKeys(false)) if (normalise(k).equals(id)) { cfg.sources.set("sources." + k, null); found = true; }
        if (!found) return id + " is not in sources.yml (service, drop-in and auto sources are removed by disabling them or deleting their file)";
        cfg.sources.set("priorities." + id, null);
        setDisabled(id, false);
        cfg.saveSources();
        return null;
    }

    public String setEnabled(String rawId, boolean enabled) throws IOException {
        String id = normalise(rawId);
        if (all().stream().noneMatch(s -> s.id().equals(id))) return "unknown source " + id + " (see /packcombiner list)";
        setDisabled(id, !enabled);
        ConfigurationSection src = cfg.sources.getConfigurationSection("sources");
        if (src != null) for (String k : src.getKeys(false)) if (normalise(k).equals(id)) cfg.sources.set("sources." + k + ".enabled", enabled);
        cfg.saveSources();
        return null;
    }

    public String setPriority(String rawId, int priority) throws IOException {
        String id = normalise(rawId);
        if (all().stream().noneMatch(s -> s.id().equals(id))) return "unknown source " + id + " (see /packcombiner list)";
        cfg.sources.set("priorities." + id, priority);
        cfg.saveSources();
        return null;
    }

    private void setDisabled(String id, boolean disabled) {
        List<String> l = new ArrayList<>(cfg.sources.getStringList("disabled").stream().map(SourceRegistry::normalise).toList());
        l.remove(id);
        if (disabled) l.add(id);
        cfg.sources.set("disabled", l);
    }
}
