package fi.alavesa.packcombiner.merge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Combines any number of packs into one. Files only one pack has are copied; identical files are written once; files
 * both have are merged by type ({@link JsonMerge}, {@link ShaderMerge}) or, when there is no sensible union (a
 * texture, a model body), the pack with the lower {@code priority} number wins and the report says so.
 * The output is deterministic (sorted, fixed timestamps), so the same inputs always give the same sha1 and players do
 * not re-download an unchanged pack.
 */
public final class PackMerger {
    /** @param zip the pack bytes; @param sha1 of {@code zip}; @param report human-readable lines (also written to merge-report.txt) */
    public record Result(byte[] zip, String sha1, int files, int merged, int conflicts, List<String> warnings, List<String> report) { }

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Pattern ASSET = Pattern.compile("assets/([^/]+)/(.+)");
    private static final Pattern VALID_NS = Pattern.compile("[a-z0-9_.-]+"), VALID_PATH = Pattern.compile("[a-z0-9_./-]+");

    private final int format;
    private final String description;

    public PackMerger(int format, String description) { this.format = format; this.description = description; }

    public Result merge(List<PackSource> sources) throws IOException {
        List<PackSource> ordered = new ArrayList<>(sources);
        ordered.sort(Comparator.comparingInt(PackSource::priority));
        List<String> warnings = new ArrayList<>(), report = new ArrayList<>();
        int[] counts = new int[2];   // merged, conflicts
        Map<String, List<Hit>> byPath = new TreeMap<>();
        for (PackSource s : ordered) for (Map.Entry<String, byte[]> e : s.files().entrySet()) byPath.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(new Hit(s.id(), e.getValue()));

        Map<String, byte[]> out = new TreeMap<>();
        int badNames = 0;
        String badExample = "";
        for (Map.Entry<String, List<Hit>> e : byPath.entrySet()) {
            String path = e.getKey();
            List<Hit> hits = e.getValue();
            if (path.equals("pack.mcmeta")) continue;
            if (path.startsWith("assets/") && !validName(path)) { if (badNames++ == 0) badExample = path; }
            if (hits.size() == 1 || allEqual(hits)) { out.put(path, hits.get(0).data); continue; }
            if (path.equals("pack.png")) { out.put(path, hits.get(0).data); continue; }
            String from = String.join(", ", hits.stream().map(Hit::source).toList());
            java.util.function.Consumer<String> warn = m -> warnings.add(path + ": " + m);
            byte[] merged = null;
            String kind = null;
            try {
                kind = kind(path);
                merged = switch (kind) {
                    case "json-lang", "json-font", "json-atlas", "json-sounds", "json-item", "json-model", "json-blockstate" -> mergeJson(kind, hits, warn);
                    case "shader" -> mergeShader(path, hits, warnings::add);
                    default -> null;
                };
            } catch (RuntimeException ex) {
                warnings.add(path + ": could not merge (" + ex.getMessage() + "), " + hits.get(0).source + "'s copy kept");
            }
            if (merged != null) {
                out.put(path, merged);
                counts[0]++;
                report.add("merged " + kind + "  " + path + "  <- " + from);
            } else {
                out.put(path, hits.get(0).data);
                counts[1]++;
                report.add("conflict  " + path + "  kept " + hits.get(0).source + "'s copy, ignored: " + String.join(", ", hits.stream().skip(1).map(Hit::source).toList()));
            }
        }
        if (badNames > 0) warnings.add(badNames + " file(s) under assets/ have names Minecraft ignores, e.g. " + badExample + " (only a-z 0-9 _ . - and / are allowed)");
        out.put("pack.mcmeta", mcmeta(ordered).getBytes(StandardCharsets.UTF_8));
        byte[] zip = DeterministicZip.write(out);
        return new Result(zip, sha1(zip), out.size(), counts[0], counts[1], warnings, report);
    }

    // ------------------------------------------------------------------ pieces

    private record Hit(String source, byte[] data) { }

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

    private static byte[] mergeJson(String kind, List<Hit> hits, java.util.function.Consumer<String> warn) {
        JsonObject acc = parse(hits.get(0));
        for (int i = 1; i < hits.size(); i++) {
            JsonObject next = parse(hits.get(i));
            acc = switch (kind) {
                case "json-lang" -> JsonMerge.lang(acc, next, m -> warn.accept(hits.get(0).source + " vs " + hits.get(1).source + ": " + m));
                case "json-font" -> JsonMerge.font(acc, next);
                case "json-atlas" -> JsonMerge.atlas(acc, next);
                case "json-sounds" -> JsonMerge.sounds(acc, next);
                case "json-item" -> JsonMerge.itemDefinition(acc, next, warn);
                case "json-model" -> JsonMerge.model(acc, next, warn);
                default -> JsonMerge.blockstate(acc, next, warn);
            };
        }
        return GSON.toJson(acc).getBytes(StandardCharsets.UTF_8);
    }

    private static JsonObject parse(Hit h) {
        JsonElement e = JsonParser.parseString(PackSource.text(h.data));
        if (!e.isJsonObject()) throw new IllegalArgumentException(h.source + "'s file is not a JSON object");
        return e.getAsJsonObject();
    }

    private static byte[] mergeShader(String path, List<Hit> hits, java.util.function.Consumer<String> warn) {
        List<ShaderMerge.Candidate> c = new ArrayList<>();
        for (Hit h : hits) c.add(new ShaderMerge.Candidate(h.source, PackSource.text(h.data).replace("\r\n", "\n")));
        String merged = ShaderMerge.merge(path, c, warn);
        return merged == null ? null : merged.getBytes(StandardCharsets.UTF_8);
    }

    private String mcmeta(List<PackSource> ordered) {
        JsonObject root = new JsonObject(), pack = new JsonObject();
        pack.addProperty("description", description);
        pack.addProperty("pack_format", format);
        pack.addProperty("min_format", format);
        pack.addProperty("max_format", format);
        root.add("pack", pack);
        JsonObject language = new JsonObject();
        for (PackSource s : ordered) {
            // language entries of the source packs (custom languages) survive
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

    static String sha1(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(data)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Zip with sorted entries, one fixed timestamp and no extras: same content in, same bytes out. */
    static final class DeterministicZip {
        private DeterministicZip() { }
        static byte[] write(Map<String, byte[]> files) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream z = new ZipOutputStream(bytes)) {
                z.setLevel(Deflater.BEST_COMPRESSION);
                for (Map.Entry<String, byte[]> e : new TreeMap<>(files).entrySet()) {
                    ZipEntry entry = new ZipEntry(e.getKey());
                    entry.setTimeLocal(LocalDateTime.of(1980, 1, 1, 0, 0, 0));
                    z.putNextEntry(entry);
                    z.write(e.getValue());
                    z.closeEntry();
                }
            }
            return bytes.toByteArray();
        }
    }
}
