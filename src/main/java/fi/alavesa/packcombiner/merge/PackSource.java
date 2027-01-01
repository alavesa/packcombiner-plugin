package fi.alavesa.packcombiner.merge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * One resource pack read into memory as {@code path -> bytes}, cleaned up the way Minecraft expects it:
 * forward slashes, no directory entries, no editor/OS junk, no path that escapes the pack ({@code ../}), a wrapper
 * folder around the pack stripped, and the overlay directories that apply to the target format laid over the root
 * (the combined pack targets ONE format, so it needs no overlays itself).
 *
 * @param id       short name for logs and the report (plugin or file name)
 * @param priority HIGHER wins when two packs ship the same file and it cannot be merged (and is applied last)
 */
public record PackSource(String id, int priority, Map<String, byte[]> files, long rawBytes, List<String> skipped) {
    /** A source built from memory (tests, validators): raw size = the files' size, nothing skipped. */
    public PackSource(String id, int priority, Map<String, byte[]> files) { this(id, priority, files, -1, List.of()); }

    /** Bytes the source held on disk before cleaning (what it costs the server), never negative. */
    public long raw() {
        if (rawBytes >= 0) return rawBytes;
        long n = 0;
        for (byte[] b : files.values()) n += b.length;
        return n;
    }

    /** SHA-256 over every path and its bytes in sorted order: two sources with the same hash ship identical content. */
    public String contentHash() {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            for (String k : new java.util.TreeSet<>(files.keySet())) { md.update(k.getBytes(StandardCharsets.UTF_8)); md.update((byte) 0); md.update(files.get(k)); }
            return java.util.HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Archives and editor/backup files that were left out, as "path (size)": pure bloat inside a pack. */
    static final java.util.Set<String> BLOAT_EXT = java.util.Set.of("zip", "jar", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "bak", "old", "orig", "tmp", "swp", "blend", "blend1", "xcf", "aseprite", "ase", "afdesign", "ai", "pdn", "sai");

    /** Zip bomb guards: one entry, and the whole pack. */
    static final long MAX_ENTRY = 256L << 20, MAX_TOTAL = 1024L << 20;

    public static PackSource read(String id, int priority, File zipOrDir, int targetFormat, Consumer<String> warn) throws IOException {
        return read(id, priority, zipOrDir, targetFormat, 1, warn);
    }

    /** {@code targetMajor.targetMinor} is the pack format the combined pack declares (26.3 = 97.1). */
    public static PackSource read(String id, int priority, File zipOrDir, int targetMajor, int targetMinor, Consumer<String> warn) throws IOException {
        int targetFormat = targetMajor;
        Map<String, byte[]> raw = new HashMap<>(1 << 14);
        Read ctx = new Read(id, warn);
        if (zipOrDir.isDirectory()) readDir(zipOrDir.toPath(), raw, ctx);
        else readZip(zipOrDir, raw, ctx);
        return new PackSource(id, priority, flatten(id, raw, targetMajor, targetMinor, warn), ctx.rawBytes, List.copyOf(ctx.skipped));
    }

    // ------------------------------------------------------------------ reading

    /** State of one read: the case-insensitive name index (O(1) per file, it used to rescan every key), sizes, skipped bloat. */
    private static final class Read {
        final String id;
        final Consumer<String> warn;
        final Map<String, String> lower = new HashMap<>(1 << 14);
        final List<String> skipped = new ArrayList<>();
        long rawBytes;
        Read(String id, Consumer<String> warn) { this.id = id; this.warn = warn; }
    }

    private static boolean bloat(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && BLOAT_EXT.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static void readZip(File zip, Map<String, byte[]> out, Read ctx) throws IOException {
        String id = ctx.id;
        Consumer<String> warn = ctx.warn;
        try (ZipFile z = new ZipFile(zip)) {
            // decide what to read (cheap, sequential), inflate the chosen entries in parallel (ZipFile serves different entries concurrently)
            List<ZipEntry> wanted = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (ZipEntry e : Collections.list(z.entries())) {
                if (e.isDirectory()) continue;
                String name = cleanName(e.getName());
                if (name == null) { if (!junk(e.getName())) warn.accept(id + ": skipped unsafe entry '" + e.getName() + "'"); continue; }
                if (bloat(name)) { ctx.skipped.add(name + " (" + Math.max(0, e.getSize()) / 1024 + " KB)"); continue; }
                if (e.getSize() > MAX_ENTRY) { warn.accept(id + ": skipped '" + name + "' (over 256 MB)"); continue; }
                wanted.add(e);
                names.add(name);
            }
            byte[][] data = new byte[wanted.size()][];
            try {
                java.util.stream.IntStream.range(0, wanted.size()).parallel().forEach(i -> {
                    try (InputStream in = z.getInputStream(wanted.get(i))) { data[i] = readLimited(in); }
                    catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                });
            } catch (java.io.UncheckedIOException ex) { throw ex.getCause(); }
            long total = 0;
            for (int i = 0; i < data.length; i++) {
                if (data[i] == null) { warn.accept(id + ": skipped '" + names.get(i) + "' (over 256 MB)"); continue; }
                total += data[i].length;
                ctx.rawBytes += data[i].length;
                if (total > MAX_TOTAL) throw new IOException(id + ": pack is over 1 GB uncompressed");
                put(out, names.get(i), data[i], ctx);
                data[i] = null;   // the map holds it now
            }
        }
    }

    private static void readDir(Path root, Map<String, byte[]> out, Read ctx) throws IOException {
        String id = ctx.id;
        Consumer<String> warn = ctx.warn;
        List<Path> all;
        try (Stream<Path> s = Files.walk(root)) { all = s.filter(Files::isRegularFile).sorted().toList(); }
        List<Path> wanted = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Path p : all) {
            String rel = root.relativize(p).toString().replace(File.separatorChar, '/');
            String name = cleanName(rel);
            if (name == null) continue;
            if (bloat(name)) { ctx.skipped.add(name + " (" + Files.size(p) / 1024 + " KB)"); continue; }
            if (Files.size(p) > MAX_ENTRY) { warn.accept(id + ": skipped '" + name + "' (over 256 MB)"); continue; }
            wanted.add(p);
            names.add(name);
        }
        byte[][] data = new byte[wanted.size()][];
        try {
            java.util.stream.IntStream.range(0, wanted.size()).parallel().forEach(i -> {
                try { data[i] = Files.readAllBytes(wanted.get(i)); }
                catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
            });
        } catch (java.io.UncheckedIOException ex) { throw ex.getCause(); }
        long total = 0;
        for (int i = 0; i < data.length; i++) {
            total += data[i].length;
            ctx.rawBytes += data[i].length;
            if (total > MAX_TOTAL) throw new IOException(id + ": pack is over 1 GB uncompressed");
            put(out, names.get(i), data[i], ctx);
            data[i] = null;
        }
    }

    private static byte[] readLimited(InputStream in) throws IOException {
        var buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[64 * 1024];
        long n = 0;
        for (int r; (r = in.read(chunk)) > 0; ) { n += r; if (n > MAX_ENTRY) return null; buf.write(chunk, 0, r); }
        return buf.toByteArray();
    }

    private static void put(Map<String, byte[]> out, String name, byte[] data, Read ctx) {
        // a macOS-made zip can hold Foo.png and foo.png: both are one file on Windows/macOS but two on Linux
        String prior = ctx.lower.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
        if (prior != null && !prior.equals(name)) ctx.warn.accept(ctx.id + ": '" + name + "' and '" + prior + "' differ only by case");
        out.put(name, data);
    }

    /** Normalised entry name, or null for junk / paths that leave the pack. */
    static String cleanName(String raw) {
        String n = raw.replace('\\', '/');
        if (n.startsWith("/") || junk(n)) return null;   // absolute paths are never legitimate in a pack
        for (String part : n.split("/")) if (part.equals("..") || part.equals(".") || part.isEmpty() || part.indexOf(':') >= 0 || part.indexOf('\0') >= 0) return null;
        return n;
    }

    static boolean junk(String name) {
        String n = name.replace('\\', '/');
        String last = n.substring(n.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return n.startsWith("__MACOSX/") || n.contains("/__MACOSX/") || n.startsWith(".git/") || last.equals(".ds_store") || last.equals("thumbs.db")
            || last.equals("desktop.ini") || last.startsWith("._") || last.endsWith("~") || last.endsWith(".bbmodel") || last.endsWith(".psd") || last.endsWith(".kra");
    }

    // ------------------------------------------------------------------ normalising

    private static Map<String, byte[]> flatten(String id, Map<String, byte[]> raw, int target, int targetMinor, Consumer<String> warn) {
        Map<String, byte[]> files = stripWrapper(raw);
        byte[] mcmeta = files.get("pack.mcmeta");
        if (mcmeta == null) warn.accept(id + ": no pack.mcmeta (still merged, assets/ is what counts)");
        List<String> overlayDirs = new ArrayList<>(), applied = new ArrayList<>();
        if (mcmeta != null) {
            try {
                JsonObject root = JsonParser.parseString(text(mcmeta)).getAsJsonObject();
                JsonObject overlays = root.has("overlays") && root.get("overlays").isJsonObject() ? root.getAsJsonObject("overlays") : null;
                JsonArray entries = overlays != null && overlays.has("entries") && overlays.get("entries").isJsonArray() ? overlays.getAsJsonArray("entries") : new JsonArray();
                for (JsonElement el : entries) {
                    if (!el.isJsonObject() || !el.getAsJsonObject().has("directory")) continue;
                    JsonObject o = el.getAsJsonObject();
                    String dir = o.get("directory").getAsString();
                    overlayDirs.add(dir);
                    if (covers(o, target, targetMinor)) applied.add(dir);
                }
            } catch (RuntimeException e) {
                warn.accept(id + ": pack.mcmeta is not valid JSON (" + e.getMessage() + "), overlays ignored");
            }
        }
        // later entries in pack.mcmeta win over earlier ones, like in the game
        Map<String, byte[]> result = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            boolean inOverlay = false;
            for (String d : overlayDirs) if (e.getKey().startsWith(d + "/")) { inOverlay = true; break; }
            if (!inOverlay) result.put(e.getKey(), e.getValue());
        }
        for (String dir : applied) {
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                if (!e.getKey().startsWith(dir + "/")) continue;
                String rel = e.getKey().substring(dir.length() + 1);
                if (rel.equals("pack.mcmeta")) continue;
                result.put(rel, e.getValue());
            }
        }
        // a resource pack is pack.mcmeta, pack.png and assets/: reports, readmes and licences next to them are not content
        result.keySet().removeIf(k -> !(k.equals("pack.mcmeta") || k.equals("pack.png") || k.startsWith("assets/")));
        if (!applied.isEmpty()) warn.accept(id + ": overlay(s) " + applied + " folded into the pack root (format " + target + "." + targetMinor + ")");
        return result;
    }

