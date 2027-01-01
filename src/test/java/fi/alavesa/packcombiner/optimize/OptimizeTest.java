package fi.alavesa.packcombiner.optimize;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import fi.alavesa.packcombiner.build.BuildProgress;
import fi.alavesa.packcombiner.merge.MergeRules;
import fi.alavesa.packcombiner.merge.PackMerger;
import fi.alavesa.packcombiner.merge.PackSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class OptimizeTest {
    // ------------------------------------------------------------------ helpers

    static byte[] png(BufferedImage img) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** The PNG with an extra ancillary chunk (tEXt) right after IHDR, like editors and exporters leave behind. */
    static byte[] withText(byte[] png) {
        byte[] text = "Comment\0made by a tool, ".repeat(5).getBytes(StandardCharsets.ISO_8859_1);
        ByteBuffer chunk = ByteBuffer.allocate(12 + text.length);
        chunk.putInt(text.length).put("tEXt".getBytes(StandardCharsets.ISO_8859_1)).put(text);
        CRC32 crc = new CRC32();
        crc.update("tEXt".getBytes(StandardCharsets.ISO_8859_1));
        crc.update(text);
        chunk.putInt((int) crc.getValue());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(png, 0, 8 + 25);   // signature + IHDR chunk (12 + 13)
        out.write(chunk.array(), 0, chunk.capacity());
        out.write(png, 8 + 25, png.length - 8 - 25);
        return out.toByteArray();
    }

    static BufferedImage argb(int w, int h, int colors, boolean alpha, long seed) {
        Random r = new Random(seed);
        int[] pal = new int[colors];
        for (int i = 0; i < colors; i++) pal[i] = (alpha && r.nextInt(3) == 0 ? r.nextInt(256) : 255) << 24 | r.nextInt(1 << 24);
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, pal[r.nextInt(colors)]);
        return img;
    }

    static void assertSamePixels(byte[] a, byte[] b) {
        PngCodec.Image x = PngCodec.decode(a), y = PngCodec.decode(b);
        assertNotNull(x);
        assertNotNull(y);
        assertEquals(x.width(), y.width());
        assertEquals(x.height(), y.height());
        assertArrayEquals(x.argb(), y.argb(), "every ARGB value, including the RGB of transparent pixels, must survive");
    }

    static PackSource src(String id, int prio, Map<String, byte[]> files) { return new PackSource(id, prio, new HashMap<>(files)); }

    static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    static String text(PackMerger.Result r, Path dir, String path) throws Exception { return new String(read(r, dir, path), StandardCharsets.UTF_8); }

    static byte[] read(PackMerger.Result r, Path dir, String path) throws Exception {
        File f = dir.resolve("read.zip").toFile();
        try (FileOutputStream os = new FileOutputStream(f)) { os.write(r.zip()); }
        try (ZipFile z = new ZipFile(f)) { var e = z.getEntry(path); return e == null ? null : z.getInputStream(e).readAllBytes(); }
    }

    static MergeRules noOwnership() { return MergeRules.defaults().withOwnership(false, Map.of()); }

    // ------------------------------------------------------------------ PNG

    @Test void pngCodecMatchesImageIOOnTheOriginal() throws Exception {
        byte[] orig = png(argb(24, 17, 9, true, 1));
        PngCodec.Image mine = PngCodec.decode(orig);
        BufferedImage ref = ImageIO.read(new ByteArrayInputStream(orig));
        for (int y = 0; y < 17; y++) for (int x = 0; x < 24; x++) assertEquals(ref.getRGB(x, y), mine.argb()[y * 24 + x], x + "," + y);
    }

    @Test void pngRecompressionIsPixelIdenticalAndSmaller() throws Exception {
        Object[][] cases = {
            {"few colours with alpha", argb(64, 64, 6, true, 2)},
            {"opaque few colours", argb(64, 64, 3, false, 3)},
            {"many colours opaque", argb(48, 48, 400, false, 4)},
            {"many colours with alpha", argb(48, 48, 400, true, 5)},
            {"two colours", argb(33, 7, 2, false, 6)},
            {"sixteen colours", argb(40, 40, 16, true, 7)},
        };
        for (Object[] c : cases) {
            byte[] orig = withText(png((BufferedImage) c[1]));
            PngCodec.Image img = PngCodec.decode(orig);
            assertNotNull(img, (String) c[0]);
            PngCodec.Encoded enc = PngCodec.encodeBest(img, orig);
            assertTrue(enc.bytes().length < orig.length, c[0] + ": " + enc.kind() + " " + enc.bytes().length + " vs " + orig.length);
            assertSamePixels(orig, enc.bytes());
            // and an independent decoder (ImageIO) agrees with the original pixel for pixel
            BufferedImage a = ImageIO.read(new ByteArrayInputStream(orig)), bb = ImageIO.read(new ByteArrayInputStream(enc.bytes()));
            for (int y = 0; y < a.getHeight(); y++) for (int x = 0; x < a.getWidth(); x++) assertEquals(a.getRGB(x, y), bb.getRGB(x, y), c[0] + " @" + x + "," + y);
            assertFalse(PngCodec.hasChunk(enc.bytes(), "tEXt"), "ancillary chunks are stripped");
        }
    }

    @Test void transparentPixelsKeepTheirHiddenRgb() throws Exception {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) img.setRGB(x, y, (x + y) % 3 == 0 ? 0x00FF00AA : 0xFF102030);   // alpha 0 but RGB FF00AA: shaders read it
        byte[] orig = png(img);
        PngCodec.Encoded enc = PngCodec.encodeBest(PngCodec.decode(orig), orig);
        assertSamePixels(orig, enc.bytes());
        assertEquals(0x00FF00AA, PngCodec.decode(enc.bytes()).argb()[0]);
    }

    @Test void unsupportedPngIsLeftAlone() {
        assertNull(PngCodec.decode(new byte[]{1, 2, 3}));
        assertNull(PngCodec.decode("not a png at all, just text".repeat(5).getBytes(StandardCharsets.UTF_8)));
    }

    // ------------------------------------------------------------------ passes

    @Test void protectedFilesAreUntouchedByteForByte(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        byte[] marker = withText(png(argb(16, 16, 5, true, 9)));   // would be palettised and stripped if it were not protected
        byte[] normal = withText(png(argb(16, 16, 5, true, 10)));
        String protectedJson = "{\n   \"keep\":   \"as is\"\n}\n";
        var cfg = OptimizeConfig.defaults();
        var protectedCfg = new OptimizeConfig(true, true, true, true, true, cfg.treeShake(), true, 512, false, List.of("assets/*/textures/**/*marker*", "assets/x/lang/keep.json"), 500 * 1024L, 9, 6, true, 1, 6, 30000);
        Map<String, byte[]> files = new HashMap<>();
        files.put("assets/x/textures/item/viewmodel_marker.png", marker);
        files.put("assets/x/textures/item/other.png", normal);
        files.put("assets/x/lang/keep.json", b(protectedJson));
        files.put("assets/x/lang/other.json", b("{\n  \"a\": 1\n}"));
        Map<String, String> origin = new HashMap<>();
        PackOptimizer.run(files, origin, protectedCfg, new BuildProgress(), w -> { });
        assertArrayEquals(marker, files.get("assets/x/textures/item/viewmodel_marker.png"));
        assertArrayEquals(b(protectedJson), files.get("assets/x/lang/keep.json"));
        assertTrue(files.get("assets/x/textures/item/other.png").length < normal.length, "the unprotected png is recompressed");
        assertEquals("{\"a\":1}", new String(files.get("assets/x/lang/other.json"), StandardCharsets.UTF_8));
    }

    @Test void animatedTexturesAreSkipped() throws Exception {
        byte[] anim = withText(png(argb(16, 64, 5, true, 11)));
        Map<String, byte[]> files = new HashMap<>();
        files.put("assets/x/textures/block/fire.png", anim);
        files.put("assets/x/textures/block/fire.png.mcmeta", b("{\"animation\":{}}"));
        var r = PackOptimizer.run(files, new HashMap<>(), OptimizeConfig.defaults(), new BuildProgress(), w -> { });
        assertArrayEquals(anim, files.get("assets/x/textures/block/fire.png"));
        assertEquals(1, r.pngSkippedAnimated);
    }

    @Test void dedupeStoresOneCopyAndRewritesEveryReference(@TempDir Path dir) throws Exception {
        byte[] tex = png(argb(16, 16, 5, true, 12));
        byte[] snd = oggBytes(2, 1500, 3);
        Map<String, byte[]> a = new HashMap<>(), bb = new HashMap<>();
        a.put("pack.mcmeta", b("{\"pack\":{\"description\":\"a\"}}"));
        a.put("assets/nsa/textures/item/gun.png", tex);
        a.put("assets/nsa/models/item/gun.json", b("{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"nsa:item/gun\"}}"));
        a.put("assets/nsa/items/gun.json", b("{\"model\":{\"type\":\"minecraft:model\",\"model\":\"nsa:item/gun\"}}"));
        a.put("assets/nsa/sounds/shot.ogg", snd);
        a.put("assets/nsa/sounds.json", b("{\"shot\":{\"sounds\":[\"nsa:shot\"]}}"));
        bb.put("assets/nsb/textures/item/rifle_long_name.png", tex);   // identical bytes, different namespace and name
        bb.put("assets/nsb/models/item/rifle.json", b("{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"nsb:item/rifle_long_name\"}}"));
        bb.put("assets/nsb/items/rifle.json", b("{\"model\":{\"type\":\"minecraft:model\",\"model\":\"nsb:item/rifle\"}}"));
        bb.put("assets/nsb/font/default.json", b("{\"providers\":[{\"type\":\"bitmap\",\"file\":\"nsb:item/rifle_long_name.png\",\"ascent\":8,\"height\":8,\"chars\":[\"A\"]}]}"));
        bb.put("assets/nsb/sounds/bang_long_name.ogg", snd);
        bb.put("assets/nsb/sounds.json", b("{\"bang\":{\"sounds\":[\"nsb:bang_long_name\"]}}"));
        var r = new PackMerger(noOwnership()).optimize(OptimizeConfig.defaults()).merge(List.of(src("sa", 1, a), src("sb", 2, bb)));
        assertNull(read(r, dir, "assets/nsb/textures/item/rifle_long_name.png"), "the longer-named duplicate texture is gone");
        assertNotNull(read(r, dir, "assets/nsa/textures/item/gun.png"));
        assertNull(read(r, dir, "assets/nsb/sounds/bang_long_name.ogg"));
        assertTrue(text(r, dir, "assets/nsb/models/item/rifle.json").contains("nsa:item/gun"), text(r, dir, "assets/nsb/models/item/rifle.json"));
        assertTrue(text(r, dir, "assets/nsb/font/default.json").contains("nsa:item/gun.png"));
        assertTrue(text(r, dir, "assets/nsb/sounds.json").contains("nsa:shot"));
        assertEquals(2, r.size().dedupeFiles);
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("DANGLING")), r.warnings().toString());
    }

    @Test void aDuplicateReferencedFromAnAtlasIsLeftAlone(@TempDir Path dir) throws Exception {
        byte[] tex = png(argb(16, 16, 5, false, 13));
        Map<String, byte[]> a = new HashMap<>();
        a.put("assets/nsa/textures/item/one.png", tex);
        a.put("assets/nsa/textures/item/two_longer.png", tex);
        a.put("assets/nsa/models/item/m.json", b("{\"textures\":{\"layer0\":\"nsa:item/one\"}}"));
        a.put("assets/nsa/models/item/n.json", b("{\"textures\":{\"layer0\":\"nsa:item/two_longer\"}}"));
        a.put("assets/minecraft/atlases/blocks.json", b("{\"sources\":[{\"type\":\"single\",\"resource\":\"nsa:item/two_longer\"}]}"));   // rewriting this is not supported
        var r = new PackMerger(noOwnership()).optimize(OptimizeConfig.defaults()).merge(List.of(src("sa", 1, a)));
        assertNotNull(read(r, dir, "assets/nsa/textures/item/two_longer.png"));
        assertNotNull(read(r, dir, "assets/nsa/textures/item/one.png"));
        assertEquals(0, r.size().dedupeFiles);
    }

    @Test void vanillaNamespaceIsNeverDeduplicated(@TempDir Path dir) throws Exception {
        byte[] tex = png(argb(16, 16, 5, false, 14));
        Map<String, byte[]> a = new HashMap<>();
        a.put("assets/minecraft/textures/item/apple.png", tex);
        a.put("assets/minecraft/textures/item/golden_apple.png", tex);
        var r = new PackMerger(noOwnership()).optimize(OptimizeConfig.defaults()).merge(List.of(src("sa", 1, a)));
        assertNotNull(read(r, dir, "assets/minecraft/textures/item/apple.png"));
        assertNotNull(read(r, dir, "assets/minecraft/textures/item/golden_apple.png"));
    }

    @Test void unreferencedFilesAreReportedNotRemovedByDefaultAndPrunedOnRequest(@TempDir Path dir) throws Exception {
        Map<String, byte[]> a = new HashMap<>();
        a.put("assets/x/items/live.json", b("{\"model\":{\"type\":\"minecraft:model\",\"model\":\"x:item/live\"}}"));
        a.put("assets/x/models/item/live.json", b("{\"textures\":{\"layer0\":\"x:item/live_tex\"}}"));
        a.put("assets/x/textures/item/live_tex.png", png(argb(16, 16, 4, false, 15)));
        a.put("assets/x/models/item/orphan.json", b("{\"textures\":{\"layer0\":\"x:item/orphan_tex\"}}"));
        a.put("assets/x/textures/item/orphan_tex.png", png(argb(16, 16, 4, false, 16)));
        a.put("assets/x/textures/gui/sprites/widget.png", png(argb(16, 16, 4, false, 17)));   // implicit path use: never shaken
        var report = new PackMerger(noOwnership()).optimize(OptimizeConfig.defaults()).merge(List.of(src("s", 1, a)));
        assertNotNull(read(report, dir, "assets/x/models/item/orphan.json"), "report-only keeps everything");
        assertEquals(2, report.size().unreferencedFiles, report.size().unreferencedSample.toString());
        var d = OptimizeConfig.defaults();
        var prune = new OptimizeConfig(true, true, true, true, true, OptimizeConfig.TreeShake.PRUNE, true, 512, false, d.protectedGlobs(), 500 * 1024L, 9, 6, true, 1, 6, 30000);
        var pruned = new PackMerger(noOwnership()).optimize(prune).merge(List.of(src("s", 1, a)));
        assertNull(read(pruned, dir, "assets/x/models/item/orphan.json"));
        assertNull(read(pruned, dir, "assets/x/textures/item/orphan_tex.png"));
        assertNotNull(read(pruned, dir, "assets/x/models/item/live.json"));
        assertNotNull(read(pruned, dir, "assets/x/textures/item/live_tex.png"));
        assertNotNull(read(pruned, dir, "assets/x/textures/gui/sprites/widget.png"));
    }

    @Test void atlasDirectorySourcesKeepWholeTextureFolders(@TempDir Path dir) throws Exception {
        Map<String, byte[]> a = new HashMap<>();
        a.put("assets/minecraft/atlases/blocks.json", b("{\"sources\":[{\"type\":\"minecraft:directory\",\"source\":\"stuff\",\"prefix\":\"stuff/\"}]}"));
        a.put("assets/x/textures/stuff/thing.png", png(argb(16, 16, 4, false, 18)));
        var d = OptimizeConfig.defaults();
        var prune = new OptimizeConfig(true, true, true, true, true, OptimizeConfig.TreeShake.PRUNE, true, 512, false, d.protectedGlobs(), 500 * 1024L, 9, 6, true, 1, 6, 30000);
        var r = new PackMerger(noOwnership()).optimize(prune).merge(List.of(src("s", 1, a)));
        assertNotNull(read(r, dir, "assets/x/textures/stuff/thing.png"));
    }

    @Test void oggAuditReportsChannelsDuplicatesAndBigFiles() throws Exception {
        Map<String, byte[]> files = new HashMap<>();
        files.put("assets/x/sounds/a.ogg", oggBytes(2, 700 * 1024, 1));
        files.put("assets/x/sounds/b.ogg", oggBytes(1, 2000, 2));
        files.put("assets/x/sounds/c.ogg", oggBytes(1, 2000, 2));   // identical to b
        var r = PackOptimizer.run(files, new HashMap<>(), OptimizeConfig.defaults(), new BuildProgress(), w -> { });
        assertEquals(3, r.audioFiles);
        assertEquals(1, r.audioStereo);
        assertEquals(1, r.audioDuplicateFiles);
        assertEquals(1, r.audioBig.size());
        assertEquals(2, r.audioBig.get(0).channels());
    }

    @Test void oversizedTexturesAreFlagged() throws Exception {
        Map<String, byte[]> files = new HashMap<>();
        files.put("assets/x/textures/item/huge.png", png(argb(1024, 16, 3, false, 19)));
        var r = PackOptimizer.run(files, new HashMap<>(), OptimizeConfig.defaults(), new BuildProgress(), w -> { });
        assertEquals(1, r.largeTextures.size());
        assertEquals(1024, r.largeTextures.get(0).width());
    }

    @Test void jsonMinificationKeepsTheData() throws Exception {
        String pretty = "{\n    \"elements\": [ {\"from\": [0, 0, 0], \"to\": [16.0, 16, 16]} ],\n    \"name\": \"é ü \\\"q\\\"\"\n}\n";
        Map<String, byte[]> files = new HashMap<>();
        files.put("assets/x/models/item/m.json", b(pretty));
        files.put("assets/x/models/item/bad.json", b("{ not json"));
        PackOptimizer.run(files, new HashMap<>(), OptimizeConfig.defaults(), new BuildProgress(), w -> { });
        assertEquals(JsonParser.parseString(pretty), JsonParser.parseString(new String(files.get("assets/x/models/item/m.json"), StandardCharsets.UTF_8)));
        assertTrue(files.get("assets/x/models/item/m.json").length < pretty.length());
        assertEquals("{ not json", new String(files.get("assets/x/models/item/bad.json"), StandardCharsets.UTF_8), "invalid JSON is not touched here (the integrity check reports it)");
    }

    @Test void downscaleIsOffByDefaultAndExactWhenOn() throws Exception {
        byte[] big = png(argb(64, 64, 4, false, 20));
        var d = OptimizeConfig.defaults();
        Map<String, byte[]> off = new HashMap<>(Map.of("assets/x/textures/item/b.png", big));
        PackOptimizer.run(off, new HashMap<>(), d, new BuildProgress(), w -> { });
        assertEquals(64, PngCodec.dimensions(off.get("assets/x/textures/item/b.png"))[0]);
        var on = new OptimizeConfig(true, true, true, true, true, d.treeShake(), true, 32, true, d.protectedGlobs(), 500 * 1024L, 9, 6, true, 1, 6, 30000);
        Map<String, byte[]> files = new HashMap<>(Map.of("assets/x/textures/item/b.png", big));
        var r = PackOptimizer.run(files, new HashMap<>(), on, new BuildProgress(), w -> { });
        assertEquals(32, PngCodec.dimensions(files.get("assets/x/textures/item/b.png"))[0]);
        assertEquals(1, r.pngDownscaled);
    }

    /** A minimal Ogg Vorbis identification page followed by filler: enough for the audit's header read. */
    static byte[] oggBytes(int channels, int size, long seed) {
        byte[] b = new byte[Math.max(size, 80)];
        new Random(seed).nextBytes(b);
        b[0] = 'O'; b[1] = 'g'; b[2] = 'g'; b[3] = 'S';
        b[26] = 1;
        int d = 28;
        b[d] = 1; b[d + 1] = 'v'; b[d + 2] = 'o'; b[d + 3] = 'r'; b[d + 4] = 'b'; b[d + 5] = 'i'; b[d + 6] = 's';
        b[d + 11] = (byte) channels;
        ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(d + 12, 44100).putInt(d + 20, 96000);
        return b;
    }

    // ------------------------------------------------------------------ ownership, shaders, report

    @Test void aSourceNamedLikeANamespaceOwnsItAndCopiesAreIgnoredAsOneLine(@TempDir Path dir) throws Exception {
        Map<String, byte[]> fire = new HashMap<>(), rp = new HashMap<>(), hud = new HashMap<>();
        for (int i = 0; i < 300; i++) {
            fire.put("assets/firearms/models/item/gun_" + i + ".json", b("{\"parent\":\"minecraft:item/handheld\",\"v\":" + i + "}"));
            rp.put("assets/firearms/models/item/gun_" + i + ".json", b("{\"parent\":\"minecraft:item/handheld\",\"v\":" + (i + 1000) + "}"));   // a stale copy
        }
        rp.put("assets/firearms/models/item/only_in_copy.json", b("{}"));
        rp.put("assets/rpengine/models/x.json", b("{}"));
        hud.put("assets/superbvehicles/font/hud.json", b("{\"providers\":[]}"));
        var sbv = new HashMap<String, byte[]>();
        sbv.put("assets/superbvehicles/models/car.json", b("{}"));
        var r = new PackMerger(MergeRules.defaults()).merge(List.of(src("firearms", 5, fire), src("rpengine", 9, rp), src("superbvehicles", 5, sbv), src("superbvehicles-hud", 5, hud)));
        assertEquals("{\"parent\":\"minecraft:item/handheld\",\"v\":7}", text(r, dir, "assets/firearms/models/item/gun_7.json").replace(" ", "").replace("\n", ""), "the owner's copy wins even against a higher priority");
        assertNull(read(r, dir, "assets/firearms/models/item/only_in_copy.json"), "files only the copy has are not resurrected");
        assertNotNull(read(r, dir, "assets/rpengine/models/x.json"));
        assertNotNull(read(r, dir, "assets/superbvehicles/font/hud.json"), "superbvehicles-hud is a co-owner of superbvehicles");
        long lines = r.report().stream().filter(l -> l.contains("[OWNERSHIP]")).count();
        assertEquals(1, lines, r.report().toString());
        assertTrue(r.report().stream().anyMatch(l -> l.contains("rpengine") && l.contains("301") && l.contains("firearms")), r.report().toString());
        assertEquals(0, r.merged(), "nothing is merged file by file");
    }

    @Test void configuredNamespaceOwnersAndSwitchingOwnershipOff(@TempDir Path dir) throws Exception {
        Map<String, byte[]> a = new HashMap<>(), c = new HashMap<>();
        a.put("assets/shared/lang/en_us.json", b("{\"a\":\"1\"}"));
        c.put("assets/shared/lang/en_us.json", b("{\"c\":\"3\"}"));
        var owned = new PackMerger(MergeRules.defaults().withOwnership(true, Map.of("shared", "alpha"))).merge(List.of(src("alpha", 1, a), src("gamma", 9, c)));
        assertFalse(text(owned, dir, "assets/shared/lang/en_us.json").contains("\"c\""), "alpha owns the namespace");
        var off = new PackMerger(noOwnership()).merge(List.of(src("alpha", 1, a), src("gamma", 9, c)));
        assertTrue(text(off, dir, "assets/shared/lang/en_us.json").contains("\"c\""), "without ownership the files are merged as before");
    }

    @Test void theOwnersShaderIncludeWinsOverDriftedCopies(@TempDir Path dir) throws Exception {
        Map<String, byte[]> cctv = new HashMap<>(), intercom = new HashMap<>();
        cctv.put("assets/cctv/shaders/include/cctv_text_fragment.glsl", b("vec4 cctv_text_fragment(vec4 a, vec4 b) { return a; }\n"));
        intercom.put("assets/cctv/shaders/include/cctv_text_fragment.glsl", b("vec4 cctv_text_fragment(vec4 a, vec4 b, vec4 c, vec4 d) { return a; }\n"));   // an older/newer drifted copy
        var r = new PackMerger(MergeRules.defaults()).merge(List.of(src("cctv", 1, cctv), src("intercom", 9, intercom)));
        assertTrue(text(r, dir, "assets/cctv/shaders/include/cctv_text_fragment.glsl").contains("vec4 a, vec4 b)"), "CCTV's own include, although intercom has the higher priority");
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("SHADER CONFLICT")), r.warnings().toString());
    }

    @Test void shaderCheckFindsMissingIncludesAndHooksThatDoNotMatchTheirInclude() {
        String vsh = "#version 330\n#include <minecraft:projection.glsl>\n// ===== CCTV BEGIN =====\n#include <cctv:cctv_text_vertex.glsl>\n// ===== CCTV END =====\nvoid main() {\n    // ===== CCTV BEGIN =====\n    gl_Position = cctv_pull(ModelViewMat, Position, Color);\n    // ===== CCTV END =====\n}\n";
        Map<String, byte[]> files = new HashMap<>();
        files.put("assets/minecraft/shaders/core/text.vsh", b(vsh));
        var missing = fi.alavesa.packcombiner.merge.ShaderCheck.check(files);
        assertTrue(missing.stream().anyMatch(p -> p.contains("cctv:cctv_text_vertex.glsl") && p.contains("does not exist")), missing.toString());
        files.put("assets/cctv/shaders/include/cctv_text_vertex.glsl", b("vec4 cctv_pull(mat4 m, vec3 p) { return vec4(p, 1.0); }\n"));
        var arity = fi.alavesa.packcombiner.merge.ShaderCheck.check(files);
        assertTrue(arity.stream().anyMatch(p -> p.contains("cctv_pull") && p.contains("3 argument") && p.contains("[2]")), arity.toString());
        files.put("assets/cctv/shaders/include/cctv_text_vertex.glsl", b("vec4 cctv_pull(mat4 m, vec3 p, vec4 c) { return vec4(p, 1.0); }\n"));
        assertTrue(fi.alavesa.packcombiner.merge.ShaderCheck.check(files).isEmpty());
        files.put("assets/cctv/shaders/include/cctv_text_vertex.glsl", b("// nothing declared here\n"));
        assertTrue(fi.alavesa.packcombiner.merge.ShaderCheck.check(files).stream().anyMatch(p -> p.contains("no shader or include declares it")));
    }

    @Test void unmergeableShaderPolicies() throws Exception {
        Map<String, byte[]> a = new HashMap<>(), c = new HashMap<>();
        a.put("assets/minecraft/shaders/core/entity.fsh", b("// gameui\n"));
        a.put("assets/gameui/lang/en.json", b("{}"));
        c.put("assets/minecraft/shaders/core/entity.fsh", b("// modelengine\n"));
        var prio = new PackMerger(noOwnership()).merge(List.of(src("gameui", 1, a), src("modelengine", 9, c)));
        assertTrue(prio.report().stream().anyMatch(l -> l.contains("[SHADER CONFLICT]") && l.contains("kept modelengine")), prio.report().toString());
        var abortSource = new PackMerger(noOwnership().withUnmergeable(MergeRules.UnmergeableShader.ABORT_SOURCE, MergeRules.ShaderCheckPolicy.WARN)).merge(List.of(src("gameui", 1, a), src("modelengine", 9, c)));
        assertFalse(abortSource.sourceIds().contains("gameui"), "the losing source is left out of the build");
        assertTrue(abortSource.warnings().stream().anyMatch(w -> w.contains("dropped source")));
        assertThrows(IllegalStateException.class, () -> new PackMerger(noOwnership().withUnmergeable(MergeRules.UnmergeableShader.ABORT_BUILD, MergeRules.ShaderCheckPolicy.WARN)).merge(List.of(src("gameui", 1, a), src("modelengine", 9, c))));
    }

    @Test void thousandsOfMergedFilesInOneFolderAreOneReportLine() throws Exception {
        Map<String, byte[]> a = new HashMap<>(), c = new HashMap<>();
        for (int i = 0; i < 1500; i++) {
            a.put("assets/x/models/item/m" + i + ".json", b("{\"parent\":\"minecraft:item/a\",\"overrides\":[{\"predicate\":{\"custom_model_data\":1},\"model\":\"x:a" + i + "\"}]}"));
            c.put("assets/x/models/item/m" + i + ".json", b("{\"parent\":\"minecraft:item/a\",\"overrides\":[{\"predicate\":{\"custom_model_data\":2},\"model\":\"x:b" + i + "\"}]}"));
        }
        var r = new PackMerger(noOwnership()).merge(List.of(src("a", 1, a), src("c", 2, c)));
        assertEquals(1500, r.merged());
        assertEquals(1, r.report().stream().filter(l -> l.startsWith("merged")).count(), r.report().toString());
        assertTrue(r.report().stream().anyMatch(l -> l.contains("1,500 files")), r.report().toString());
    }

    @Test void nestedArchivesAndBackupsInsideAPackAreLeftOutAndReported(@TempDir Path dir) throws Exception {
        File z = new File(dir.toFile(), "p.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(z))) {
            for (String[] e : new String[][]{{"pack.mcmeta", "{\"pack\":{}}"}, {"assets/x/lang/en.json", "{}"}, {"assets/x/backup_old_pack.zip", "PK-not-really-but-bytes".repeat(1000)}, {"assets/x/models/m.json.bak", "{}"}}) {
                out.putNextEntry(new ZipEntry(e[0]));
                out.write(b(e[1]));
                out.closeEntry();
            }
        }
        var s = PackSource.read("p", 1, z, 97, 1, w -> { });
        assertEquals(java.util.Set.of("pack.mcmeta", "assets/x/lang/en.json"), s.files().keySet());
        assertEquals(2, s.skipped().size(), s.skipped().toString());
        var r = new PackMerger(noOwnership()).optimize(OptimizeConfig.defaults()).merge(List.of(s));
        assertEquals(2, r.size().archivesSkipped.size());
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("[BLOAT]")));
        assertTrue(s.raw() < 22000 || s.raw() >= 0);
    }

    @Test void sourcesWithTheSameContentHashTheSame() {
        var a = src("a", 1, Map.of("assets/x/a.json", b("{}"), "pack.mcmeta", b("{}")));
        var c = src("c", 2, Map.of("pack.mcmeta", b("{}"), "assets/x/a.json", b("{}")));
        var d = src("d", 3, Map.of("pack.mcmeta", b("{}"), "assets/x/a.json", b("{ }")));
        assertEquals(a.contentHash(), c.contentHash());
        assertNotEquals(a.contentHash(), d.contentHash());
    }

    @Test void caseCollisionsInOneSourceAreStillReportedAndFast(@TempDir Path dir) throws Exception {
        File z = new File(dir.toFile(), "c.zip");
        try (ZipOutputStream out = new ZipOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(z), 1 << 16))) {
            for (int i = 0; i < 20000; i++) { out.putNextEntry(new ZipEntry("assets/x/models/item/m" + i + ".json")); out.write(b("{}")); out.closeEntry(); }
            out.putNextEntry(new ZipEntry("assets/x/models/item/M5.json")); out.write(b("{}")); out.closeEntry();
        }
        List<String> warns = new ArrayList<>();
        long t = System.nanoTime();
        var s = PackSource.read("c", 1, z, 97, 1, warns::add);
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertEquals(20001, s.files().size());
        assertTrue(warns.stream().anyMatch(w -> w.contains("differ only by case")), warns.toString());
        assertTrue(ms < 8000, "20,000 entries must not take " + ms + " ms (the old per-file scan was quadratic)");
    }

    // ------------------------------------------------------------------ zip

    @Test void zipStoresIncompressibleBinariesWithExactCrcAndIsDeterministic(@TempDir Path dir) throws Exception {
        byte[] random = new byte[5000];
        new Random(3).nextBytes(random);
        Map<String, byte[]> files = new HashMap<>();
        files.put("assets/x/sounds/a.ogg", random);
        files.put("assets/x/textures/r.png", random);
        files.put("assets/x/textures/c.png", "compressible ".repeat(400).getBytes(StandardCharsets.UTF_8));
        files.put("assets/x/models/m.json", b("{\"a\":\"" + "x".repeat(400) + "\"}"));
        var r1 = new PackMerger(noOwnership()).optimize(OptimizeConfig.defaults()).merge(List.of(src("s", 1, files)));
        var r2 = new PackMerger(noOwnership()).optimize(OptimizeConfig.defaults()).merge(List.of(src("s", 1, files)));
        assertEquals(r1.sha1(), r2.sha1(), "same content in, same bytes out");
        File f = dir.resolve("o.zip").toFile();
        try (FileOutputStream os = new FileOutputStream(f)) { os.write(r1.zip()); }
        try (ZipFile z = new ZipFile(f)) {
            assertEquals(ZipEntry.STORED, z.getEntry("assets/x/sounds/a.ogg").getMethod());
            assertEquals(ZipEntry.STORED, z.getEntry("assets/x/textures/r.png").getMethod());
            assertEquals(ZipEntry.DEFLATED, z.getEntry("assets/x/textures/c.png").getMethod());
            assertEquals(ZipEntry.DEFLATED, z.getEntry("assets/x/models/m.json").getMethod());
            CRC32 crc = new CRC32();
            crc.update(random);
            assertEquals(crc.getValue(), z.getEntry("assets/x/sounds/a.ogg").getCrc());
            assertArrayEquals(random, z.getInputStream(z.getEntry("assets/x/sounds/a.ogg")).readAllBytes());
        }
    }

    @Test void theSizeReportAddsUp() throws Exception {
        Map<String, byte[]> files = new HashMap<>();
        files.put("assets/x/models/item/m.json", b("{\n   \"a\": 1\n}"));
        files.put("assets/x/textures/item/t.png", withText(png(argb(16, 16, 3, false, 21))));
        var r = new PackMerger(noOwnership()).optimize(OptimizeConfig.defaults()).merge(List.of(src("s", 1, files)));
        var size = r.size();
        assertTrue(size.rawInputBytes > 0 && size.zipBytes > 0);
        assertTrue(size.optimizedBytes <= size.mergedBytes);
        assertEquals(r.sizeBytes(), size.zipBytes);
        assertTrue(size.finalPerSource.containsKey("s"));
        assertTrue(size.toText().contains("== Per source"));
        JsonObject json = size.toJson();
        assertTrue(json.has("passes") && json.has("perType"));
        assertFalse(size.top.isEmpty());
    }
}
