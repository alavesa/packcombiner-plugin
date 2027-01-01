package fi.alavesa.packcombiner.optimize;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import fi.alavesa.packcombiner.build.BuildProgress;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The optimisation passes, run on the merged file map between the merge and the zip. Every pass is lossless for what the
 * game loads, switchable in optimize.yml, and leaves protected files byte for byte alone:
 * <ol>
 * <li>JSON/.mcmeta minification</li>
 * <li>PNG: ancillary chunks stripped, smallest of palette/gray/RGB/RGBA, verified pixel-identical by the tests</li>
 * <li>content-hash deduplication of custom-namespace textures and sounds, with every reference rewritten (a group is only
 *     touched when ALL of its references are in places this class can rewrite: model textures, font files, sounds.json)</li>
 * <li>reachability: which models, textures and sounds nothing reaches (reported; removed only with tree-shake: prune)</li>
 * <li>audit: texture size guard, ogg sizes/channels/duplicates, top files, per-source and per-type sizes</li>
 * </ol>
 */
public final class PackOptimizer {
    private PackOptimizer() { }

    private static final Gson COMPACT = new GsonBuilder().disableHtmlEscaping().create();
    private static final Pattern QUOTED = Pattern.compile("\"([^\"\\\\\\n]{1,300})\"");
    private static final Pattern ASSET = Pattern.compile("assets/([^/]+)/(.+)");

    public static SizeReport run(Map<String, byte[]> files, Map<String, String> origin, OptimizeConfig cfg, BuildProgress progress, Consumer<String> warn) {
        SizeReport rep = new SizeReport();
        for (byte[] b : files.values()) rep.mergedBytes += b.length;
        Map<String, Long> beforeType = new HashMap<>();
        for (var e : files.entrySet()) { beforeType.merge(ext(e.getKey()), (long) e.getValue().length, Long::sum); }
        ForkJoinPool pool = new ForkJoinPool(Math.max(1, cfg.threads()));
        try {
            if (cfg.enabled() && cfg.minifyJson()) { stage(progress, "optimize: json minify", files.size()); minify(files, cfg, rep, pool, progress); }
            if (cfg.enabled() && cfg.png()) { stage(progress, "optimize: png", files.size()); png(files, cfg, rep, pool, progress, origin); }
            if (cfg.enabled() && cfg.dedupe()) { stage(progress, "optimize: dedupe", files.size()); dedupe(files, cfg, rep, pool, progress, warn); }
            if (cfg.enabled() && cfg.treeShake() != OptimizeConfig.TreeShake.OFF) { stage(progress, "optimize: reachability", files.size()); reachability(files, cfg, rep, warn); }
            if (cfg.enabled() && cfg.audit()) { stage(progress, "optimize: audit", files.size()); audit(files, origin, cfg, rep); }
        } finally { pool.shutdown(); }
        Map<String, long[]> types = rep.perType;
        for (var e : files.entrySet()) {
            String t = ext(e.getKey());
            long[] v = types.computeIfAbsent(t, k -> new long[4]);
            v[0]++; v[2] += e.getValue().length;
            rep.optimizedBytes += e.getValue().length;
            rep.finalPerSource.merge(origin.getOrDefault(e.getKey(), "(merged)"), (long) e.getValue().length, Long::sum);
        }
        for (var e : beforeType.entrySet()) types.computeIfAbsent(e.getKey(), k -> new long[4])[1] = e.getValue();
        files.entrySet().stream().sorted((a, b) -> Integer.compare(b.getValue().length, a.getValue().length)).limit(20)
            .forEach(e -> rep.top.add(new SizeReport.FileSize(e.getKey(), e.getValue().length, origin.getOrDefault(e.getKey(), "(merged)"))));
        return rep;
    }

    private static void stage(BuildProgress p, String name, long total) { if (p != null) p.stage(name, total); }
    private static void tick(BuildProgress p) { if (p != null) p.tick(); }

    static String ext(String path) {
        int dot = path.lastIndexOf('.'), slash = path.lastIndexOf('/');
        if (dot < 0 || dot < slash) return "(none)";
        String e = path.substring(dot + 1).toLowerCase(Locale.ROOT);
        return e.equals("vsh") || e.equals("fsh") || e.equals("glsl") ? "shader" : e;
    }

