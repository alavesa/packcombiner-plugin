package fi.alavesa.packcombiner.merge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import fi.alavesa.packcombiner.build.BuildStore;
import fi.alavesa.packcombiner.http.PackHttpServer;
import fi.alavesa.packcombiner.source.SourceRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class EngineTest {
    static PackSource src(String id, int prio, Map<String, String> files) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        files.forEach((k, v) -> m.put(k, v.getBytes(StandardCharsets.UTF_8)));
        return new PackSource(id, prio, m);
    }

    static MergeRules rules(MergeRules.ShaderPolicy sp, MergeRules.SoundsPolicy so, MergeRules.InvalidJson ij, Map<String, String> pins, List<String> exclude, long max) {
        return new MergeRules("t", 97, 1, 0, sp, pins, so, ij, exclude, max, Set.of("png", "ogg"));
    }

    static String text(PackMerger.Result r, String path) throws Exception {
        File f = File.createTempFile("pck", ".zip");
        try { Files.write(f.toPath(), r.zip()); try (ZipFile z = new ZipFile(f)) { var e = z.getEntry(path); return e == null ? null : new String(z.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8); } }
        finally { f.delete(); }
    }

    // ------------------------------------------------------------------ font glyph collisions

    static String font(String chars, String file) { return "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"" + file + "\",\"ascent\":8,\"height\":8,\"chars\":[\"" + chars + "\"]}]}"; }

    @Test void sameCodepointInTwoDifferentBitmapsIsACollision() throws Exception {
        String path = "assets/minecraft/font/default.json";
        var r = new PackMerger(97, "t").merge(List.of(src("scp079", 300, Map.of(path, font("\\ue000", "scp079:a.png"))), src("firearms", 500, Map.of(path, font("\\ue000", "firearms:b.png")))));
        var hit = r.entries().stream().filter(e -> e.type().equals("FONT_GLYPH_COLLISION")).toList();
        assertEquals(1, hit.size(), r.entries().toString());
        assertTrue(hit.get(0).detail().contains("U+E000") && hit.get(0).detail().contains("scp079") && hit.get(0).detail().contains("firearms"), hit.get(0).detail());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("[FONT GLYPH COLLISION]")));
        assertEquals(2, JsonParser.parseString(text(r, path)).getAsJsonObject().getAsJsonArray("providers").size(), "both providers stay");
    }

    @Test void differentCodepointsAndIdenticalProvidersAreNoCollision() throws Exception {
        String path = "assets/minecraft/font/default.json";
        var r = new PackMerger(97, "t").merge(List.of(src("a", 1, Map.of(path, font("\\ue000", "a:a.png"))), src("b", 2, Map.of(path, font("\\ue001", "b:b.png")))));
        assertTrue(r.entries().stream().noneMatch(e -> e.type().equals("FONT_GLYPH_COLLISION")));
        var same = new PackMerger(97, "t").merge(List.of(src("a", 1, Map.of(path, font("\\ue000", "a:a.png") + " ")), src("b", 2, Map.of(path, font("\\ue000", "a:a.png")))));
        assertTrue(same.entries().stream().noneMatch(e -> e.type().equals("FONT_GLYPH_COLLISION")), "the same provider twice is deduplicated, not a collision");
    }

    @Test void spaceAdvancesClaimCodepointsToo() {
        JsonObject a = JsonParser.parseString("{\"providers\":[{\"type\":\"space\",\"advances\":{\"\\ue010\":4}}]}").getAsJsonObject();
        JsonObject b = JsonParser.parseString(font("\\ue010", "x:y.png")).getAsJsonObject();
        var c = FontGlyphs.collisions(new LinkedHashMap<>(Map.of("a", a)) {{ put("b", b); }});
        assertEquals(1, c.size());
    }

    // ------------------------------------------------------------------ validator

    @Test void danglingReferencesOfCustomNamespacesAreReported() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("assets/minecraft/font/default.json", "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"my:gone.png\",\"ascent\":8,\"height\":8,\"chars\":[\"a\"]},{\"type\":\"bitmap\",\"file\":\"minecraft:font/ascii.png\",\"ascent\":7,\"height\":8,\"chars\":[\"b\"]}]}");
        files.put("assets/minecraft/items/paper.json", "{\"model\":{\"type\":\"minecraft:select\",\"property\":\"minecraft:custom_model_data\",\"cases\":[{\"when\":\"x\",\"model\":{\"type\":\"minecraft:model\",\"model\":\"my:item/missing\"}},{\"when\":\"y\",\"model\":{\"type\":\"minecraft:model\",\"model\":\"my:item/present\"}}],\"fallback\":{\"type\":\"minecraft:model\",\"model\":\"minecraft:item/paper\"}}}");
        files.put("assets/my/models/item/present.json", "{}");
        files.put("assets/minecraft/post_effect/fx.json", "{\"passes\":[{\"vertex_shader\":\"minecraft:post/blit\",\"fragment_shader\":\"my:post/fx\"}]}");
        var r = new PackMerger(97, "t").merge(List.of(src("a", 1, files)));
        List<String> d = r.entries().stream().filter(e -> e.type().equals("DANGLING")).map(PackMerger.Entry::detail).toList();
        assertEquals(3, d.size(), d.toString());
        assertTrue(d.stream().anyMatch(x -> x.contains("assets/my/textures/gone.png")));
        assertTrue(d.stream().anyMatch(x -> x.contains("assets/my/models/item/missing.json")));
        assertTrue(d.stream().anyMatch(x -> x.contains("assets/my/shaders/post/fx.fsh")));
        assertTrue(d.stream().noneMatch(x -> x.contains("present") || x.contains("ascii") || x.contains("blit")));
    }

    @Test void checkJsonReportsPositionAndAcceptsMinecraftLenientSyntax() {
        var bad = PackIntegrityValidator.checkJson("a.json", "{\n  \"a\": 1,\n  \"b\": \n".getBytes(StandardCharsets.UTF_8));
        assertNotNull(bad);
        assertTrue(bad.line() >= 3, bad.describe());
        assertNull(PackIntegrityValidator.checkJson("ok.json", "{\"a\": 1, // comment\n \"b\": 'x'}".getBytes(StandardCharsets.UTF_8)), "lenient like the game");
        assertNotNull(PackIntegrityValidator.checkJson("two.json", "{} {}".getBytes(StandardCharsets.UTF_8)));
        assertNull(PackIntegrityValidator.checkJson("bom.json", "\uFEFF{}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test void skipSourcePolicyDropsTheWholePack() throws Exception {
        MergeRules rules = rules(MergeRules.ShaderPolicy.BLOCK_MERGE, MergeRules.SoundsPolicy.APPEND_SOUNDS_ARRAY, MergeRules.InvalidJson.SKIP_SOURCE, Map.of(), List.of(), 245L << 20);
        var r = new PackMerger(rules).merge(List.of(src("bad", 2, Map.of("assets/x/lang/en_us.json", "{", "assets/x/textures/t.png", "t")), src("good", 1, Map.of("assets/y/textures/u.png", "u"))));
        assertNull(text(r, "assets/x/textures/t.png"), "nothing of the broken source survives");
        assertEquals("u", text(r, "assets/y/textures/u.png"));
        assertEquals(List.of("good"), r.sourceIds());
    }

    // ------------------------------------------------------------------ rules: shaders, sounds, exclude, size, zip

    static final String VSH = "#version 330\n#include <minecraft:projection.glsl>\nvoid main() {\n    texCoord0 = UV0;\n}\n";
    static String hooked(String name) {
        return VSH.replace("#include <minecraft:projection.glsl>\n", "#include <minecraft:projection.glsl>\n// ===== " + name + " BEGIN =====\n#include <" + name.toLowerCase() + ":h.glsl>\n// ===== " + name + " END =====\n");
    }

    @Test void shaderPolicyPriorityDoesNotMergeAndLogsAShaderConflict() throws Exception {
        String path = "assets/minecraft/shaders/core/text.vsh";
        MergeRules rules = rules(MergeRules.ShaderPolicy.PRIORITY, MergeRules.SoundsPolicy.APPEND_SOUNDS_ARRAY, MergeRules.InvalidJson.QUARANTINE_FILE, Map.of(), List.of(), 245L << 20);
        var r = new PackMerger(rules).merge(List.of(src("a", 2, Map.of(path, hooked("AAA"))), src("b", 1, Map.of(path, hooked("BBB")))));
        String out = text(r, path);
        assertTrue(out.contains("AAA") && !out.contains("BBB"));
        assertTrue(r.entries().stream().anyMatch(e -> e.type().equals("SHADER_CONFLICT")));
    }

    @Test void shaderPinBeatsPriority() throws Exception {
        String path = "assets/minecraft/shaders/core/item.vsh";
        MergeRules rules = rules(MergeRules.ShaderPolicy.BLOCK_MERGE, MergeRules.SoundsPolicy.APPEND_SOUNDS_ARRAY, MergeRules.InvalidJson.QUARANTINE_FILE, Map.of(path, "low"), List.of(), 245L << 20);
        var r = new PackMerger(rules).merge(List.of(src("high", 9, Map.of(path, "HIGH")), src("low", 1, Map.of(path, "LOW"))));
        assertEquals("LOW", text(r, path));
        assertTrue(r.entries().stream().anyMatch(e -> e.type().equals("SHADER_PIN")));
    }

    @Test void soundsPolicies() throws Exception {
        String path = "assets/zz/sounds.json";   // not a namespace named like a source: that one would be OWNED by the source
        var a = src("a", 2, Map.of(path, "{\"shot\":{\"sounds\":[\"a:one\"]},\"only_a\":{\"sounds\":[\"a:z\"]}}"));
        var b = src("b", 1, Map.of(path, "{\"shot\":{\"sounds\":[\"b:two\"]},\"only_b\":{\"sounds\":[\"b:z\"]}}"));
        var append = new PackMerger(rules(MergeRules.ShaderPolicy.BLOCK_MERGE, MergeRules.SoundsPolicy.APPEND_SOUNDS_ARRAY, MergeRules.InvalidJson.QUARANTINE_FILE, Map.of(), List.of(), 245L << 20)).merge(List.of(a, b));
        assertEquals(2, JsonParser.parseString(text(append, path)).getAsJsonObject().getAsJsonObject("shot").getAsJsonArray("sounds").size());
        assertTrue(append.entries().stream().anyMatch(e -> e.type().equals("SOUND_COLLISION")));
        var win = new PackMerger(rules(MergeRules.ShaderPolicy.BLOCK_MERGE, MergeRules.SoundsPolicy.HIGHEST_PRIORITY_WINS, MergeRules.InvalidJson.QUARANTINE_FILE, Map.of(), List.of(), 245L << 20)).merge(List.of(a, b));
        JsonObject o = JsonParser.parseString(text(win, path)).getAsJsonObject();
        assertEquals(1, o.getAsJsonObject("shot").getAsJsonArray("sounds").size());
        assertTrue(o.has("only_a") && o.has("only_b"), "events only one pack defines are always kept");
    }

    @Test void excludeGlobsAndTheSizeCeiling() throws Exception {
        MergeRules rules = rules(MergeRules.ShaderPolicy.BLOCK_MERGE, MergeRules.SoundsPolicy.APPEND_SOUNDS_ARRAY, MergeRules.InvalidJson.QUARANTINE_FILE, Map.of(), List.of("**/*.psd", "assets/x/raw/**"), 245L << 20);
        var r = new PackMerger(rules).merge(List.of(src("a", 1, Map.of("assets/x/textures/a.psd", "p", "assets/x/raw/deep/b.png", "b", "assets/x/textures/ok.png", "ok"))));
        assertNull(text(r, "assets/x/textures/a.psd"));
        assertNull(text(r, "assets/x/raw/deep/b.png"));
        assertEquals("ok", text(r, "assets/x/textures/ok.png"));
        MergeRules tiny = rules(MergeRules.ShaderPolicy.BLOCK_MERGE, MergeRules.SoundsPolicy.APPEND_SOUNDS_ARRAY, MergeRules.InvalidJson.QUARANTINE_FILE, Map.of(), List.of(), 10);
        assertThrows(IllegalStateException.class, () -> new PackMerger(tiny).merge(List.of(src("a", 1, Map.of("assets/x/textures/a.png", "x".repeat(5000))))));
    }

    @Test void pngIsStoredJsonIsDeflatedAndStreamedShaMatchesTheFile(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("p.zip");
        byte[] random = new byte[3000];
        new java.util.Random(5).nextBytes(random);
        Map<String, byte[]> raw = new java.util.HashMap<>();
        raw.put("assets/x/textures/a.png", "png-bytes".repeat(50).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        raw.put("assets/x/textures/b.png", random);
        raw.put("assets/x/lang/en_us.json", ("{\"k\":\"" + "v".repeat(500) + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var r = new PackMerger(97, "t").mergeToFile(List.of(new PackSource("a", 1, raw)), out);
        assertNull(r.zip(), "streamed, not held in memory");
        assertEquals(BuildStore.sha1(out), r.sha1());
        assertEquals(Files.size(out), r.sizeBytes());
        try (ZipFile z = new ZipFile(out.toFile())) {
            assertEquals(ZipEntry.DEFLATED, z.getEntry("assets/x/textures/a.png").getMethod(), "a compressible binary is deflated");
            assertEquals(ZipEntry.STORED, z.getEntry("assets/x/textures/b.png").getMethod(), "random bytes do not compress: stored with an exact CRC");
            assertEquals(ZipEntry.DEFLATED, z.getEntry("assets/x/lang/en_us.json").getMethod());
            assertEquals("png-bytes".repeat(50), new String(z.getInputStream(z.getEntry("assets/x/textures/a.png")).readAllBytes()));
        }
    }

    @Test void mcmetaDefaultsToTheProvenIntegerFormAndArraysAreOptIn() throws Exception {
        MergeRules withArrays = new MergeRules("d", 97, 1, 0, MergeRules.ShaderPolicy.BLOCK_MERGE, Map.of(), MergeRules.SoundsPolicy.APPEND_SOUNDS_ARRAY, MergeRules.InvalidJson.QUARANTINE_FILE, List.of(), 245L << 20, Set.of("png"));
        JsonObject p = JsonParser.parseString(text(new PackMerger(withArrays).merge(List.of()), "pack.mcmeta")).getAsJsonObject().getAsJsonObject("pack");
        assertFalse(p.has("pack_format"));
        assertEquals("[97,1]", p.get("min_format").toString());
        JsonObject d = JsonParser.parseString(text(new PackMerger(MergeRules.defaults()).merge(List.of()), "pack.mcmeta")).getAsJsonObject().getAsJsonObject("pack");
        assertEquals(97, d.get("pack_format").getAsInt());
        assertEquals(97, d.get("min_format").getAsInt());
        assertEquals(97, d.get("max_format").getAsInt());
    }

    @Test void higherPriorityWinsAndTiesAreAlphabetical() throws Exception {
        String p = "assets/x/textures/t.png";
        assertEquals("hi", text(new PackMerger(97, "t").merge(List.of(src("lo", 100, Map.of(p, "lo")), src("hi", 500, Map.of(p, "hi")))), p));
        assertEquals("a", text(new PackMerger(97, "t").merge(List.of(src("b", 5, Map.of(p, "b")), src("a", 5, Map.of(p, "a")))), p), "ties: alphabetical id first");
    }

    // ------------------------------------------------------------------ reading: unwrap, overlays, formats

    static File zip(File dir, String name, Map<String, String> entries) throws Exception {
        File f = new File(dir, name);
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(f))) {
            for (var e : entries.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey())); z.write(e.getValue().getBytes(StandardCharsets.UTF_8)); z.closeEntry(); }
        }
        return f;
    }

    @Test void nestedRootIsUnwrappedEvenWithoutAPackMcmeta(@TempDir File dir) throws Exception {
        var s = PackSource.read("m", 1, zip(dir, "m.zip", Map.of("MyPack/assets/a/lang/en_us.json", "{}", "MyPack/README.txt", "x")), 97, 1, w -> { });
        assertEquals(Set.of("assets/a/lang/en_us.json"), s.files().keySet());
    }

    @Test void overlayFormatBoundsUseMajorAndMinor() {
        JsonObject exact = JsonParser.parseString("{\"min_format\":[97,1],\"max_format\":[97,1]}").getAsJsonObject();
        assertTrue(PackSource.covers(exact, 97, 1));
        assertFalse(PackSource.covers(exact, 97, 0));
        assertFalse(PackSource.covers(exact, 97, 2));
        JsonObject ints = JsonParser.parseString("{\"min_format\":97,\"max_format\":97}").getAsJsonObject();
        assertTrue(PackSource.covers(ints, 97, 1), "a bare max 97 covers every 97.x (CCTV's overlay)");
        assertFalse(PackSource.covers(JsonParser.parseString("{\"min_format\":[97,2],\"max_format\":[98,0]}").getAsJsonObject(), 97, 1));
        assertFalse(PackSource.covers(JsonParser.parseString("{\"min_format\":50,\"max_format\":60}").getAsJsonObject(), 97, 1));
    }

    // ------------------------------------------------------------------ sources: priority prefixes

    @Test void manualPackFilenamePrefixesBecomePriorities() {
        assertEquals(100, SourceRegistry.prefixPriority("100_base_ui"));
        assertEquals(900, SourceRegistry.prefixPriority("900-custom_tweaks"));
        assertNull(SourceRegistry.prefixPriority("my_pack"));
        assertNull(SourceRegistry.prefixPriority("12345_toolong"));
        assertEquals("base_ui", SourceRegistry.stripPrefix("100_base_ui"));
        assertEquals("my_pack", SourceRegistry.stripPrefix("my_pack"));
        assertEquals("my_pack", SourceRegistry.normalise(" My.Pack "));
    }

    @Test void priorityResolution() {
        Map<String, Integer> defaults = Map.of("firearms", 500, "cctv", 200), none = Map.of();
        assertEquals(500, SourceRegistry.resolvePriority(none, defaults, "firearms", 10, false, 450), "a plugin's own suggestion yields to default-priorities");
        assertEquals(650, SourceRegistry.resolvePriority(none, defaults, "pctest", 650, false, 450), "an unlisted plugin keeps the priority it registered with");
        assertEquals(450, SourceRegistry.resolvePriority(none, defaults, "unknown", null, false, 450), "auto-priority");
        assertEquals(777, SourceRegistry.resolvePriority(none, defaults, "extra", 777, true, 450), "a value written in sources.yml beats the defaults");
        assertEquals(100, SourceRegistry.resolvePriority(Map.of("firearms", 100), defaults, "firearms", 777, true, 450), "/packcombiner priority beats everything");
        assertEquals(500, SourceRegistry.resolvePriority(none, defaults, "firearms/hud", null, false, 450), "id/sub-id uses the plugin's default");
    }

    // ------------------------------------------------------------------ last known good

    @Test void lastKnownGoodSurvivesAFailedBuildAndARestart(@TempDir Path dir) throws Exception {
        BuildStore store = new BuildStore(dir);
        Path t1 = store.tmpFile();
        var r1 = new PackMerger(97, "t").mergeToFile(List.of(src("a", 1, Map.of("assets/x/lang/en_us.json", "{\"a\":\"1\"}"))), t1);
        var a1 = store.promote(t1, r1.sha1(), r1.sourceIds(), r1.files(), 3);
        assertTrue(Files.isRegularFile(store.lastKnownGood()));
        // a build that fails after writing its temp file (size ceiling) must change nothing that is served
        Path t2 = store.tmpFile();
        MergeRules tiny = rules(MergeRules.ShaderPolicy.BLOCK_MERGE, MergeRules.SoundsPolicy.APPEND_SOUNDS_ARRAY, MergeRules.InvalidJson.QUARANTINE_FILE, Map.of(), List.of(), 10);
        assertThrows(IllegalStateException.class, () -> new PackMerger(tiny).mergeToFile(List.of(src("a", 1, Map.of("assets/x/lang/en_us.json", "{\"a\":\"2\"}"))), t2));
        assertFalse(Files.exists(t2), "the failed temp file is removed");
        // "restart": a fresh store serves build 1 at once
        BuildStore after = new BuildStore(dir);
        var prev = after.loadPrevious();
        assertNotNull(prev);
        assertEquals(a1.sha1(), prev.sha1());
        assertEquals(1, prev.sources());
        // active.json gone: the last-known-good file itself is used
        Files.delete(dir.resolve("active.json"));
        assertEquals(a1.sha1(), after.loadPrevious().sha1());
        // a corrupted active file is not trusted
        Files.writeString(a1.file(), "garbage");
        assertEquals(BuildStore.sha1(store.lastKnownGood()), after.loadPrevious().sha1());
    }

    @Test void cleanupKeepsTheNewestBuildsAndNeverTheServedOneAway(@TempDir Path dir) throws Exception {
        BuildStore store = new BuildStore(dir);
        BuildStore.Active last = null;
        for (int i = 0; i < 5; i++) {
            Path t = store.tmpFile();
            var r = new PackMerger(97, "t").mergeToFile(List.of(src("a", 1, Map.of("assets/x/lang/en_us.json", "{\"i\":\"" + i + "\"}"))), t);
            last = store.promote(t, r.sha1(), r.sourceIds(), r.files(), 2);
            Files.setLastModifiedTime(last.file(), java.nio.file.attribute.FileTime.fromMillis(1_000_000L + i * 1000L));
        }
        try (var s = Files.list(dir)) { assertEquals(2, s.filter(p -> p.getFileName().toString().startsWith("merged_")).count()); }
        assertTrue(Files.exists(last.file()));
    }

    // ------------------------------------------------------------------ dedicated http server

    @Test void httpServerRoutesAndHeaders(@TempDir Path dir) throws Exception {
        Path pack = dir.resolve("p.zip");
        byte[] data = "PK-not-really-a-zip".repeat(100).getBytes(StandardCharsets.UTF_8);
        Files.write(pack, data);
        String sha = "0123456789abcdef0123456789abcdef01234567";
        PackHttpServer srv = new PackHttpServer(new PackHttpServer.Settings("127.0.0.1", 0, 2, 10, 5, 0, false));
        srv.start();
        try {
            srv.activate(new PackHttpServer.ActivePack(sha, pack, data.length, 1L));
            HttpClient c = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + srv.port();
            var get = c.send(HttpRequest.newBuilder(URI.create(base + "/pack/" + sha + ".zip")).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, get.statusCode());
            assertArrayEquals(data, get.body());
            assertEquals("\"" + sha + "\"", get.headers().firstValue("ETag").orElse(""));
            assertTrue(get.headers().firstValue("Cache-Control").orElse("").contains("immutable"));
            assertEquals("application/zip", get.headers().firstValue("Content-Type").orElse(""));
            var head = c.send(HttpRequest.newBuilder(URI.create(base + "/pack/" + sha + ".zip")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, head.statusCode());
            assertEquals(String.valueOf(data.length), head.headers().firstValue("Content-Length").orElse(""));
            assertEquals(304, c.send(HttpRequest.newBuilder(URI.create(base + "/pack/" + sha + ".zip")).header("If-None-Match", "\"" + sha + "\"").build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(404, c.send(HttpRequest.newBuilder(URI.create(base + "/pack/" + "f".repeat(40) + ".zip")).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "stale hash");
            assertEquals(405, c.send(HttpRequest.newBuilder(URI.create(base + "/pack/" + sha + ".zip")).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            var health = c.send(HttpRequest.newBuilder(URI.create(base + "/health")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertTrue(health.body().contains("\"status\":\"ok\"") && health.body().contains(sha));
            // hot swap without rebinding
            srv.activate(new PackHttpServer.ActivePack("e".repeat(40), pack, data.length, 2L));
            assertEquals(404, c.send(HttpRequest.newBuilder(URI.create(base + "/pack/" + sha + ".zip")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(200, c.send(HttpRequest.newBuilder(URI.create(base + "/pack/" + "e".repeat(40) + ".zip")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        } finally { srv.stop(); }
        assertFalse(srv.running());
    }

    @Test void httpServerRateLimitsPerIp(@TempDir Path dir) throws Exception {
        PackHttpServer srv = new PackHttpServer(new PackHttpServer.Settings("127.0.0.1", 0, 2, 10, 5, 3, false));
        srv.start();
        try {
            HttpClient c = HttpClient.newHttpClient();
            int rejected = 0;
            for (int i = 0; i < 8; i++) if (c.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + srv.port() + "/health")).build(), HttpResponse.BodyHandlers.ofString()).statusCode() == 429) rejected++;
            assertTrue(rejected >= 4, "after 3 requests per minute the rest get 429, got " + rejected);
        } finally { srv.stop(); }
    }
}
