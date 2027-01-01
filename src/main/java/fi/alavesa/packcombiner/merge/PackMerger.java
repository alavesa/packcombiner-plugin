package fi.alavesa.packcombiner.merge;

import com.google.gson.Gson;
import fi.alavesa.packcombiner.build.BuildProgress;
import fi.alavesa.packcombiner.optimize.OptimizeConfig;
import fi.alavesa.packcombiner.optimize.PackOptimizer;
import fi.alavesa.packcombiner.optimize.SizeReport;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Combines any number of packs into one. Files only one pack has are copied; identical files are written once; files
 * several have are merged by type ({@link JsonMerge}, {@link ShaderMerge}, {@link FontGlyphs}) or, when there is no
 * sensible union (a texture, a model body), the pack with the HIGHER priority number wins and the report says so.
 * The output is deterministic (sorted, fixed timestamps), so the same inputs always give the same sha1.
 */
public final class PackMerger {
    /**
     * One line of the build report. {@code type}: MERGED, CONFLICT, SHADER_CONFLICT, SHADER_PIN, FONT_GLYPH_COLLISION,
     * SOUND_COLLISION, QUARANTINED, INVALID_JSON, DANGLING.
     */
    public record Entry(String type, String path, String detail, List<String> sources) {
        public String line() {
            return switch (type) {
                case "MERGED" -> "merged  " + path + "  <- " + String.join(", ", sources) + (detail.isEmpty() ? "" : "  (" + detail + ")");
                case "CONFLICT" -> "conflict  " + path + "  " + detail;
                default -> detail;
            };
        }
    }

    /**
     * @param zip      the pack bytes, or null when it was streamed to a file ({@link #mergeToFile})
     * @param conflicts files where nothing could be merged and the higher priority won (incl. shader conflicts)
     */
    public record Result(byte[] zip, String sha1, long sizeBytes, int files, int merged, int conflicts, List<String> warnings,
                         List<String> report, List<Entry> entries, List<String> sourceIds, SizeReport size) { }

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Pattern ASSET = Pattern.compile("assets/([^/]+)/(.+)");
    private static final Pattern VALID_NS = Pattern.compile("[a-z0-9_.-]+"), VALID_PATH = Pattern.compile("[a-z0-9_./-]+");

