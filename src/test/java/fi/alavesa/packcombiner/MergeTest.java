package fi.alavesa.packcombiner;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import fi.alavesa.packcombiner.merge.PackMerger;
import fi.alavesa.packcombiner.merge.PackSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class MergeTest {
    static final String VANILLA_VSH = """
        #version 330
        #include <minecraft:dynamictransforms.glsl>
        #include <minecraft:projection.glsl>

        layout(location = 0) in vec3 Position;
        layout(location = 2) out vec4 vertexColor;
        layout(location = 3) out vec2 texCoord0;

        void main() {
            gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
            vertexColor = Color;
            texCoord0 = UV0;
        }
        """;

    static String block(String name, String body, String indent) { return indent + "// ===== " + name + " BEGIN =====\n" + indent + body + "\n" + indent + "// ===== " + name + " END =====\n"; }

    /** vanilla + a plugin's hook after the projection include and after the last line of main() */
    static String patched(String vsh, String name) {
        String s = vsh.replace("#include <minecraft:projection.glsl>\n", "#include <minecraft:projection.glsl>\n" + block(name, "#include <" + name.toLowerCase() + ":hook.glsl>", ""));
        return s.replace("    texCoord0 = UV0;\n", "    texCoord0 = UV0;\n" + block(name, name.toLowerCase() + "_call();", "    "));
    }

    static PackSource src(String id, int prio, Map<String, String> files) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        files.forEach((k, v) -> {
            m.put(k, v.getBytes(StandardCharsets.UTF_8));
            // a plugin's hook block includes its own file: a real pack ships it, so the test packs do too
            var inc = java.util.regex.Pattern.compile("#include <([a-z0-9]+):hook\\.glsl>").matcher(v);
            while (inc.find()) m.putIfAbsent("assets/" + inc.group(1) + "/shaders/include/hook.glsl", ("void " + inc.group(1) + "_call() {}\n").getBytes(StandardCharsets.UTF_8));
        });
        return new PackSource(id, prio, m);
    }

    static String text(PackMerger.Result r, String path) throws Exception {
        File f = File.createTempFile("pck", ".zip");
        try { Files.write(f.toPath(), r.zip()); try (ZipFile z = new ZipFile(f)) { var e = z.getEntry(path); return e == null ? null : new String(z.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8); } }
        finally { f.delete(); }
    }

    PackMerger merger() { return new PackMerger(97, "test"); }

    @Test void shadersFromThreePluginsAreAllKept() throws Exception {
        String path = "assets/minecraft/shaders/core/text.vsh";
        var r = merger().merge(List.of(
            src("cctv", 1, Map.of(path, patched(VANILLA_VSH, "CCTV"))),
            src("scp079", 2, Map.of(path, patched(VANILLA_VSH, "SCP079"))),
            src("radio", 3, Map.of(path, patched(VANILLA_VSH, "RADIO")))));
        String out = text(r, path);
        for (String n : new String[]{"CCTV", "SCP079", "RADIO"}) {
            assertTrue(out.contains("// ===== " + n + " BEGIN ====="), n);
            assertTrue(out.contains("#include <" + n.toLowerCase() + ":hook.glsl>"), n);
            assertTrue(out.contains(n.toLowerCase() + "_call();"), n);
        }
        // the vanilla body is present exactly once
        assertEquals(1, out.split("gl_Position = ProjMat", -1).length - 1);
        assertEquals(0, r.conflicts());
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
    }

    @Test void theMostCompleteCopyIsTheBaseSoAdoptedUnmarkedCodeSurvives() throws Exception {
        String path = "assets/minecraft/shaders/core/text.vsh";
        // SuperbVehicles' HUD is inline (no markers) and carried by the Radio/Intercom/SCP079 packs, but not by CCTV's
        String withHud = patched(VANILLA_VSH, "RADIO").replace("    vertexColor = Color;\n", "    vertexColor = Color;\n    sbvHud();\n");
        var r = merger().merge(List.of(src("cctv", 1, Map.of(path, patched(VANILLA_VSH, "CCTV"))), src("radio", 2, Map.of(path, withHud))));
        String out = text(r, path);
        assertTrue(out.contains("sbvHud();"), "the vehicle HUD call must not be dropped");
        assertTrue(out.contains("CCTV BEGIN") && out.contains("RADIO BEGIN"));
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
        // and in the other priority order
        var r2 = merger().merge(List.of(src("radio", 1, Map.of(path, withHud)), src("cctv", 2, Map.of(path, patched(VANILLA_VSH, "CCTV")))));
        assertEquals(text(r, path).replaceAll("\\s", "").length(), text(r2, path).replaceAll("\\s", "").length());
    }

    @Test void copyWithLinesTheBaseLacksIsReported() throws Exception {
        String path = "assets/minecraft/shaders/core/text.vsh";
        String a = patched(VANILLA_VSH, "A").replace("    vertexColor = Color;\n", "    vertexColor = Color;\n    only_in_a();\n");
        String b = patched(VANILLA_VSH, "B").replace("    vertexColor = Color;\n", "    vertexColor = Color;\n    only_in_b();\n    more_in_b();\n");
        var r = merger().merge(List.of(src("a", 1, Map.of(path, a)), src("b", 2, Map.of(path, b))));
        assertTrue(text(r, path).contains("only_in_b();"), "the larger copy is the base");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("only_in_a")), r.warnings().toString());
    }

    @Test void shaderOfAPluginBuiltOnAnotherIsNotDuplicated() throws Exception {
        String path = "assets/minecraft/shaders/core/text.vsh";
        // Intercom's pack carries SCP079's blocks as well as its own
        String both = patched(patched(VANILLA_VSH, "SCP079"), "INTERCOM");
        var r = merger().merge(List.of(src("intercom", 1, Map.of(path, both)), src("scp079", 2, Map.of(path, patched(VANILLA_VSH, "SCP079")))));
        String out = text(r, path);
        assertEquals(2, out.split("// ===== SCP079 BEGIN", -1).length - 1, "SCP079's two blocks once each");
        assertEquals(2, out.split("// ===== INTERCOM BEGIN", -1).length - 1);
    }

    @Test void pluginWithMissingAnchorIsLeftOutWhole() throws Exception {
        String path = "assets/minecraft/shaders/core/text.vsh";
        String odd = patched(VANILLA_VSH, "ODD").replace("    texCoord0 = UV0;\n", "    texCoord0 = UV0 * 2.0;\n");   // its second block now follows a line the base lacks
        var r = merger().merge(List.of(src("cctv", 2, Map.of(path, patched(VANILLA_VSH, "CCTV"))), src("odd", 1, Map.of(path, odd))));
        String out = text(r, path);
        assertTrue(out.contains("CCTV BEGIN"));
        assertFalse(out.contains("ODD BEGIN"), "no half-applied plugin: its #include would be without its call");
        assertFalse(r.warnings().isEmpty());
    }

    @Test void shader262CopyIsDroppedWhen263Exists() throws Exception {
        String path = "assets/minecraft/shaders/core/text.vsh";
        String old = patched(VANILLA_VSH.replace("#include <", "#moj_import <"), "OLD");
        var r = merger().merge(List.of(src("old", 1, Map.of(path, old)), src("cctv", 2, Map.of(path, patched(VANILLA_VSH, "CCTV")))));
        String out = text(r, path);
        assertFalse(out.contains("moj_import"));
        assertTrue(out.contains("CCTV BEGIN"));
    }

    @Test void unmarkedDifferentShadersPriorityWins() throws Exception {
        String path = "assets/minecraft/shaders/core/position.fsh";
        var r = merger().merge(List.of(src("a", 2, Map.of(path, "A")), src("b", 1, Map.of(path, "B"))));
        assertEquals("A", text(r, path), "the HIGHER priority number wins");
        assertEquals(1, r.conflicts());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("[SHADER CONFLICT]")), r.warnings().toString());
    }

    @Test void itemDefinitionsOfTwoPacksKeepEveryVariant() throws Exception {
        String path = "assets/minecraft/items/paper.json";
        String a = """
            {"model":{"type":"minecraft:select","property":"minecraft:custom_model_data","cases":[{"when":"gun_a","model":{"type":"minecraft:model","model":"fa:gun_a"}}],"fallback":{"type":"minecraft:model","model":"minecraft:item/paper"}},"hand_animation_on_swap":false}""";
        String b = """
            {"model":{"type":"minecraft:select","property":"minecraft:custom_model_data","cases":[{"when":"cam","model":{"type":"minecraft:model","model":"cctv:cam"}},{"when":"gun_a","model":{"type":"minecraft:model","model":"fa:gun_a"}}],"fallback":{"type":"minecraft:model","model":"minecraft:item/paper"}}}""";
        String c = """
            {"model":{"type":"minecraft:model","model":"minecraft:item/paper"}}""";
        var r = merger().merge(List.of(src("fa", 3, Map.of(path, a)), src("cctv", 2, Map.of(path, b)), src("plain", 1, Map.of(path, c))));
        JsonObject o = JsonParser.parseString(text(r, path)).getAsJsonObject();
        var cases = o.getAsJsonObject("model").getAsJsonArray("cases");
        assertEquals(2, cases.size());
        assertEquals("gun_a", cases.get(0).getAsJsonObject().get("when").getAsString());
        assertEquals("cam", cases.get(1).getAsJsonObject().get("when").getAsString());
        assertEquals("minecraft:item/paper", o.getAsJsonObject("model").getAsJsonObject("fallback").get("model").getAsString());
        assertFalse(o.get("hand_animation_on_swap").getAsBoolean(), "a gun pack's swap-animation opt-out survives");
    }

    @Test void selectAndRangeDispatchOnTheSameItemNest() throws Exception {
        String path = "assets/minecraft/items/carrot_on_a_stick.json";
        String sel = """
            {"model":{"type":"minecraft:select","property":"minecraft:custom_model_data","cases":[{"when":"x","model":{"type":"minecraft:model","model":"a:x"}}]}}""";
        String rng = """
            {"model":{"type":"minecraft:range_dispatch","property":"minecraft:custom_model_data","entries":[{"threshold":5,"model":{"type":"minecraft:model","model":"b:five"}}],"fallback":{"type":"minecraft:model","model":"minecraft:item/carrot_on_a_stick"}}}""";
        var r = merger().merge(List.of(src("a", 2, Map.of(path, sel)), src("b", 1, Map.of(path, rng))));
        JsonObject m = JsonParser.parseString(text(r, path)).getAsJsonObject().getAsJsonObject("model");
        assertEquals("minecraft:select", m.get("type").getAsString());
        assertEquals("minecraft:range_dispatch", m.getAsJsonObject("fallback").get("type").getAsString());
        assertTrue(r.warnings().stream().noneMatch(w -> !w.contains("DANGLING REFERENCE")), r.warnings().toString());   // the fixture's models are not shipped
    }

    @Test void langFontAtlasSoundsAreUnions() throws Exception {
        var r = merger().merge(List.of(
            src("a", 2, Map.of("assets/minecraft/lang/en_us.json", "{\"a\":\"1\",\"k\":\"A\"}",
                "assets/minecraft/font/default.json", "{\"providers\":[{\"type\":\"space\",\"advances\":{\"x\":1}}]}",
                "assets/minecraft/atlases/blocks.json", "{\"sources\":[{\"type\":\"directory\",\"source\":\"a\",\"prefix\":\"a/\"}]}",
                "assets/zz/sounds.json", "{\"shot\":{\"sounds\":[\"a:one\"]}}")),
            src("b", 1, Map.of("assets/minecraft/lang/en_us.json", "{\"b\":\"2\",\"k\":\"B\"}",
                "assets/minecraft/font/default.json", "{\"providers\":[{\"type\":\"space\",\"advances\":{\"x\":1}},{\"type\":\"bitmap\",\"file\":\"b:f.png\",\"chars\":[\"x\"]}]}",
                "assets/minecraft/atlases/blocks.json", "{\"sources\":[{\"type\":\"directory\",\"source\":\"b\",\"prefix\":\"b/\"}]}",
                "assets/zz/sounds.json", "{\"shot\":{\"sounds\":[\"a:one\",\"a:two\"],\"replace\":true},\"other\":{\"sounds\":[\"b:z\"]}}"))));
        JsonObject lang = JsonParser.parseString(text(r, "assets/minecraft/lang/en_us.json")).getAsJsonObject();
        assertEquals("A", lang.get("k").getAsString());
        assertEquals("2", lang.get("b").getAsString());
        assertEquals(2, JsonParser.parseString(text(r, "assets/minecraft/font/default.json")).getAsJsonObject().getAsJsonArray("providers").size());
        assertEquals(2, JsonParser.parseString(text(r, "assets/minecraft/atlases/blocks.json")).getAsJsonObject().getAsJsonArray("sources").size());
        JsonObject s = JsonParser.parseString(text(r, "assets/zz/sounds.json")).getAsJsonObject();
        assertEquals(2, s.getAsJsonObject("shot").getAsJsonArray("sounds").size());
        assertTrue(s.getAsJsonObject("shot").get("replace").getAsBoolean());
        assertTrue(s.has("other"));
    }

    @Test void legacyModelOverridesAreJoined() throws Exception {
        String path = "assets/minecraft/models/item/paper.json";
        var r = merger().merge(List.of(
            src("a", 1, Map.of(path, "{\"parent\":\"item/generated\",\"textures\":{\"layer0\":\"item/paper\"},\"overrides\":[{\"predicate\":{\"custom_model_data\":1},\"model\":\"a:x\"}]}")),
            src("b", 2, Map.of(path, "{\"parent\":\"item/generated\",\"textures\":{\"layer0\":\"item/paper\"},\"overrides\":[{\"predicate\":{\"custom_model_data\":2},\"model\":\"b:y\"}]}"))));
        assertEquals(2, JsonParser.parseString(text(r, path)).getAsJsonObject().getAsJsonArray("overrides").size());
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
    }

    @Test void identicalFilesAreWrittenOnceAndTexturesConflictByPriority() throws Exception {
        var r = merger().merge(List.of(
            src("a", 1, Map.of("assets/x/textures/t.png", "same", "assets/x/textures/u.png", "from-a")),
            src("b", 2, Map.of("assets/x/textures/t.png", "same", "assets/x/textures/u.png", "from-b"))));
        assertEquals("from-b", text(r, "assets/x/textures/u.png"));
        assertEquals(1, r.conflicts());
        assertEquals(3, r.files(), "t.png, u.png, pack.mcmeta");
    }

    @Test void outputIsDeterministicAndIndependentOfInputOrder() throws Exception {
        var s1 = src("a", 1, Map.of("assets/x/lang/en_us.json", "{\"a\":\"1\"}", "assets/x/textures/t.png", "t"));
        var s2 = src("b", 2, Map.of("assets/x/lang/en_us.json", "{\"b\":\"2\"}"));
        var r1 = merger().merge(List.of(s1, s2));
        var r2 = merger().merge(List.of(s2, s1));
        assertEquals(r1.sha1(), r2.sha1());
        var mc = JsonParser.parseString(text(r1, "pack.mcmeta")).getAsJsonObject().getAsJsonObject("pack");
        // the form every client-verified plugin pack uses: pack_format + integer min/max_format
        assertEquals(97, mc.get("pack_format").getAsInt());
        assertEquals(97, mc.get("min_format").getAsInt());
        assertEquals(97, mc.get("max_format").getAsInt());
        assertFalse(mc.has("supported_formats"));
    }

    @Test void invalidJsonIsQuarantinedWithItsLineAndTheRestStillMerges() throws Exception {
        var r = merger().merge(List.of(src("a", 2, Map.of("assets/x/lang/en_us.json", "{\n\"a\":\n")), src("b", 1, Map.of("assets/x/lang/en_us.json", "{\"b\":\"2\"}"))));
        assertTrue(r.entries().stream().anyMatch(e -> e.type().equals("QUARANTINED") && e.detail().contains("line")), r.entries().toString());
        assertEquals("2", JsonParser.parseString(text(r, "assets/x/lang/en_us.json")).getAsJsonObject().get("b").getAsString());
    }

    // ------------------------------------------------------------------ reading

    static File zip(File dir, String name, Map<String, String> entries) throws Exception {
        File f = new File(dir, name);
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(f))) {
            for (var e : entries.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey())); z.write(e.getValue().getBytes(StandardCharsets.UTF_8)); z.closeEntry(); }
        }
        return f;
    }

    @Test void readerStripsWrapperJunkAndUnsafePaths(@TempDir File dir) throws Exception {
        Map<String, String> e = new LinkedHashMap<>();
        e.put("MyPack/pack.mcmeta", "{\"pack\":{\"pack_format\":97}}");
        e.put("MyPack/assets/a/lang/en_us.json", "{}");
        e.put("MyPack/.DS_Store", "x");
        e.put("__MACOSX/MyPack/._pack.mcmeta", "x");
        e.put("MyPack/../evil.txt", "x");
        e.put("/abs.txt", "x");
        e.put("MyPack/pack-report.txt", "x");
        e.put("MyPack/README.md", "x");
        var s = PackSource.read("p", 1, zip(dir, "p.zip", e), 97, w -> { });
        assertTrue(s.files().containsKey("pack.mcmeta"));
        assertTrue(s.files().containsKey("assets/a/lang/en_us.json"));
        assertEquals(2, s.files().size(), s.files().keySet().toString());
    }

    @Test void readerFoldsTheMatchingOverlayIntoTheRoot(@TempDir File dir) throws Exception {
        Map<String, String> e = new LinkedHashMap<>();
        e.put("pack.mcmeta", "{\"pack\":{\"pack_format\":88,\"min_format\":88,\"max_format\":97},\"overlays\":{\"entries\":[{\"min_format\":97,\"max_format\":97,\"directory\":\"cctv_26_3\"},{\"min_format\":[50,0],\"max_format\":[60,0],\"directory\":\"old\"}]}}");
        e.put("assets/minecraft/shaders/core/text.vsh", "#moj_import <a>");
        e.put("cctv_26_3/assets/minecraft/shaders/core/text.vsh", "#include <a>");
        e.put("old/assets/minecraft/shaders/core/text.vsh", "old");
        var s = PackSource.read("cctv", 1, zip(dir, "c.zip", e), 97, w -> { });
        assertEquals("#include <a>", new String(s.files().get("assets/minecraft/shaders/core/text.vsh")));
        assertFalse(s.files().keySet().stream().anyMatch(k -> k.startsWith("cctv_26_3/") || k.startsWith("old/")));
    }

    @Test void readerReadsAMinimalPack(@TempDir File dir) throws Exception {
        var s = PackSource.read("e", 1, zip(dir, "e.zip", Map.of("pack.mcmeta", "{}")), 97, w -> { });
        assertEquals(1, s.files().size());
        assertEquals(new ArrayList<>(List.of("pack.mcmeta")), new ArrayList<>(s.files().keySet()));
    }

    @Test void arrayFormatIsAnOptIn() throws Exception {
        var rules = fi.alavesa.packcombiner.merge.MergeRules.defaults();
        var arrays = new fi.alavesa.packcombiner.merge.MergeRules(rules.description(), 97, 1, 0, rules.shaderPolicy(), rules.shaderPins(), rules.soundsPolicy(), rules.onInvalidJson(), rules.excludeGlobs(), rules.maxSizeBytes(), rules.storedExtensions());
        var r = new PackMerger(arrays).merge(List.of(src("a", 1, Map.of("assets/x/lang/en_us.json", "{}"))));
        var mc = JsonParser.parseString(text(r, "pack.mcmeta")).getAsJsonObject().getAsJsonObject("pack");
        assertEquals("[97,1]", mc.get("min_format").toString());
        assertEquals("[97,1]", mc.get("max_format").toString());
        assertFalse(mc.has("pack_format"));
    }

    @Test void twoPacksOverridingOneVanillaPostEffectGetALoudWarning() throws Exception {
        String path = "assets/minecraft/post_effect/invert.json";
        var r = merger().merge(List.of(src("a", 1, Map.of(path, "{\"targets\":{},\"passes\":[]}")), src("b", 2, Map.of(path, "{\"targets\":{},\"passes\":[{}]}"))));
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("[POST-EFFECT CONFLICT]")), r.warnings().toString());
        assertEquals(1, r.conflicts());
        // namespaced post effects of different plugins never clash
        var ok = merger().merge(List.of(src("a", 1, Map.of("assets/firearms/post_effect/flash_1.json", "{}")), src("b", 2, Map.of("assets/cctv/post_effect/thermal.json", "{}"))));
        assertEquals(0, ok.conflicts());
    }
}
