package fi.alavesa.packcombiner.merge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads a finished pack zip back from DISK the way a client would and reports PASS/FAIL lines: the SHA-1 of the bytes on
 * disk, every entry readable with a matching CRC (ZipFile checks it while reading), no duplicate or unsafe entry names,
 * pack.mcmeta at the root, every JSON parsing, every shader include resolving and every custom-namespace reference
 * present. Used on the temp file BEFORE a build may replace the served pack, and by /packcombiner verify.
 */
public final class PackVerifier {
    private PackVerifier() { }

    /** @param failures problems that make the pack unusable; @param warnings suspicious but loadable; @param passes what checked out */
    public record Report(List<String> passes, List<String> warnings, List<String> failures, String sha1, long size, int entries) {
        public boolean ok() { return failures.isEmpty(); }
    }

    private static final Pattern INCLUDE = Pattern.compile("(?m)^\\s*#include\\s*<([a-z0-9_.-]+):([^>]+)>");

    /** @param expectedSha1 the hash that is advertised to clients, or null to only compute it */
    public static Report verify(Path zip, String expectedSha1) { return verify(zip, expectedSha1, true); }

    /**
     * @param deep also audit custom-namespace references (fonts, models, sounds, post effects). The build already did that on the merged files, so the
     *             build-time check of the finished file passes false and only proves the bytes on disk; /packcombiner verify passes true.
     */
    public static Report verify(Path zip, String expectedSha1, boolean deep) {
        List<String> pass = new ArrayList<>(), warn = new ArrayList<>(), fail = new ArrayList<>();
        String sha1 = "";
        long size = 0;
        int entries = 0;
        try {
            size = Files.size(zip);
            if (size == 0) { fail.add("the file is empty"); return new Report(pass, warn, fail, sha1, size, 0); }
            sha1 = sha1Of(zip);
            if (expectedSha1 != null && !expectedSha1.equalsIgnoreCase(sha1)) fail.add("SHA-1 on disk " + sha1 + " != advertised " + expectedSha1);
            else pass.add("SHA-1 of the file on disk" + (expectedSha1 != null ? " matches the advertised hash" : "") + ": " + sha1);
        } catch (IOException e) { fail.add("cannot read the file: " + e.getMessage()); return new Report(pass, warn, fail, sha1, size, 0); }

        Map<String, byte[]> files = new java.util.concurrent.ConcurrentHashMap<>();
        Set<String> seen = new HashSet<>();
        java.util.concurrent.ConcurrentLinkedQueue<String> readFailures = new java.util.concurrent.ConcurrentLinkedQueue<>();
        try (ZipFile z = new ZipFile(zip.toFile())) {
            List<ZipEntry> all = new ArrayList<>(z.stream().toList());
            for (ZipEntry e : all) {
                entries++;
                String n = e.getName();
                if (!seen.add(n)) fail.add("duplicate entry " + n);
                if (n.startsWith("/") || n.contains("\\") || n.contains("../") || n.contains("//")) fail.add("unsafe entry name '" + n + "'");
                if (!e.isDirectory() && e.getMethod() == ZipEntry.STORED && (e.getSize() != e.getCompressedSize() || e.getCrc() < 0)) fail.add("STORED entry " + n + " has inconsistent size/CRC");
            }
            // every entry is inflated and CRC-checked; different entries are read concurrently
            all.parallelStream().filter(e -> !e.isDirectory()).forEach(e -> {
                try (InputStream in = z.getInputStream(e)) { files.put(e.getName(), in.readAllBytes()); }   // throws on a CRC mismatch
                catch (IOException ex) { readFailures.add("entry " + e.getName() + " is unreadable: " + ex.getMessage()); }
            });
            fail.addAll(readFailures);
        } catch (IOException e) { fail.add("not a readable zip: " + e.getMessage()); return new Report(pass, warn, fail, sha1, size, entries); }
        if (fail.isEmpty()) pass.add(entries + " entries read back with valid CRCs, no duplicate or unsafe names");

        // pack.mcmeta
        byte[] mc = files.get("pack.mcmeta");
        if (mc == null) fail.add("pack.mcmeta is not at the root of the zip");
        else {
            try {
                JsonObject pack = JsonParser.parseString(PackSource.text(mc)).getAsJsonObject().getAsJsonObject("pack");
                if (pack == null) fail.add("pack.mcmeta has no \"pack\" section");
                else {
                    boolean hasFormat = pack.has("pack_format") || pack.has("min_format") || pack.has("supported_formats");
                    if (!hasFormat) fail.add("pack.mcmeta declares no format (pack_format / min_format)");
                    else pass.add("pack.mcmeta: " + pack.toString().replace("\"description\":" + pack.get("description"), "description").replaceAll("\\s+", ""));
                    if (!pack.has("description")) warn.add("pack.mcmeta has no description");
                }
            } catch (RuntimeException ex) { fail.add("pack.mcmeta does not parse: " + ex.getMessage()); }
        }

        // every JSON (in parallel)
        java.util.concurrent.ConcurrentLinkedQueue<String> badJson = new java.util.concurrent.ConcurrentLinkedQueue<>();
        java.util.concurrent.atomic.AtomicInteger jsonCount = new java.util.concurrent.atomic.AtomicInteger();
        files.entrySet().parallelStream().forEach(e -> {
            if (!PackIntegrityValidator.isJsonFile(e.getKey())) return;
            jsonCount.incrementAndGet();
            PackIntegrityValidator.JsonProblem p = PackIntegrityValidator.checkJson(e.getKey(), e.getValue());
            if (p != null) badJson.add("invalid JSON: " + p.describe());
        });
        List<String> badSorted = new ArrayList<>(badJson);
        Collections.sort(badSorted);
        fail.addAll(badSorted);
        pass.add(jsonCount.get() + " JSON files parse");

        // shader includes of non-vanilla namespaces must exist, balanced marker blocks
        int shaders = 0;
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            String n = e.getKey();
            if (!n.startsWith("assets/") || !(n.endsWith(".vsh") || n.endsWith(".fsh") || n.endsWith(".glsl"))) continue;
            shaders++;
            String text = new String(e.getValue(), StandardCharsets.UTF_8);
            Matcher m = INCLUDE.matcher(text);
            while (m.find()) {
                String ns = m.group(1);
                if (ns.equals("minecraft")) continue;
                String target = "assets/" + ns + "/shaders/include/" + m.group(2);
                if (!files.containsKey(target)) fail.add("shader " + n + " includes <" + ns + ":" + m.group(2) + "> but " + target + " is not in the pack (the client would reject EVERY server pack)");
            }
            int b = count(text, "BEGIN ====="), en = count(text, "END =====");
            if (b != en) fail.add("shader " + n + " has " + b + " BEGIN and " + en + " END markers");
        }
        pass.add(shaders + " shader files checked (includes resolve, markers balanced)");

        // custom-namespace references
        if (deep) {
            List<String> dangling = PackIntegrityValidator.danglingOf(files);
            if (dangling.isEmpty()) pass.add("no dangling font/model/sound/post-effect references"); else for (String d : dangling.stream().limit(25).toList()) warn.add("dangling reference: " + d);
        }
        return new Report(pass, warn, fail, sha1, size, entries);
    }

    private static int count(String s, String what) {
        int n = 0;
        for (int i = s.indexOf(what); i >= 0; i = s.indexOf(what, i + 1)) n++;
        return n;
    }

    public static String sha1Of(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[64 * 1024];
            for (int r; (r = in.read(buf)) > 0; ) md.update(buf, 0, r);
            return HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    @SuppressWarnings("unused")
    private static JsonElement unused(JsonElement e) { return e; }
}
