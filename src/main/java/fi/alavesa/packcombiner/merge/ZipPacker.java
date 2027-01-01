package fi.alavesa.packcombiner.merge;

import java.io.IOException;
import java.io.OutputStream;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes the pack zip: sorted entries, one fixed timestamp, no extras, so identical content always gives identical bytes.
 * Text (json, shaders, ...) is deflated at the text level (9), .ogg is stored (it does not compress), every other binary is
 * trial-deflated at the binary level (6) and stored instead when that saves less than 3 %. STORED entries carry exact
 * precomputed CRC-32 and sizes.
 */
public final class ZipPacker {
    private ZipPacker() { }

    private static final Set<String> TEXT = Set.of("json", "mcmeta", "vsh", "fsh", "glsl", "txt", "properties", "lang", "md", "xml", "yml", "yaml", "csv", "cfg");

    /** @param compressedByExt optional: extension -> compressed bytes written (for the size report) */
    public static void write(Map<String, byte[]> files, OutputStream os, int textLevel, int binaryLevel, boolean storeIncompressible, Map<String, long[]> compressedByExt) throws IOException {
        ZipOutputStream z = new ZipOutputStream(os);
        z.setLevel(textLevel);
        LocalDateTime t = LocalDateTime.of(1980, 1, 1, 0, 0, 0);
        for (Map.Entry<String, byte[]> e : new TreeMap<>(files).entrySet()) {
            String name = e.getKey();
            byte[] data = e.getValue();
            String ext = ext(name);
            ZipEntry entry = new ZipEntry(name);
            entry.setTimeLocal(t);
            boolean store;
            int level;
            if (TEXT.contains(ext)) { store = false; level = textLevel; }
            else if (ext.equals("ogg")) { store = storeIncompressible; level = binaryLevel; }
            else { level = binaryLevel; store = storeIncompressible && data.length > 0 && !worthDeflating(data, binaryLevel); }
            if (data.length == 0) store = true;
            if (store) {
                CRC32 crc = new CRC32();
                crc.update(data);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(data.length);
                entry.setCompressedSize(data.length);
                entry.setCrc(crc.getValue());
            } else z.setLevel(level);
            z.putNextEntry(entry);
            z.write(data);
            z.closeEntry();
            if (compressedByExt != null) compressedByExt.computeIfAbsent(ext.equals("vsh") || ext.equals("fsh") || ext.equals("glsl") ? "shader" : ext, k -> new long[1])[0] += entry.getCompressedSize() >= 0 ? entry.getCompressedSize() : data.length;
        }
        z.finish();
        z.flush();
    }

    /** Would deflating save at least 3 %? */
    static boolean worthDeflating(byte[] data, int level) {
        Deflater d = new Deflater(level, true);
        d.setInput(data);
        d.finish();
        byte[] buf = new byte[1 << 15];
        long out = 0;
        while (!d.finished()) out += d.deflate(buf);
        d.end();
        return out < data.length * 0.97;
    }

    private static String ext(String path) {
        int dot = path.lastIndexOf('.'), slash = path.lastIndexOf('/');
        return dot < 0 || dot < slash ? "" : path.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