    private static <T> void parallel(ForkJoinPool pool, List<T> items, Consumer<T> body) {
        try { pool.submit(() -> items.parallelStream().forEach(body)).get(); }
        catch (Exception e) { throw new IllegalStateException("optimiser worker failed: " + e, e); }
    }

    // ------------------------------------------------------------------ 1. json

    private static void minify(Map<String, byte[]> files, OptimizeConfig cfg, SizeReport rep, ForkJoinPool pool, BuildProgress progress) {
        List<String> paths = new ArrayList<>();
        for (String p : files.keySet()) if ((p.endsWith(".json") || p.endsWith(".mcmeta")) && !cfg.isProtected(p)) paths.add(p);
        ConcurrentHashMap<String, byte[]> changed = new ConcurrentHashMap<>();
        AtomicLong saved = new AtomicLong();
        parallel(pool, paths, p -> {
            byte[] in = files.get(p);
            try {
                String text = new String(in, StandardCharsets.UTF_8);
                if (text.startsWith("﻿")) text = text.substring(1);
                JsonElement e = JsonParser.parseString(text);
                byte[] out = COMPACT.toJson(e).getBytes(StandardCharsets.UTF_8);
                if (out.length < in.length) { changed.put(p, out); saved.addAndGet(in.length - out.length); }
            } catch (RuntimeException ex) { /* not valid JSON: the integrity check reports it, the bytes stay */ }
            tick(progress);
        });
        files.putAll(changed);
        rep.jsonFiles = changed.size();
        rep.jsonSaved = saved.get();
    }

    // ------------------------------------------------------------------ 2. png

    /** Bump when the encoder changes: cached results of an older encoder are not used. */
    private static final String PNG_ENCODER_VERSION = "e2";

