package fi.alavesa.packcombiner.merge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The checks that keep one bad file from breaking every client: JSON syntax of every source file BEFORE merging
 * (a broken file is quarantined or its whole source skipped, per merge-rules.yml) and an audit of the merged pack for
 * references that point nowhere (fonts, item models, post effects of custom namespaces).
 */
public final class PackIntegrityValidator {
    private PackIntegrityValidator() { }

    /** A syntax error with the position Gson reports. */
    public record JsonProblem(String path, int line, int column, String message) {
        public String describe() { return path + (line > 0 ? " line " + line + " column " + column : "") + ": " + message; }
    }

    private static final Pattern POSITION = Pattern.compile("line (\\d+) column (\\d+)");

    public static boolean isJsonFile(String path) { return path.endsWith(".json") || path.endsWith(".mcmeta"); }

    /** Null when the text is one complete JSON value (Minecraft's lenient syntax), else the problem. */
    public static JsonProblem checkJson(String path, byte[] data) {
        try {
            JsonReader r = new JsonReader(new StringReader(PackSource.text(data)));
            r.setLenient(true);
            r.skipValue();   // streaming: validates the syntax without building the object tree
            if (r.peek() != JsonToken.END_DOCUMENT) return new JsonProblem(path, 0, 0, "extra content after the JSON value");
            return null;
        } catch (Exception e) {
            String m = String.valueOf(e.getMessage());
            Matcher pos = POSITION.matcher(m);
            int line = 0, col = 0;
            if (pos.find()) { line = Integer.parseInt(pos.group(1)); col = Integer.parseInt(pos.group(2)); }
            return new JsonProblem(path, line, col, m.split("\n")[0]);
        }
    }

    /**
     * Syntax-check every JSON file of the sources.
     * @return the sources to merge: files with bad JSON removed (QUARANTINE_FILE) or the whole source dropped (SKIP_SOURCE)
     */
    static List<PackSource> checkSources(List<PackSource> sources, MergeRules rules, List<PackMerger.Entry> entries, Consumer<String> warn) {
        return checkSources(sources, rules, entries, warn, null, 1);
    }

    static List<PackSource> checkSources(List<PackSource> sources, MergeRules rules, List<PackMerger.Entry> entries, Consumer<String> warn,
                                         fi.alavesa.packcombiner.build.BuildProgress progress, int workers) {
        List<PackSource> out = new ArrayList<>();
        java.util.concurrent.ForkJoinPool pool = new java.util.concurrent.ForkJoinPool(Math.max(1, workers));
        try {
            for (PackSource s : sources) {
                List<Map.Entry<String, byte[]>> jsons = new ArrayList<>();
                for (Map.Entry<String, byte[]> f : s.files().entrySet()) if (isJsonFile(f.getKey())) jsons.add(f);
                java.util.concurrent.ConcurrentLinkedQueue<JsonProblem> found = new java.util.concurrent.ConcurrentLinkedQueue<>();
                try {
                    pool.submit(() -> jsons.parallelStream().forEach(f -> {
                        JsonProblem p = checkJson(f.getKey(), f.getValue());
                        if (p != null) found.add(p);
                    })).get();
                } catch (Exception e) { throw new IllegalStateException("json check failed: " + e, e); }
                if (progress != null) progress.tick(s.files().size());
                List<JsonProblem> bad = new ArrayList<>(found);
                bad.sort(java.util.Comparator.comparing(JsonProblem::path));
                if (bad.isEmpty()) { out.add(s); continue; }
                if (rules.onInvalidJson() == MergeRules.InvalidJson.SKIP_SOURCE) {
                    for (JsonProblem p : bad) entries.add(new PackMerger.Entry("INVALID_JSON", p.path(), s.id() + ": " + p.describe(), List.of(s.id())));
                    warn.accept(s.id() + ": source skipped, " + bad.size() + " file(s) with invalid JSON (first: " + bad.get(0).describe() + ")");
                    continue;
                }
                Map<String, byte[]> kept = new TreeMap<>(s.files());
                for (JsonProblem p : bad) {
                    kept.remove(p.path());
                    entries.add(new PackMerger.Entry("QUARANTINED", p.path(), s.id() + ": " + p.describe(), List.of(s.id())));
                    warn.accept(s.id() + ": quarantined " + p.describe());
                }
                out.add(new PackSource(s.id(), s.priority(), kept, s.rawBytes(), s.skipped()));
            }
        } finally { pool.shutdown(); }
        return out;
    }

    // ------------------------------------------------------------------ dangling references