    private final MergeRules rules;
    private OptimizeConfig opt = OptimizeConfig.off();
    private BuildProgress progress = new BuildProgress();
    private int workers = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));

    public PackMerger(MergeRules rules) { this.rules = rules; }

    /** Test/default convenience: format {@code major}.1. */
    public PackMerger(int major, String description) {
        MergeRules d = MergeRules.defaults();
        this.rules = new MergeRules(description, major, 1, d.legacyPackFormat(), d.shaderPolicy(), d.shaderPins(), d.soundsPolicy(), d.onInvalidJson(), d.excludeGlobs(), d.maxSizeBytes(), d.storedExtensions());
    }

    public PackMerger optimize(OptimizeConfig c) { this.opt = c; this.workers = Math.max(1, c.threads()); return this; }
    public PackMerger progress(BuildProgress p) { this.progress = p; return this; }

    public MergeRules rules() { return rules; }

    public Result merge(List<PackSource> sources) throws IOException {
        Prepared p = prepare(sources);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Counted c = new Counted(bytes);
        zip(p, c);
        check(c.count);
        return result(p, bytes.toByteArray(), c);
    }

    /** Same, but the zip is streamed to {@code tmpFile} (never held in memory); the caller moves it into place. */
    public Result mergeToFile(List<PackSource> sources, Path tmpFile) throws IOException {
        Prepared p = prepare(sources);
        Counted c;
        try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(tmpFile), 1 << 16)) {
            c = new Counted(os);
            zip(p, c);
        }
        try { check(c.count); } catch (IllegalStateException e) { Files.deleteIfExists(tmpFile); throw e; }
        return result(p, null, c);
    }

    private void zip(Prepared p, OutputStream os) throws IOException {
        progress.stage("writing zip", p.out.size());
        Map<String, long[]> compressed = new HashMap<>();
        // level 9 on 100k+ small files costs ~20 s for ~3 % of the json: very large packs use level 6 (optimize.yml zip.text-level-large)
        int textLevel = p.out.size() > opt.largePackFiles() ? Math.min(opt.textLevel(), opt.textLevelLarge()) : opt.textLevel();
        ZipPacker.write(p.out, os, textLevel, opt.binaryLevel(), opt.storeIncompressible(), compressed);
        for (var e : compressed.entrySet()) p.size.perType.computeIfAbsent(e.getKey(), k -> new long[4])[3] = e.getValue()[0];
    }

    private void check(long size) {
        long ceiling = Math.min(rules.maxSizeBytes(), MergeRules.MAX_SIZE_CEILING);
        if (size > ceiling) throw new IllegalStateException("the combined pack is " + (size >> 20) + " MB, over the " + (ceiling >> 20) + " MB ceiling (merge-rules.yml max-size-mb; Minecraft refuses packs over 250 MB)");
    }

    private Result result(Prepared p, byte[] zip, Counted c) {
        progress.done();
        p.size.zipBytes = c.count;
        p.size.stageMillis.putAll(progress.timings());
        List<String> report = new ArrayList<>();
        for (Entry e : p.entries) report.add(e.line());
        return new Result(zip, c.sha1(), c.count, p.out.size(), p.merged, p.conflicts, p.warnings, report, p.entries, p.sourceIds, p.size);
    }

    // ------------------------------------------------------------------ the merge

    private record Hit(String source, byte[] data) { }
    private record Prepared(Map<String, byte[]> out, List<Entry> entries, List<String> warnings, List<String> sourceIds, int merged, int conflicts, SizeReport size) { }

    private Prepared prepare(List<PackSource> sources) { return prepare(sources, new HashSet<>(), new ArrayList<>()); }

    private Prepared prepare(List<PackSource> sources, Set<String> dropped, List<String> carried) {
        List<String> warnings = new ArrayList<>(carried);
        List<Entry> entries = new ArrayList<>();
        List<PackSource> ordered = new ArrayList<>(sources);
        ordered.removeIf(s -> dropped.contains(s.id()));
        // highest priority first = the one that wins; ties alphabetical so the result never depends on discovery order
        ordered.sort(Comparator.comparingInt(PackSource::priority).reversed().thenComparing(PackSource::id));
        long totalFiles = 0;
        for (PackSource s : ordered) totalFiles += s.files().size();
        progress.stage("checking json", totalFiles);
        ordered = PackIntegrityValidator.checkSources(ordered, rules, entries, warnings::add, progress, workers);

        // ---- namespace ownership: a source named like a namespace (or listed in namespace-owners) owns it; copies of its files in
        // other packs (RP Engine carries a copy of Firearms' pack) are ignored instead of merged file by file
        progress.stage("namespace ownership", totalFiles);
        Map<String, Set<String>> ownersOf = new HashMap<>();
        Map<String, Integer> ignored = new TreeMap<>();   // "source|ns" -> files
        Set<String> ids = new HashSet<>();
        for (PackSource s : ordered) ids.add(s.id());
        Map<String, List<Hit>> byPath = new HashMap<>(Math.max(16, (int) totalFiles * 2));
        for (PackSource s : ordered) {
            for (Map.Entry<String, byte[]> e : s.files().entrySet()) {
                String path = e.getKey();
                if (rules.excluded(path)) continue;
                if (rules.namespaceOwnership() && path.startsWith("assets/")) {
                    int slash = path.indexOf('/', 7);
                    if (slash > 0) {
                        String ns = path.substring(7, slash);
                        Set<String> owners = ownersOf.computeIfAbsent(ns, k -> owners(k, ids));
                        if (!owners.isEmpty() && !owners.contains(s.id())) { ignored.merge(s.id() + "|" + ns, 1, Integer::sum); continue; }
                    }
                }
                byPath.computeIfAbsent(path, k -> new ArrayList<>(2)).add(new Hit(s.id(), e.getValue()));
            }
            progress.tick(s.files().size());
        }
        for (var e : ignored.entrySet()) {
            String[] sn = e.getKey().split("\\|");
            String owner = String.join(", ", ownersOf.get(sn[1]));
            String msg = "[OWNERSHIP] " + sn[0] + ": " + String.format(Locale.ROOT, "%,d", e.getValue()) + " file(s) of namespace " + sn[1] + " ignored, they belong to " + owner;
            entries.add(new Entry("OWNERSHIP", "assets/" + sn[1] + "/", msg, List.of(sn[0])));
            warnings.add(msg);
        }

        List<String> keys = new ArrayList<>(byPath.keySet());
        Collections.sort(keys);
        progress.stage("merging", keys.size());
        Map<String, byte[]> out = new HashMap<>(keys.size() * 2);
        Map<String, String> origin = new HashMap<>(keys.size() * 2);
        Set<String> shaderLosers = new HashSet<>();
        List<String> unmergeable = new ArrayList<>();
        int badNames = 0, merged = 0, conflicts = 0;
        String badExample = "";
        for (String path : keys) {
            List<Hit> hits = byPath.get(path);
            progress.tick();
            if (path.equals("pack.mcmeta")) continue;
            if (path.startsWith("assets/") && !validName(path)) { if (badNames++ == 0) badExample = path; }
            if (hits.size() == 1 || allEqual(hits)) { out.put(path, hits.get(0).data); origin.put(path, hits.get(0).source); continue; }
            if (path.equals("pack.png")) { out.put(path, hits.get(0).data); origin.put(path, hits.get(0).source); continue; }
            List<String> from = hits.stream().map(Hit::source).toList();
            String pin = rules.shaderPins().get(path);
            if (pin != null) {
                Hit pinned = hits.stream().filter(h -> h.source.equals(pin)).findFirst().orElse(null);
                if (pinned != null) {
                    out.put(path, pinned.data);
                    origin.put(path, pinned.source);
                    entries.add(new Entry("SHADER_PIN", path, "[SHADER CONFLICT] " + path + ": pinned to " + pin + " (also in: " + String.join(", ", from) + ")", from));
                    continue;
                }
            }
            String kind = kind(path);
            boolean shaderPath = path.contains("/shaders/");
            Consumer<String> warn = m -> warnings.add(path + ": " + m);
            byte[] mergedBytes = null;
            try {
                mergedBytes = switch (kind) {
                    case "json-lang", "json-atlas", "json-item", "json-model", "json-blockstate" -> mergeJson(kind, hits, warn);
                    case "json-font" -> mergeFont(path, hits, entries, warnings);
                    case "json-sounds" -> mergeSounds(path, hits, entries);
                    case "shader" -> rules.shaderPolicy() == MergeRules.ShaderPolicy.PRIORITY ? null : mergeShader(path, hits, warnings::add);
                    default -> null;
                };
            } catch (RuntimeException ex) {
                warnings.add(path + ": could not merge (" + ex.getMessage() + "), " + hits.get(0).source + "'s copy kept");
            }
            origin.put(path, hits.get(0).source);
            if (mergedBytes != null) {
                out.put(path, mergedBytes);
                merged++;
                entries.add(new Entry("MERGED", path, kind, from));
            } else {
                out.put(path, hits.get(0).data);
                conflicts++;
                String detail = "kept " + hits.get(0).source + "'s copy, ignored: " + String.join(", ", from.subList(1, from.size()));
                if (shaderPath) {
                    String msg = "[SHADER CONFLICT] " + path + ": " + detail + (kind.equals("shader") && rules.shaderPolicy() == MergeRules.ShaderPolicy.BLOCK_MERGE ? " (no NAME BEGIN/END blocks to merge)" : "");
                    entries.add(new Entry("SHADER_CONFLICT", path, msg, from));
                    warnings.add(msg);
                    unmergeable.add(msg);
                    shaderLosers.addAll(from.subList(1, from.size()));
                } else if (path.contains("/post_effect/")) {
                    // post effects are namespaced per plugin (cctv:, firearms:, ...) so two packs only clash on a VANILLA one; the
                    // chain of passes of two packs cannot be rewired safely, so the higher priority pack's effect wins, loudly
                    String msg = "[POST-EFFECT CONFLICT] " + path + ": " + detail;
                    entries.add(new Entry("CONFLICT", path, msg, from));
                    warnings.add(msg);
                } else entries.add(new Entry("CONFLICT", path, detail, from));
            }
        }
        if (!unmergeable.isEmpty()) {
            switch (rules.onUnmergeableShader()) {
                case ABORT_BUILD -> throw new IllegalStateException(unmergeable.size() + " shader file(s) clash and cannot be merged (merge-rules.yml on-unmergeable-shader: abort-build); first: " + unmergeable.get(0));
                case ABORT_SOURCE -> {
                    Set<String> losers = new HashSet<>(shaderLosers);
                    losers.removeAll(dropped);
                    if (!losers.isEmpty() && losers.size() < ordered.size()) {
                        dropped.addAll(losers);
                        List<String> again = new ArrayList<>(carried);
                        again.add("[SHADER CONFLICT] dropped source(s) " + losers + " because their shader files clash with a higher priority pack and cannot be merged (on-unmergeable-shader: abort-source)");
                        return prepare(sources, dropped, again);
                    }
                }
                default -> { }
            }
        }
        if (badNames > 0) warnings.add(badNames + " file(s) under assets/ have names Minecraft ignores, e.g. " + badExample + " (only a-z 0-9 _ . - and / are allowed)");
        out.put("pack.mcmeta", mcmeta(ordered).getBytes(StandardCharsets.UTF_8));
        origin.put("pack.mcmeta", "(generated)");

        progress.stage("shader check", out.size());
        List<String> problems = ShaderCheck.check(out);
        for (String pr : problems) { entries.add(new Entry("SHADER_CHECK", "", "[SHADER CHECK] " + pr, List.of())); warnings.add("[SHADER CHECK] " + pr); }
        if (!problems.isEmpty() && rules.shaderCheck() == MergeRules.ShaderCheckPolicy.ABORT_BUILD)
            throw new IllegalStateException(problems.size() + " merged shader problem(s) (merge-rules.yml shader-check: abort-build); first: " + problems.get(0));

        SizeReport size = PackOptimizer.run(out, origin, opt, progress, warnings::add);
        for (PackSource s : sources) {
            if (dropped.contains(s.id())) continue;
            size.rawPerSource.put(s.id(), s.raw());
            size.rawInputBytes += s.raw();
            for (String a : s.skipped()) size.archivesSkipped.add(s.id() + ": " + a);
        }
        if (!size.archivesSkipped.isEmpty()) warnings.add("[BLOAT] " + size.archivesSkipped.size() + " archive/backup file(s) inside source packs were left out, e.g. " + size.archivesSkipped.get(0));

        progress.stage("integrity audit", out.size());
        for (String d : PackIntegrityValidator.dangling(out)) { entries.add(new Entry("DANGLING", d.substring(0, d.indexOf(':')), "[DANGLING REFERENCE] " + d, List.of())); warnings.add("[DANGLING REFERENCE] " + d); }
        return new Prepared(out, ReportAggregator.aggregate(entries), warnings, ordered.stream().map(PackSource::id).toList(), merged, conflicts, size);
    }

    /** The sources that own namespace {@code ns}: the configured owner, else every source named {@code ns} or {@code ns-...}. */
    private Set<String> owners(String ns, Set<String> ids) {
        String cfg = rules.namespaceOwners().get(ns);
        if (cfg != null && ids.contains(cfg.toLowerCase(Locale.ROOT))) return Set.of(cfg.toLowerCase(Locale.ROOT));
        Set<String> out = new HashSet<>();
        for (String id : ids) if (id.equals(ns) || id.startsWith(ns + "-") || id.startsWith(ns + "/")) out.add(id);
        return out;
    }

    private static boolean allEqual(List<Hit> hits) {
        for (int i = 1; i < hits.size(); i++) if (!Arrays.equals(hits.get(0).data, hits.get(i).data)) return false;
        return true;
    }

    private static boolean validName(String path) {
        var m = ASSET.matcher(path);
        return m.matches() && VALID_NS.matcher(m.group(1)).matches() && VALID_PATH.matcher(m.group(2)).matches();
    }

    static String kind(String path) {
        var m = ASSET.matcher(path);
        if (m.matches()) {
            String rest = m.group(2);
            if (rest.equals("sounds.json")) return "json-sounds";
            if (rest.endsWith(".json")) {
                if (rest.startsWith("lang/")) return "json-lang";
                if (rest.startsWith("font/")) return "json-font";
                if (rest.startsWith("atlases/")) return "json-atlas";
                if (rest.startsWith("items/")) return "json-item";
                if (rest.startsWith("models/")) return "json-model";
                if (rest.startsWith("blockstates/")) return "json-blockstate";
            }
            if (rest.startsWith("shaders/") && (rest.endsWith(".vsh") || rest.endsWith(".fsh"))) return "shader";
        }
        return "other";
    }

    private static byte[] mergeJson(String kind, List<Hit> hits, Consumer<String> warn) {
        JsonObject acc = parse(hits.get(0));
        for (int i = 1; i < hits.size(); i++) {
            JsonObject next = parse(hits.get(i));
            String pair = hits.get(0).source + " vs " + hits.get(i).source;
            acc = switch (kind) {
                case "json-lang" -> JsonMerge.lang(acc, next, m -> warn.accept(pair + ": " + m));
                case "json-atlas" -> JsonMerge.atlas(acc, next);
                case "json-item" -> JsonMerge.itemDefinition(acc, next, warn);
                case "json-model" -> JsonMerge.model(acc, next, warn);
                default -> JsonMerge.blockstate(acc, next, warn);
            };
        }
        return GSON.toJson(acc).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] mergeFont(String path, List<Hit> hits, List<Entry> entries, List<String> warnings) {
        Map<String, JsonObject> bySource = new LinkedHashMap<>();
        for (Hit h : hits) bySource.put(h.source, parse(h));
        for (FontGlyphs.Collision c : FontGlyphs.collisions(bySource)) {
            String msg = c.describe(path);
            entries.add(new Entry("FONT_GLYPH_COLLISION", path, msg, List.of(c.sourceA(), c.sourceB())));
            warnings.add(msg);
        }
        JsonObject acc = null;
        for (JsonObject o : bySource.values()) acc = acc == null ? o.deepCopy() : JsonMerge.font(acc, o);
        return GSON.toJson(acc).getBytes(StandardCharsets.UTF_8);
    }

    private byte[] mergeSounds(String path, List<Hit> hits, List<Entry> entries) {
        JsonObject acc = parse(hits.get(0));
        List<String> keys = new ArrayList<>();
        for (int i = 1; i < hits.size(); i++) acc = JsonMerge.sounds(acc, parse(hits.get(i)), rules.soundsPolicy(), keys::add);
        if (!keys.isEmpty()) entries.add(new Entry("SOUND_COLLISION", path, "[SOUND COLLISION] " + path + ": " + keys.stream().distinct().count() + " event(s) defined by several packs ("
            + String.join(", ", keys.stream().distinct().limit(6).toList()) + (keys.stream().distinct().count() > 6 ? ", ..." : "") + "), policy " + rules.soundsPolicy(), hits.stream().map(Hit::source).toList()));
        return GSON.toJson(acc).getBytes(StandardCharsets.UTF_8);
    }

    private static JsonObject parse(Hit h) {
        JsonElement e = JsonParser.parseString(PackSource.text(h.data));
        if (!e.isJsonObject()) throw new IllegalArgumentException(h.source + "'s file is not a JSON object");
        return e.getAsJsonObject();
    }

    private static byte[] mergeShader(String path, List<Hit> hits, Consumer<String> warn) {
        List<ShaderMerge.Candidate> c = new ArrayList<>();
        for (Hit h : hits) c.add(new ShaderMerge.Candidate(h.source, PackSource.text(h.data).replace("\r\n", "\n")));
        String merged = ShaderMerge.merge(path, c, warn);
        return merged == null ? null : merged.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * pack.mcmeta for the target format. Default (legacy-pack-format > 0): the form every client-verified plugin pack uses,
     * pack_format plus integer min_format/max_format. legacy-pack-format 0: min_format/max_format as [major, minor] arrays
     * (also loads on a 26.3 client, verified on a real one), no pack_format.
     */
    String mcmeta(List<PackSource> ordered) {
        JsonObject root = new JsonObject(), pack = new JsonObject();
        pack.addProperty("description", rules.description());
        if (rules.legacyPackFormat() > 0) {
            pack.addProperty("pack_format", rules.legacyPackFormat());
            pack.addProperty("min_format", rules.formatMajor());
            pack.addProperty("max_format", rules.formatMajor());
        } else {
            for (String k : new String[]{"min_format", "max_format"}) {
                JsonArray f = new JsonArray();
                f.add(rules.formatMajor());
                f.add(rules.formatMinor());
                pack.add(k, f);
            }
        }
        root.add("pack", pack);
        JsonObject language = new JsonObject();
        for (PackSource s : ordered) {
            byte[] raw = s.files().get("pack.mcmeta");
            if (raw == null) continue;
            try {
                JsonObject o = JsonParser.parseString(PackSource.text(raw)).getAsJsonObject();
                if (o.has("language") && o.get("language").isJsonObject()) for (var e : o.getAsJsonObject("language").entrySet()) if (!language.has(e.getKey())) language.add(e.getKey(), e.getValue());
            } catch (RuntimeException ignored) { }
        }
        if (!language.entrySet().isEmpty()) root.add("language", language);
        return GSON.toJson(root);
    }

    // ------------------------------------------------------------------ zip

    /** Counts bytes and hashes them on the way through, so a 200 MB pack is never held twice. */
    private static final class Counted extends FilterOutputStream {
        private final MessageDigest md;
        long count;
        Counted(OutputStream out) {
            super(out);
            try { md = MessageDigest.getInstance("SHA-1"); } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }
        @Override public void write(int b) throws IOException { out.write(b); md.update((byte) b); count++; }
        @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); md.update(b, off, len); count += len; }
        String sha1() { return HexFormat.of().formatHex(md.digest()); }
        @Override public void close() throws IOException { flush(); }   // the caller owns the underlying stream
    }
}