    private static void png(Map<String, byte[]> files, OptimizeConfig cfg, SizeReport rep, ForkJoinPool pool, BuildProgress progress, Map<String, String> origin) {
        List<String> paths = new ArrayList<>();
        for (String p : files.keySet()) if (p.endsWith(".png")) paths.add(p);
        rep.pngFiles = paths.size();
        ConcurrentHashMap<String, byte[]> changed = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<SizeReport.Texture> large = new ConcurrentLinkedQueue<>();
        AtomicLong saved = new AtomicLong(), prot = new AtomicLong(), anim = new AtomicLong(), unsupported = new AtomicLong(), down = new AtomicLong();
        AtomicLong hits = new AtomicLong(), stripped = new AtomicLong(), budget = new AtomicLong(), tooBig = new AtomicLong();
        // results are cached by SHA-256 of the input and the settings that change the result: a texture that did not change is never decoded again
        java.nio.file.Path cache = cfg.cacheDir();
        String tag = Integer.toHexString((PNG_ENCODER_VERSION + cfg.maxTextureSize() + cfg.downscale() + FULL_ENCODE + cfg.pngMaxPixels()).hashCode());
        if (cache != null) try { java.nio.file.Files.createDirectories(cache); } catch (java.io.IOException e) { cache = null; }
        final java.nio.file.Path cacheDir = cache;
        Set<String> used = java.util.concurrent.ConcurrentHashMap.newKeySet();
        long deadline = cfg.pngTimeBudgetSeconds() <= 0 ? Long.MAX_VALUE : System.nanoTime() + cfg.pngTimeBudgetSeconds() * 1_000_000_000L;
        parallel(pool, paths, p -> {
            byte[] in = files.get(p);
            int[] dim = PngCodec.dimensions(in);
            if (dim != null && (dim[0] > cfg.maxTextureSize() || dim[1] > cfg.maxTextureSize())) large.add(new SizeReport.Texture(p, dim[0], dim[1], in.length, origin.getOrDefault(p, "(merged)")));
            if (cfg.isProtected(p)) { prot.incrementAndGet(); tick(progress); return; }
            if (cfg.pngSkipAnimated() && files.containsKey(p + ".mcmeta")) { anim.incrementAndGet(); tick(progress); return; }
            String key = cacheDir == null ? null : sha256(in) + "-" + tag;
            if (key != null) {
                used.add(key);
                try {
                    java.nio.file.Path hit = cacheDir.resolve(key + ".png");
                    if (java.nio.file.Files.isRegularFile(hit)) { byte[] out = java.nio.file.Files.readAllBytes(hit); if (out.length < in.length) { changed.put(p, out); saved.addAndGet(in.length - out.length); } hits.incrementAndGet(); tick(progress); return; }
                    if (java.nio.file.Files.isRegularFile(cacheDir.resolve(key + ".same"))) { hits.incrementAndGet(); tick(progress); return; }
                } catch (java.io.IOException ignored) { /* a broken cache entry is just a miss */ }
            }
            if (System.nanoTime() > deadline) { budget.incrementAndGet(); tick(progress); return; }   // over the build's time budget: copied unchanged, reported
            byte[] result = in;
            if (dim != null && (long) dim[0] * dim[1] > cfg.pngMaxPixels()) { tooBig.incrementAndGet(); result = PngCodec.stripAncillary(in); }
            else {
                PngCodec.Image img = PngCodec.decode(in);
                if (img == null) { unsupported.incrementAndGet(); result = PngCodec.stripAncillary(in); }   // 16-bit / interlaced: exact, just without the extra chunks
                else {
                    if (cfg.downscale() && dim != null) { PngCodec.Image small = downscale(img, cfg.maxTextureSize()); if (small != null) { img = small; down.incrementAndGet(); } }
                    PngCodec.Encoded enc = PngCodec.encodeBest(img, in);
                    if (enc.kind().equals("stripped")) stripped.incrementAndGet();
                    result = enc.bytes();
                }
            }
            if (result.length < in.length) { changed.put(p, result); saved.addAndGet(in.length - result.length); }
            if (key != null) {
                try {
                    boolean better = result.length < in.length;
                    java.nio.file.Path tmp = cacheDir.resolve(key + (better ? ".png" : ".same") + ".tmp" + Thread.currentThread().threadId());
                    java.nio.file.Files.write(tmp, better ? result : new byte[0]);
                    java.nio.file.Files.move(tmp, cacheDir.resolve(key + (better ? ".png" : ".same")), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.io.IOException ignored) { /* the cache is an optimisation only */ }
            }
            tick(progress);
        });
        files.putAll(changed);
        rep.pngChanged = changed.size();
        rep.pngSaved = saved.get();
        rep.pngSkippedProtected = prot.get();
        rep.pngSkippedAnimated = anim.get();
        rep.pngUnsupported = unsupported.get();
        rep.pngDownscaled = down.get();
        rep.pngCacheHits = hits.get();
        rep.pngStripped = stripped.get();
        rep.pngTooBig = tooBig.get();
        rep.pngBudgetSkipped = budget.get();
        if (budget.get() > 0) rep.notes.add("png time budget of " + cfg.pngTimeBudgetSeconds() + " s exceeded: " + budget.get() + " texture(s) were copied unchanged this build (their results are cached as far as they got; the next build continues)");
        if (cacheDir != null) pruneCache(cacheDir, used);
        List<SizeReport.Texture> l = new ArrayList<>(large);
        l.sort(Comparator.comparingLong(SizeReport.Texture::bytes).reversed());
        rep.largeTextures.addAll(l.subList(0, Math.min(20, l.size())));
    }

    private static final int FULL_ENCODE = PngCodec.FULL_ENCODE_MAX_PIXELS;

    /** Cache entries of textures that are no longer in the pack go after two weeks (never while in use). */
    private static void pruneCache(java.nio.file.Path dir, Set<String> used) {
        try (var list = java.nio.file.Files.list(dir)) {
            long old = System.currentTimeMillis() - 14L * 24 * 3600 * 1000;
            for (java.nio.file.Path f : (Iterable<java.nio.file.Path>) list::iterator) {
                String n = f.getFileName().toString();
                String key = n.endsWith(".png") ? n.substring(0, n.length() - 4) : n.endsWith(".same") ? n.substring(0, n.length() - 5) : null;
                if (key == null) { if (n.contains(".tmp") && f.toFile().lastModified() < System.currentTimeMillis() - 3600_000) java.nio.file.Files.deleteIfExists(f); continue; }
                if (!used.contains(key) && f.toFile().lastModified() < old) java.nio.file.Files.deleteIfExists(f);
            }
        } catch (java.io.IOException ignored) { }
    }

    /** Box-filter by the smallest integer factor that fits; null when the size is fine or the factor does not divide evenly. */
    static PngCodec.Image downscale(PngCodec.Image img, int max) {
        int w = img.width(), h = img.height();
        if (w <= max && h <= max) return null;
        int f = (int) Math.ceil(Math.max(w, h) / (double) max);
        if (w % f != 0 || h % f != 0) return null;
        int nw = w / f, nh = h / f;
        int[] out = new int[nw * nh];
        for (int y = 0; y < nh; y++) for (int x = 0; x < nw; x++) {
            long a = 0, r = 0, g = 0, b = 0;
            for (int dy = 0; dy < f; dy++) for (int dx = 0; dx < f; dx++) { int p = img.argb()[(y * f + dy) * w + x * f + dx]; a += p >>> 24; r += (p >> 16) & 0xff; g += (p >> 8) & 0xff; b += p & 0xff; }
            int n = f * f;
            out[y * nw + x] = (int) (a / n) << 24 | (int) (r / n) << 16 | (int) (g / n) << 8 | (int) (b / n);
        }
        return new PngCodec.Image(nw, nh, out, img.originalColorType(), img.originalDepth());
    }

    // ------------------------------------------------------------------ 3. dedupe

    /** A duplicate candidate: where it is and the ids it is known by in JSON. */
    private record Cand(String path, String ns, String textureId, String fontId, String soundId) { }

    private static void dedupe(Map<String, byte[]> files, OptimizeConfig cfg, SizeReport rep, ForkJoinPool pool, BuildProgress progress, Consumer<String> warn) {
        Map<String, List<String>> byHash = new HashMap<>();
        for (var e : files.entrySet()) {
            String p = e.getKey();
            Matcher m = ASSET.matcher(p);
            if (!m.matches() || m.group(1).equals("minecraft") || cfg.isProtected(p)) continue;
            String rest = m.group(2);
            boolean tex = rest.startsWith("textures/") && rest.endsWith(".png") && !rest.startsWith("textures/gui/") && !files.containsKey(p + ".mcmeta");
            boolean snd = rest.startsWith("sounds/") && rest.endsWith(".ogg");
            if (!tex && !snd) continue;
            byHash.computeIfAbsent(sha256(e.getValue()), k -> new ArrayList<>()).add(p);
        }
        Map<String, Cand> byId = new HashMap<>();
        Map<String, List<String>> groups = new HashMap<>();
        for (var g : byHash.entrySet()) {
            if (g.getValue().size() < 2) continue;
            groups.put(g.getKey(), g.getValue());
            for (String p : g.getValue()) {
                Matcher m = ASSET.matcher(p);
                m.matches();
                String ns = m.group(1), rest = m.group(2);
                Cand c;
                if (rest.startsWith("textures/")) { String name = rest.substring("textures/".length(), rest.length() - 4); c = new Cand(p, ns, ns + ":" + name, ns + ":" + name + ".png", null); }
                else { String name = rest.substring("sounds/".length(), rest.length() - 4); c = new Cand(p, ns, null, null, ns + ":" + name); }
                for (String id : new String[]{c.textureId, c.fontId, c.soundId}) if (id != null) byId.put(id, c);
            }
        }
        if (groups.isEmpty()) return;
        // where is each candidate mentioned? A cheap text scan finds the JSON files that contain a candidate id at all; only those are parsed.
        // References are understood STRUCTURALLY: model "textures" values, bitmap font "file"s and sounds.json sound names can be rewritten
        // exactly; a model id in an item definition or a model's "parent" that happens to equal a texture id is not a texture reference.
        ConcurrentHashMap<String, java.util.Queue<String[]>> mentions = new ConcurrentHashMap<>();   // path -> {jsonPath, kind or UNSUPPORTED, string}; written by parallel workers
        List<String> jsons = new ArrayList<>();
        for (String p : files.keySet()) if (p.endsWith(".json") || p.endsWith(".mcmeta")) jsons.add(p);
        parallel(pool, jsons, jp -> {
            Matcher nm = ASSET.matcher(jp);
            boolean isAsset = nm.matches();
            String kind = !isAsset ? "other" : kindOf(nm.group(2)), owner = isAsset ? nm.group(1) : "";
            if (kind.equals("skip")) { tick(progress); return; }
            String text = new String(files.get(jp), StandardCharsets.UTF_8);
            boolean any = false;
            Matcher q = QUOTED.matcher(text);
            while (q.find() && !any) any = lookup(byId, q.group(1), kind, owner) != null;
            if (!any) { tick(progress); return; }
            if (kind.equals("model") || kind.equals("font") || kind.equals("sound")) {
                try {
                    JsonElement root = JsonParser.parseString(text);
                    visit(kind, root, owner, v -> {
                        Cand c = lookup(byId, v, kind, owner);
                        if (c != null && supports(kind, c, v)) mentions.computeIfAbsent(c.path, k -> new java.util.concurrent.ConcurrentLinkedQueue<>()).add(new String[]{jp, kind, v});
                        return v;
                    });
                    // a candidate string somewhere else in the file (not a texture/file/name value) is not a texture reference
                } catch (RuntimeException ex) {
                    Matcher q2 = QUOTED.matcher(text);
                    while (q2.find()) { Cand c = lookup(byId, q2.group(1), kind, owner); if (c != null) mentions.computeIfAbsent(c.path, k -> new java.util.concurrent.ConcurrentLinkedQueue<>()).add(new String[]{jp, "UNSUPPORTED", q2.group(1)}); }
                }
            } else {
                Matcher q2 = QUOTED.matcher(text);   // atlases, particles, equipment, post effects...: a mention here cannot be rewritten, so the group stays as it is
                while (q2.find()) { Cand c = lookup(byId, q2.group(1), kind, owner); if (c != null) mentions.computeIfAbsent(c.path, k -> new java.util.concurrent.ConcurrentLinkedQueue<>()).add(new String[]{jp, "UNSUPPORTED", q2.group(1)}); }
            }
            tick(progress);
        });
        Map<String, Map<String, String>> perJson = new HashMap<>();
        Set<String> remove = new HashSet<>();
        for (List<String> g : groups.values()) {
            List<String> ok = new ArrayList<>();
            for (String p : g) {
                java.util.Queue<String[]> ms = mentions.get(p);
                if (ms == null || ms.isEmpty()) continue;   // nothing known refers to it: it may be used by path (implicit), leave it
                boolean all = true;
                for (String[] m : ms) if (m[1].equals("UNSUPPORTED")) { all = false; break; }
                if (all) ok.add(p);
            }
            if (ok.size() < 2) { rep.dedupeGroupsSkipped++; continue; }
            ok.sort(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
            String canon = ok.get(0);
            Cand cc = byId.values().stream().filter(c -> c.path.equals(canon)).findFirst().orElseThrow();
            for (int i = 1; i < ok.size(); i++) {
                String dup = ok.get(i);
                Cand dc = byId.values().stream().filter(c -> c.path.equals(dup)).findFirst().orElseThrow();
                for (String[] m : mentions.get(dup)) {
                    String replacement = m[1].equals("font") ? cc.fontId : m[1].equals("sound") ? (m[2].indexOf(':') < 0 && dc.ns.equals(cc.ns) ? cc.soundId.substring(cc.soundId.indexOf(':') + 1) : cc.soundId) : cc.textureId;
                    perJson.computeIfAbsent(m[0], k -> new HashMap<>()).put(m[2], replacement);
                }
                remove.add(dup);
                rep.dedupeFiles++;
                rep.dedupeSaved += files.get(dup).length;
            }
        }
        for (var e : perJson.entrySet()) {
            String jp = e.getKey();
            Matcher nm = ASSET.matcher(jp);
            nm.matches();
            String kind = kindOf(nm.group(2)), owner = nm.group(1);
            JsonElement root = JsonParser.parseString(new String(files.get(jp), StandardCharsets.UTF_8));
            Map<String, String> map = e.getValue();
            visit(kind, root, owner, v -> map.getOrDefault(v, v));
            files.put(jp, COMPACT.toJson(root).getBytes(StandardCharsets.UTF_8));
        }
        for (String p : remove) files.remove(p);
    }

    /** The candidate a reference string names, or null. Sound names without a namespace belong to the namespace of their sounds.json. */
    private static Cand lookup(Map<String, Cand> byId, String s, String kind, String owner) {
        Cand c = byId.get(s);
        if (c == null && kind.equals("sound") && s.indexOf(':') < 0) c = byId.get(owner + ":" + s);
        return c;
    }

    /** Is {@code v}, found in a file of this kind, a reference of the form that names candidate {@code c} (and can be rewritten)? */
    private static boolean supports(String kind, Cand c, String v) {
        return switch (kind) {
            case "model" -> v.equals(c.textureId);
            case "font" -> v.equals(c.fontId);
            case "sound" -> c.soundId != null && (v.equals(c.soundId) || v.equals(c.soundId.substring(c.soundId.indexOf(':') + 1)));
            default -> false;
        };
    }

    /** Calls {@code f} for every texture / bitmap-file / sound-name string of the file and stores what it returns (structurally: a model's "parent" is never touched). */
    private static void visit(String kind, JsonElement root, String owner, java.util.function.UnaryOperator<String> f) {
        if (!root.isJsonObject()) return;
        JsonObject o = root.getAsJsonObject();
        switch (kind) {
            case "model" -> {
                if (o.has("textures") && o.get("textures").isJsonObject()) {
                    JsonObject t = o.getAsJsonObject("textures");
                    for (String k : new ArrayList<>(t.keySet())) if (t.get(k).isJsonPrimitive() && t.get(k).getAsJsonPrimitive().isString()) t.addProperty(k, f.apply(t.get(k).getAsString()));
                }
            }
            case "font" -> {
                if (o.has("providers") && o.get("providers").isJsonArray()) for (JsonElement el : o.getAsJsonArray("providers")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject p = el.getAsJsonObject();
                    if (p.has("type") && p.get("type").getAsString().endsWith("bitmap") && p.has("file") && p.get("file").isJsonPrimitive()) p.addProperty("file", f.apply(p.get("file").getAsString()));
                }
            }
            case "sound" -> {
                for (var ev : o.entrySet()) {
                    if (!ev.getValue().isJsonObject() || !ev.getValue().getAsJsonObject().has("sounds") || !ev.getValue().getAsJsonObject().get("sounds").isJsonArray()) continue;
                    JsonArray arr = ev.getValue().getAsJsonObject().getAsJsonArray("sounds");
                    for (int i = 0; i < arr.size(); i++) {
                        JsonElement s = arr.get(i);
                        if (s.isJsonPrimitive()) arr.set(i, new com.google.gson.JsonPrimitive(f.apply(s.getAsString())));
                        else if (s.isJsonObject() && s.getAsJsonObject().has("name") && !"event".equals(s.getAsJsonObject().has("type") ? s.getAsJsonObject().get("type").getAsString() : "")) s.getAsJsonObject().addProperty("name", f.apply(s.getAsJsonObject().get("name").getAsString()));
                    }
                }
            }
            default -> { }
        }
    }

    private static String kindOf(String rest) {
        if (rest.startsWith("models/")) return "model";
        if (rest.startsWith("font/")) return "font";
        if (rest.equals("sounds.json")) return "sound";
        if (rest.startsWith("items/") || rest.startsWith("blockstates/") || rest.startsWith("lang/")) return "skip";   // their strings are model ids / text, never texture references
        return "other";
    }

    // ------------------------------------------------------------------ 4. reachability

    private static void reachability(Map<String, byte[]> files, OptimizeConfig cfg, SizeReport rep, Consumer<String> warn) {
        Set<String> live = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        List<String> assetTextures = new ArrayList<>();
        for (String p : files.keySet()) {
            Matcher m = ASSET.matcher(p);
            if (!m.matches()) { live.add(p); continue; }
            String rest = m.group(2);
            boolean shakeable = !m.group(1).equals("minecraft") && ((rest.startsWith("models/") && rest.endsWith(".json")) || (rest.startsWith("textures/") && !rest.startsWith("textures/gui/")) || (rest.startsWith("sounds/") && rest.endsWith(".ogg")));
            if (shakeable) { if (rest.startsWith("textures/")) assetTextures.add(p); continue; }
            if (live.add(p) && p.endsWith(".json")) queue.add(p);   // entrypoints and everything not shakeable: their references are followed
            else if (live.contains(p) && (p.endsWith(".vsh") || p.endsWith(".fsh") || p.endsWith(".glsl"))) queue.add(p);
        }
        // atlas directory sources make whole texture folders live
        List<String> atlasDirs = new ArrayList<>();
        for (var e : files.entrySet()) {
            if (!e.getKey().contains("/atlases/") || !e.getKey().endsWith(".json")) continue;
            try {
                JsonElement root = JsonParser.parseString(new String(e.getValue(), StandardCharsets.UTF_8));
                if (root.isJsonObject() && root.getAsJsonObject().has("sources")) for (JsonElement s : root.getAsJsonObject().getAsJsonArray("sources")) {
                    JsonObject so = s.isJsonObject() ? s.getAsJsonObject() : null;
                    String type = so != null && so.has("type") ? so.get("type").getAsString() : "";
                    if (so != null && so.has("source") && (type.equals("directory") || type.equals("minecraft:directory")))
                        atlasDirs.add("textures/" + s.getAsJsonObject().get("source").getAsString() + "/");
                }
            } catch (RuntimeException ignored) { }
        }
        for (String t : assetTextures) for (String d : atlasDirs) if (t.contains("/" + d)) { if (live.add(t)) queue.add(t); break; }
        while (!queue.isEmpty()) {
            String p = queue.poll();
            Matcher pm = ASSET.matcher(p);
            String fileNs = pm.matches() ? pm.group(1) : "minecraft";
            boolean isText = p.endsWith(".json") || p.endsWith(".mcmeta") || p.endsWith(".vsh") || p.endsWith(".fsh") || p.endsWith(".glsl");
            if (!isText) continue;
            String text = new String(files.get(p), StandardCharsets.UTF_8);
            Matcher q = QUOTED.matcher(text);
            while (q.find()) for (String target : resolve(q.group(1), fileNs, files)) if (live.add(target)) queue.add(target);
            if (!p.endsWith(".json")) { Matcher inc = Pattern.compile("#include\\s*<([^>]+)>").matcher(text); while (inc.find()) for (String target : resolve(inc.group(1), fileNs, files)) if (live.add(target)) queue.add(target); }
        }
        List<String> dead = new ArrayList<>();
        for (String p : files.keySet()) if (!live.contains(p) && !cfg.isProtected(p)) dead.add(p);
        // a texture's animation sidecar lives and dies with it
        dead.removeIf(p -> p.endsWith(".mcmeta") && live.contains(p.substring(0, p.length() - 7)));
        java.util.Collections.sort(dead);
        for (String p : dead) { rep.unreferencedFiles++; rep.unreferencedBytes += files.get(p).length; }
        for (String p : dead.subList(0, Math.min(25, dead.size()))) rep.unreferencedSample.add(p + "  (" + files.get(p).length / 1024 + " KB)");
        if (cfg.treeShake() == OptimizeConfig.TreeShake.PRUNE) { for (String p : dead) files.remove(p); rep.prunedFiles = dead.size(); }
    }

    /** The files a quoted string / include may name, as pack paths that exist. */
    private static List<String> resolve(String s, String fileNs, Map<String, byte[]> files) {
        if (s.isEmpty() || s.startsWith("#") || s.length() > 200) return List.of();
        String ns = fileNs, name = s;
        int c = s.indexOf(':');
        if (c >= 0) { ns = s.substring(0, c); name = s.substring(c + 1); }
        if (!ns.matches("[a-z0-9_.-]+") || name.isEmpty() || name.startsWith("/")) return List.of();
        String base = "assets/" + ns + "/";
        List<String> out = new ArrayList<>(4);
        for (String cand : new String[]{base + "models/" + name + ".json", base + "textures/" + name + ".png", base + "textures/" + name, base + "sounds/" + name + ".ogg", base + "shaders/include/" + name}) {
            if (files.containsKey(cand)) out.add(cand);
            if (files.containsKey(cand + ".mcmeta") && cand.endsWith(".png")) out.add(cand + ".mcmeta");
        }
        return out;
    }

    // ------------------------------------------------------------------ 5. audit

    private static void audit(Map<String, byte[]> files, Map<String, String> origin, OptimizeConfig cfg, SizeReport rep) {
        Map<String, String> seen = new HashMap<>();
        for (var e : files.entrySet()) {
            if (!e.getKey().endsWith(".ogg")) continue;
            byte[] b = e.getValue();
            rep.audioFiles++;
            rep.audioBytes += b.length;
            OggInfo info = OggInfo.parse(b);
            if (info != null && info.channels() > 1) rep.audioStereo++;
            String h = sha256(b);
            if (seen.putIfAbsent(h, e.getKey()) != null) { rep.audioDuplicateFiles++; rep.audioDuplicateBytes += b.length; }
            if (b.length > cfg.oggWarnBytes()) rep.audioBig.add(new SizeReport.Audio(e.getKey(), b.length, info == null ? 0 : info.channels(), info == null ? 0 : info.sampleRate(), info == null ? 0 : info.nominalBitrate(), origin.getOrDefault(e.getKey(), "(merged)")));
        }
        rep.audioBig.sort(Comparator.comparingLong(SizeReport.Audio::bytes).reversed());
        while (rep.audioBig.size() > 20) rep.audioBig.remove(rep.audioBig.size() - 1);
    }

    static String sha256(byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

}