    /** Missing files the merged pack refers to, as "path: what is missing". Vanilla (minecraft:) targets are not in the pack and are not checked. */
    static List<String> dangling(Map<String, byte[]> files) {
        List<Map.Entry<String, byte[]>> jsons = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : files.entrySet()) if (e.getKey().startsWith("assets/") && e.getKey().endsWith(".json")) jsons.add(e);
        java.util.concurrent.ConcurrentLinkedQueue<String> found = new java.util.concurrent.ConcurrentLinkedQueue<>();
        jsons.parallelStream().forEach(e -> {
            String path = e.getKey();
            String[] parts = path.split("/", 3);
            if (parts.length < 3) return;
            String rest = parts[2];
            boolean relevant = rest.startsWith("font/") || rest.startsWith("items/") || rest.startsWith("post_effect/") || rest.startsWith("models/") || rest.equals("sounds.json");
            if (!relevant) return;
            JsonElement root;
            try { root = JsonParser.parseString(PackSource.text(e.getValue())); } catch (RuntimeException ex) { return; }
            List<String> local = new ArrayList<>();
            if (rest.startsWith("font/") && root.isJsonObject()) fontRefs(path, root.getAsJsonObject(), files, local);
            else if (rest.startsWith("items/") && root.isJsonObject()) itemRefs(path, root, files, local);
            else if (rest.startsWith("post_effect/") && root.isJsonObject()) postRefs(path, root.getAsJsonObject(), files, local);
            else if (rest.startsWith("models/") && root.isJsonObject()) modelRefs(path, root.getAsJsonObject(), files, local);
            else if (rest.equals("sounds.json") && root.isJsonObject()) soundRefs(path, parts[1], root.getAsJsonObject(), files, local);
            found.addAll(local);
        });
        List<String> out = new ArrayList<>(found);
        java.util.Collections.sort(out);
        return out;
    }

    private static void fontRefs(String path, JsonObject font, Map<String, byte[]> files, List<String> out) {
        if (!font.has("providers") || !font.get("providers").isJsonArray()) return;
        for (JsonElement el : font.getAsJsonArray("providers")) {
            if (!el.isJsonObject()) continue;
            JsonObject p = el.getAsJsonObject();
            String type = JsonMerge.str(p, "type"), file = JsonMerge.str(p, "file");
            switch (type) {
                case "bitmap" -> need(path, file, "textures/", "", files, out);
                case "ttf" -> need(path, file, "font/", "", files, out);
                case "reference" -> need(path, JsonMerge.str(p, "id"), "font/", ".json", files, out);
                default -> { }
            }
        }
    }

    private static void itemRefs(String path, JsonElement node, Map<String, byte[]> files, List<String> out) {
        if (node.isJsonArray()) { for (JsonElement c : node.getAsJsonArray()) itemRefs(path, c, files, out); return; }
        if (!node.isJsonObject()) return;
        JsonObject o = node.getAsJsonObject();
        String type = JsonMerge.str(o, "type");
        if (type.equals("minecraft:model") || type.equals("model")) need(path, JsonMerge.str(o, "model"), "models/", ".json", files, out);
        else if (type.equals("minecraft:special") || type.equals("special")) need(path, JsonMerge.str(o, "base"), "models/", ".json", files, out);
        for (var e : o.entrySet()) if (e.getValue().isJsonObject() || e.getValue().isJsonArray()) itemRefs(path, e.getValue(), files, out);
    }

    /** A custom-namespace model's parent and textures (values starting with # are model-local variables). */
    private static void modelRefs(String path, JsonObject model, Map<String, byte[]> files, List<String> out) {
        need(path, JsonMerge.str(model, "parent"), "models/", ".json", files, out);
        if (model.has("textures") && model.get("textures").isJsonObject())
            for (var t : model.getAsJsonObject("textures").entrySet()) if (t.getValue().isJsonPrimitive() && !t.getValue().getAsString().startsWith("#")) need(path, t.getValue().getAsString(), "textures/", ".png", files, out);
    }

    /** Every sound file named in a custom namespace's sounds.json (names without a namespace belong to the file's own). */
    private static void soundRefs(String path, String ns, JsonObject sounds, Map<String, byte[]> files, List<String> out) {
        if (ns.equals("minecraft")) return;
        for (var ev : sounds.entrySet()) {
            if (!ev.getValue().isJsonObject() || !ev.getValue().getAsJsonObject().has("sounds") || !ev.getValue().getAsJsonObject().get("sounds").isJsonArray()) continue;
            for (JsonElement s : ev.getValue().getAsJsonObject().getAsJsonArray("sounds")) {
                String name = s.isJsonPrimitive() ? s.getAsString() : s.isJsonObject() ? JsonMerge.str(s.getAsJsonObject(), "name") : "";
                boolean event = s.isJsonObject() && "event".equals(JsonMerge.str(s.getAsJsonObject(), "type"));
                if (name.isEmpty() || event) continue;
                need(path, name.indexOf(':') < 0 ? ns + ":" + name : name, "sounds/", ".ogg", files, out);
            }
        }
    }

    private static void postRefs(String path, JsonObject post, Map<String, byte[]> files, List<String> out) {
        if (!post.has("passes") || !post.get("passes").isJsonArray()) return;
        for (JsonElement el : post.getAsJsonArray("passes")) {
            if (!el.isJsonObject()) continue;
            JsonObject p = el.getAsJsonObject();
            need(path, JsonMerge.str(p, "vertex_shader"), "shaders/", ".vsh", files, out);
            need(path, JsonMerge.str(p, "fragment_shader"), "shaders/", ".fsh", files, out);
        }
    }

    /** {@code ref} is "ns:name" or "name" (minecraft); only non-minecraft namespaces are looked up. */
    private static void need(String from, String ref, String folder, String ext, Map<String, byte[]> files, List<String> out) {
        if (ref.isEmpty()) return;
        int colon = ref.indexOf(':');
        String ns = colon < 0 ? "minecraft" : ref.substring(0, colon), name = colon < 0 ? ref : ref.substring(colon + 1);
        if (ns.equals("minecraft")) return;
        String target = "assets/" + ns + "/" + folder + name + ext;
        if (!files.containsKey(target)) out.add(from + ": missing " + target);
    }

    /** Convenience for tests and /packcombiner doctor. */
    public static List<String> danglingOf(Map<String, byte[]> files) { return dangling(files); }
}