    /** A pack whose files sit in one wrapper folder ("MyPack/pack.mcmeta") is moved up to the root. */
    private static Map<String, byte[]> stripWrapper(Map<String, byte[]> files) {
        if (files.containsKey("pack.mcmeta") || files.keySet().stream().anyMatch(k -> k.startsWith("assets/"))) return files;
        String wrapper = null;
        for (String k : files.keySet()) {
            int s = k.indexOf('/');
            if (s < 0) return files;
            String top = k.substring(0, s);
            if (wrapper == null) wrapper = top; else if (!wrapper.equals(top)) return files;
        }
        if (wrapper == null) return files;
        Map<String, byte[]> out = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : files.entrySet()) out.put(e.getKey().substring(wrapper.length() + 1), e.getValue());
        return out;
    }

    /** Does an overlay entry's format range include {@code target.minor}? See {@link #bound}. */
    static boolean covers(JsonObject entry, int target) { return covers(entry, target, 1); }

    static boolean covers(JsonObject entry, int target, int targetMinor) {
        int[] min = bound(entry.get("min_format"), false), max = bound(entry.get("max_format"), true);
        if (min == null && max == null && entry.has("formats")) {   // legacy: a number, a [min, max] pair or {"min_inclusive","max_inclusive"}
            JsonElement f = entry.get("formats");
            if (f.isJsonPrimitive()) { min = bound(f, false); max = bound(f, true); }
            else if (f.isJsonArray() && f.getAsJsonArray().size() >= 2) { min = bound(f.getAsJsonArray().get(0), false); max = bound(f.getAsJsonArray().get(1), true); }
            else if (f.isJsonObject()) { min = bound(f.getAsJsonObject().get("min_inclusive"), false); max = bound(f.getAsJsonObject().get("max_inclusive"), true); }
        }
        if (min == null && max == null) return false;
        return (min == null || compare(target, targetMinor, min) >= 0) && (max == null || compare(target, targetMinor, max) <= 0);
    }

    private static int compare(int major, int minor, int[] b) { return major != b[0] ? Integer.compare(major, b[0]) : Integer.compare(minor, b[1]); }

    /**
     * A format bound as {major, minor}. A bare number N is N.0 as a minimum and N.(any) as a maximum (CCTV's overlay
     * min 97 / max 97 covers 26.3's 97.1 and that pack is verified on a 26.3 client); [N, M] is exact.
     */
    static int[] bound(JsonElement e, boolean max) {
        if (e == null || e.isJsonNull()) return null;
        if (e.isJsonPrimitive()) return new int[]{e.getAsInt(), max ? Integer.MAX_VALUE : 0};
        if (e.isJsonArray() && e.getAsJsonArray().size() > 0) { var a = e.getAsJsonArray(); return new int[]{a.get(0).getAsInt(), a.size() > 1 ? a.get(1).getAsInt() : (max ? Integer.MAX_VALUE : 0)}; }
        return null;
    }

    static String text(byte[] b) {
        String s = new String(b, StandardCharsets.UTF_8);
        return s.startsWith("﻿") ? s.substring(1) : s;
    }

    /** The signature of a file for change detection: size + mtime of the zip or the newest file of a folder. */
    public static String signature(File f) {
        if (f.isFile()) return f.length() + ":" + f.lastModified();
        if (!f.isDirectory()) return "missing";
        // a folder source of 100k files would otherwise be walked by every 5 s poll: walk at most once per DIR_TTL_MS
        long now = System.currentTimeMillis();
        Object[] hit = DIR_SIGNATURES.get(f.getPath());
        if (hit != null && now - (Long) hit[0] < DIR_TTL_MS) return (String) hit[1];
        long newest = 0, size = 0;
        try (Stream<Path> s = Files.walk(f.toPath())) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) { File pf = p.toFile(); newest = Math.max(newest, pf.lastModified()); size += pf.length(); }
        } catch (IOException ignored) { }
        String sig = size + ":" + newest;
        DIR_SIGNATURES.put(f.getPath(), new Object[]{now, sig});
        return sig;
    }

    private static final long DIR_TTL_MS = 30_000;
    private static final Map<String, Object[]> DIR_SIGNATURES = new java.util.concurrent.ConcurrentHashMap<>();

    /** Forget cached folder signatures (after a build, so the next poll sees the truth at once). */
    public static void forgetSignatures() { DIR_SIGNATURES.clear(); }
}
