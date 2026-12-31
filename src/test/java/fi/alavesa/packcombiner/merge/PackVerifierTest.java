package fi.alavesa.packcombiner.merge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class PackVerifierTest {
    private static Path zip(Path dir, Map<String, String> files) throws Exception {
        Path f = dir.resolve("p.zip");
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(f.toFile()))) {
            for (var e : files.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey())); z.write(e.getValue().getBytes(StandardCharsets.UTF_8)); z.closeEntry(); }
        }
        return f;
    }

    private static Map<String, String> good() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("pack.mcmeta", "{\"pack\":{\"description\":\"d\",\"pack_format\":97,\"min_format\":97,\"max_format\":97}}");
        m.put("assets/x/lang/en_us.json", "{\"a\":\"b\"}");
        m.put("assets/minecraft/shaders/core/text.vsh", "#version 330\n#include <x:hook.glsl>\n// ===== X BEGIN =====\nx();\n// ===== X END =====\n");
        m.put("assets/x/shaders/include/hook.glsl", "void x() {}");
        return m;
    }

    @Test void aGoodPackPassesAndTheHashIsOverTheFileOnDisk(@TempDir Path dir) throws Exception {
        Path f = zip(dir, good());
        String sha = PackVerifier.sha1Of(f);
        var r = PackVerifier.verify(f, sha);
        assertTrue(r.ok(), r.failures().toString());
        assertEquals(sha, r.sha1());
    }

    @Test void aWrongAdvertisedHashFails(@TempDir Path dir) throws Exception {
        var r = PackVerifier.verify(zip(dir, good()), "0000000000000000000000000000000000000000");
        assertFalse(r.ok());
        assertTrue(r.failures().get(0).contains("advertised"));
    }

    @Test void missingMcmetaInvalidJsonAndMissingShaderIncludeFail(@TempDir Path dir) throws Exception {
        Map<String, String> m = good();
        m.remove("pack.mcmeta");
        m.put("assets/x/lang/de_de.json", "{\"a\":");
        m.remove("assets/x/shaders/include/hook.glsl");
        var r = PackVerifier.verify(zip(dir, m), null);
        String all = String.join("|", r.failures());
        assertTrue(all.contains("pack.mcmeta is not at the root"), all);
        assertTrue(all.contains("invalid JSON") && all.contains("de_de.json"), all);
        assertTrue(all.contains("includes <x:hook.glsl>"), all);
    }

    @Test void unbalancedShaderMarkersFail(@TempDir Path dir) throws Exception {
        Map<String, String> m = good();
        m.put("assets/minecraft/shaders/core/text.vsh", "#version 330\n// ===== X BEGIN =====\nx();\n");
        var r = PackVerifier.verify(zip(dir, m), null);
        assertTrue(r.failures().stream().anyMatch(x -> x.contains("BEGIN") && x.contains("END")), r.failures().toString());
    }

    @Test void aCorruptZipFails(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("bad.zip");
        Files.write(f, "this is not a zip".getBytes());
        assertFalse(PackVerifier.verify(f, null).ok());
    }
}
