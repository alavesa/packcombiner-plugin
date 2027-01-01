package fi.alavesa.packcombiner.optimize;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The numbers of one build: what the sources cost raw, what the merged pack holds, what each optimisation pass saved and
 * where the bytes are (per source, per file type, top files, textures, audio). Written to reports/latest_size_report.txt
 * and .json and shown by {@code /packcombiner bloat}.
 */
public final class SizeReport {
    public record FileSize(String path, long bytes, String source) { }
    public record Texture(String path, int width, int height, long bytes, String source) { }
    public record Audio(String path, long bytes, int channels, int sampleRate, int bitrate, String source) { }

    // inputs
    public long rawInputBytes, mergedBytes, optimizedBytes, zipBytes;
    public final Map<String, Long> rawPerSource = new LinkedHashMap<>();
    public final Map<String, Long> finalPerSource = new TreeMap<>();
    /** ext -> {count, bytes before optimisation, bytes after, compressed in the zip} */
    public final Map<String, long[]> perType = new TreeMap<>();
    public final List<FileSize> top = new ArrayList<>();
    // passes
    public long jsonFiles, jsonSaved, pngFiles, pngChanged, pngSaved, pngSkippedProtected, pngSkippedAnimated, pngUnsupported, pngDownscaled, pngCacheHits, pngStripped, pngBudgetSkipped, pngTooBig;
    public long dedupeFiles, dedupeSaved, dedupeGroupsSkipped;
    public long unreferencedFiles, unreferencedBytes, prunedFiles;
    public final List<String> unreferencedSample = new ArrayList<>();
    public final List<Texture> largeTextures = new ArrayList<>();
    public final List<Audio> audioBig = new ArrayList<>();
    public long audioFiles, audioBytes, audioStereo, audioDuplicateFiles, audioDuplicateBytes;
    public final List<String> archivesSkipped = new ArrayList<>();
    public final Map<String, Long> stageMillis = new LinkedHashMap<>();
    public final List<String> notes = new ArrayList<>();

    private static String mb(long b) { return String.format(Locale.ROOT, "%.2f MB", b / 1048576.0); }
    private static String pct(long before, long after) { return before <= 0 ? "-" : String.format(Locale.ROOT, "%.1f%%", 100.0 * (before - after) / before); }

    public String toText() {
        StringBuilder s = new StringBuilder();
        s.append("== Size ==\n");
        s.append("raw input (all sources, uncompressed): ").append(mb(rawInputBytes)).append('\n');
        s.append("merged, before optimisation:           ").append(mb(mergedBytes)).append("  (").append(pct(rawInputBytes, mergedBytes)).append(" less than raw: duplicates, archives, junk, overlays)\n");
        s.append("after optimisation (uncompressed):     ").append(mb(optimizedBytes)).append("  (").append(pct(mergedBytes, optimizedBytes)).append(" saved by the passes)\n");
        s.append("final zip the players download:        ").append(mb(zipBytes)).append("  (").append(pct(rawInputBytes, zipBytes)).append(" less than raw input)\n\n");
        s.append("== Passes ==\n");
        s.append(String.format(Locale.ROOT, "json minified:   %,d files, %s saved%n", jsonFiles, mb(jsonSaved)));
        s.append(String.format(Locale.ROOT, "png recompressed: %,d of %,d files changed, %s saved (skipped: %,d protected, %,d animated, %,d unsupported 16-bit/interlaced); downscaled %,d%n", pngChanged, pngFiles, mb(pngSaved), pngSkippedProtected, pngSkippedAnimated, pngUnsupported, pngDownscaled));
        s.append(String.format(Locale.ROOT, "                 cache hits %,d (not re-encoded), chunk-stripped only %,d (high-colour or very large), over the pixel budget %,d, left unchanged because the time budget ran out %,d%n", pngCacheHits, pngStripped, pngTooBig, pngBudgetSkipped));
        s.append(String.format(Locale.ROOT, "deduplicated:    %,d files removed, %s saved (%,d duplicate groups left alone: referenced from places the optimiser cannot rewrite)%n", dedupeFiles, mb(dedupeSaved), dedupeGroupsSkipped));
        s.append(String.format(Locale.ROOT, "unreferenced:    %,d files, %s (%s)%n%n", unreferencedFiles, mb(unreferencedBytes), prunedFiles > 0 ? "PRUNED " + prunedFiles : "report only; optimize.yml tree-shake: prune removes them"));
        s.append("== Per source (final uncompressed MB; raw input MB in brackets) ==\n");
        finalPerSource.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
            .forEach(e -> s.append(String.format(Locale.ROOT, "  %-22s %10s   (raw %s)%n", e.getKey(), mb(e.getValue()), mb(rawPerSource.getOrDefault(e.getKey(), 0L)))));
        s.append("\n== Per file type (count, before -> after, in the zip) ==\n");
        perType.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[2], a.getValue()[2])).forEach(e -> {
            long[] v = e.getValue();
            s.append(String.format(Locale.ROOT, "  %-10s %,9d files  %10s -> %10s   zip %10s%n", e.getKey(), v[0], mb(v[1]), mb(v[2]), v[3] > 0 ? mb(v[3]) : "-"));
        });
        s.append("\n== Largest files ==\n");
        for (FileSize f : top) s.append(String.format(Locale.ROOT, "  %10s  %s  [%s]%n", mb(f.bytes()), f.path(), f.source()));
        if (!largeTextures.isEmpty()) {
            s.append("\n== Textures above the size guard (StitcherException / VRAM risk) ==\n");
            for (Texture t : largeTextures) s.append(String.format(Locale.ROOT, "  %dx%d  %10s  %s  [%s]%n", t.width(), t.height(), mb(t.bytes()), t.path(), t.source()));
        }
        s.append(String.format(Locale.ROOT, "%n== Audio ==%n%,d .ogg files, %s; %,d stereo; %,d identical duplicate files (%s)%n", audioFiles, mb(audioBytes), audioStereo, audioDuplicateFiles, mb(audioDuplicateBytes)));
        for (Audio a : audioBig) s.append(String.format(Locale.ROOT, "  %10s  %dch %d Hz %d kbps  %s  [%s]%n", mb(a.bytes()), a.channels(), a.sampleRate(), a.bitrate() / 1000, a.path(), a.source()));
        if (!archivesSkipped.isEmpty()) {
            s.append("\n== Archives / backups found INSIDE source packs and left out (pure bloat) ==\n");
            for (String a : archivesSkipped) s.append("  ").append(a).append('\n');
        }
        if (!unreferencedSample.isEmpty()) {
            s.append("\n== Unreferenced files (sample; nothing reaches them from an item, font, sound, atlas, blockstate or post effect) ==\n");
            for (String p : unreferencedSample) s.append("  ").append(p).append('\n');
        }
        if (!notes.isEmpty()) { s.append("\n== Notes ==\n"); for (String n : notes) s.append("  ").append(n).append('\n'); }
        if (!stageMillis.isEmpty()) {
            s.append("\n== Build timing ==\n");
            long total = 0;
            for (var e : stageMillis.entrySet()) { s.append(String.format(Locale.ROOT, "  %-28s %8d ms%n", e.getKey(), e.getValue())); total += e.getValue(); }
            s.append(String.format(Locale.ROOT, "  %-28s %8d ms%n", "total", total));
        }
        return s.toString();
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("rawInputBytes", rawInputBytes); o.addProperty("mergedBytes", mergedBytes); o.addProperty("optimizedBytes", optimizedBytes); o.addProperty("zipBytes", zipBytes);
        JsonObject passes = new JsonObject();
        passes.addProperty("jsonFiles", jsonFiles); passes.addProperty("jsonSaved", jsonSaved);
        passes.addProperty("pngFiles", pngFiles); passes.addProperty("pngChanged", pngChanged); passes.addProperty("pngSaved", pngSaved);
        passes.addProperty("pngCacheHits", pngCacheHits); passes.addProperty("pngStripped", pngStripped); passes.addProperty("pngBudgetSkipped", pngBudgetSkipped); passes.addProperty("pngTooBig", pngTooBig); passes.addProperty("pngSkippedProtected", pngSkippedProtected); passes.addProperty("pngSkippedAnimated", pngSkippedAnimated); passes.addProperty("pngUnsupported", pngUnsupported); passes.addProperty("pngDownscaled", pngDownscaled);
        passes.addProperty("dedupeFiles", dedupeFiles); passes.addProperty("dedupeSaved", dedupeSaved); passes.addProperty("dedupeGroupsSkipped", dedupeGroupsSkipped);
        passes.addProperty("unreferencedFiles", unreferencedFiles); passes.addProperty("unreferencedBytes", unreferencedBytes); passes.addProperty("prunedFiles", prunedFiles);
        o.add("passes", passes);
        JsonObject src = new JsonObject();
        finalPerSource.forEach((k, v) -> { JsonObject j = new JsonObject(); j.addProperty("final", v); j.addProperty("raw", rawPerSource.getOrDefault(k, 0L)); src.add(k, j); });
        o.add("perSource", src);
        JsonObject types = new JsonObject();
        perType.forEach((k, v) -> { JsonObject j = new JsonObject(); j.addProperty("files", v[0]); j.addProperty("before", v[1]); j.addProperty("after", v[2]); j.addProperty("zip", v[3]); types.add(k, j); });
        o.add("perType", types);
        JsonArray t = new JsonArray();
        for (FileSize f : top) { JsonObject j = new JsonObject(); j.addProperty("path", f.path()); j.addProperty("bytes", f.bytes()); j.addProperty("source", f.source()); t.add(j); }
        o.add("top", t);
        JsonArray lt = new JsonArray();
        for (Texture x : largeTextures) { JsonObject j = new JsonObject(); j.addProperty("path", x.path()); j.addProperty("width", x.width()); j.addProperty("height", x.height()); j.addProperty("bytes", x.bytes()); lt.add(j); }
        o.add("largeTextures", lt);
        JsonObject audio = new JsonObject();
        audio.addProperty("files", audioFiles); audio.addProperty("bytes", audioBytes); audio.addProperty("stereo", audioStereo); audio.addProperty("duplicateFiles", audioDuplicateFiles); audio.addProperty("duplicateBytes", audioDuplicateBytes);
        JsonArray big = new JsonArray();
        for (Audio a : audioBig) { JsonObject j = new JsonObject(); j.addProperty("path", a.path()); j.addProperty("bytes", a.bytes()); j.addProperty("channels", a.channels()); j.addProperty("bitrate", a.bitrate()); big.add(j); }
        audio.add("big", big);
        o.add("audio", audio);
        JsonArray arch = new JsonArray(); archivesSkipped.forEach(arch::add); o.add("archivesSkipped", arch);
        JsonObject st = new JsonObject(); stageMillis.forEach(st::addProperty); o.add("stageMillis", st);
        return o;
    }

    public String toJsonString() { return new GsonBuilder().setPrettyPrinting().create().toJson(toJson()); }

    /** A few lines for the console and /packcombiner bloat. */
    public List<String> summaryLines() {
        List<String> l = new ArrayList<>();
        l.add(String.format(Locale.ROOT, "raw %s -> merged %s -> optimised %s -> zip %s (%s saved vs raw)", mb(rawInputBytes), mb(mergedBytes), mb(optimizedBytes), mb(zipBytes), pct(rawInputBytes, zipBytes)));
        l.add(String.format(Locale.ROOT, "json minified %s, png %s (%,d files), deduplicated %s (%,d files), unreferenced %,d files / %s", mb(jsonSaved), mb(pngSaved), pngChanged, mb(dedupeSaved), dedupeFiles, unreferencedFiles, mb(unreferencedBytes)));
        return l;
    }

    @SuppressWarnings("unused") private static final Gson GSON = new Gson();
}
