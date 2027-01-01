package fi.alavesa.packcombiner.optimize;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * A small, exact PNG reader and writer for the optimiser. It decodes to straight (non-premultiplied) ARGB without any colour
 * management (gamma and ICC chunks are ignored, exactly like the game's own image loader), so what goes in comes out
 * pixel for pixel, including the RGB of fully transparent pixels. 16-bit and interlaced files are not handled
 * ({@link #decode} returns null) and are left alone by the optimiser.
 */
public final class PngCodec {
    private PngCodec() { }

    private static final byte[] SIG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    /** A decoded image. {@code argb} is row-major, {@code 0xAARRGGBB}. */
    public record Image(int width, int height, int[] argb, int originalColorType, int originalDepth) { }

    /** Width and height from the IHDR without decoding, or null when the bytes are not a PNG. */
    public static int[] dimensions(byte[] png) {
        if (png.length < 24 || !startsWithSig(png)) return null;
        ByteBuffer b = ByteBuffer.wrap(png);
        return new int[]{b.getInt(16), b.getInt(20)};
    }

    private static boolean startsWithSig(byte[] png) {
        for (int i = 0; i < 8; i++) if (png[i] != SIG[i]) return false;
        return true;
    }

    /** Decode, or null for anything this class does not handle exactly (16-bit, interlaced, damaged). */
    public static Image decode(byte[] png) {
        try {
            if (png.length < 33 || !startsWithSig(png)) return null;
            ByteBuffer b = ByteBuffer.wrap(png);
            int pos = 8, w = 0, h = 0, depth = 0, ct = -1, interlace = 0;
            byte[] plte = null, trns = null;
            ByteArrayOutputStream idat = new ByteArrayOutputStream(png.length);
            boolean ended = false;
            while (pos + 12 <= png.length && !ended) {
                int len = b.getInt(pos);
                if (len < 0 || pos + 12L + len > png.length) return null;
                String type = new String(png, pos + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
                int data = pos + 8;
                switch (type) {
                    case "IHDR" -> { w = b.getInt(data); h = b.getInt(data + 4); depth = png[data + 8] & 0xff; ct = png[data + 9] & 0xff; interlace = png[data + 12] & 0xff; }
                    case "PLTE" -> plte = Arrays.copyOfRange(png, data, data + len);
                    case "tRNS" -> trns = Arrays.copyOfRange(png, data, data + len);
                    case "IDAT" -> idat.write(png, data, len);
                    case "IEND" -> ended = true;
                    default -> { }
                }
                pos += 12 + len;
            }
            if (w <= 0 || h <= 0 || (long) w * h > 64L * 1024 * 1024 || interlace != 0 || depth == 16 || ct < 0) return null;
            int channels = switch (ct) { case 0, 3 -> 1; case 2 -> 3; case 4 -> 2; case 6 -> 4; default -> -1; };
            if (channels < 0) return null;
            if (ct == 3 && plte == null) return null;
            if ((ct == 2 || ct == 4 || ct == 6) && depth != 8) return null;
            if ((ct == 0 || ct == 3) && depth != 1 && depth != 2 && depth != 4 && depth != 8) return null;
            int bitsPerPixel = channels * depth, stride = (w * bitsPerPixel + 7) / 8, bpp = Math.max(1, bitsPerPixel / 8);
            byte[] raw = new byte[(stride + 1) * h];
            Inflater inf = new Inflater();
            inf.setInput(idat.toByteArray());
            int got = 0;
            try { while (got < raw.length && !inf.finished()) { int n = inf.inflate(raw, got, raw.length - got); if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break; got += n; } }
            catch (DataFormatException e) { return null; }
            finally { inf.end(); }
            if (got < raw.length) return null;
            // unfilter in place, row by row
            byte[] prev = new byte[stride], cur = new byte[stride];
            int[] argb = new int[w * h];
            int trnsGray = -1, trR = -1, trG = -1, trB = -1;
            if (trns != null) {
                if (ct == 0 && trns.length >= 2) trnsGray = ((trns[0] & 0xff) << 8 | (trns[1] & 0xff));
                if (ct == 2 && trns.length >= 6) { trR = (trns[0] & 0xff) << 8 | (trns[1] & 0xff); trG = (trns[2] & 0xff) << 8 | (trns[3] & 0xff); trB = (trns[4] & 0xff) << 8 | (trns[5] & 0xff); }
            }
            for (int y = 0; y < h; y++) {
                int f = raw[y * (stride + 1)] & 0xff, off = y * (stride + 1) + 1;
                System.arraycopy(raw, off, cur, 0, stride);
                for (int i = 0; i < stride; i++) {
                    int a = i >= bpp ? cur[i - bpp] & 0xff : 0, up = prev[i] & 0xff, c = i >= bpp ? prev[i - bpp] & 0xff : 0, x = cur[i] & 0xff, v;
                    switch (f) {
                        case 0 -> v = x;
                        case 1 -> v = x + a;
                        case 2 -> v = x + up;
                        case 3 -> v = x + ((a + up) >> 1);
                        case 4 -> { int p = a + up - c, pa = Math.abs(p - a), pb = Math.abs(p - up), pc = Math.abs(p - c); v = x + (pa <= pb && pa <= pc ? a : pb <= pc ? up : c); }
                        default -> { return null; }
                    }
                    cur[i] = (byte) v;
                }
                for (int x = 0; x < w; x++) {
                    int px;
                    switch (ct) {
                        case 0 -> { int g = sample(cur, x, depth); int g8 = scale(g, depth); px = (trnsGray >= 0 && g == (trnsGray & ((1 << depth) - 1)) ? 0 : 0xff) << 24 | g8 << 16 | g8 << 8 | g8; }
                        case 2 -> { int r = cur[x * 3] & 0xff, g = cur[x * 3 + 1] & 0xff, bl = cur[x * 3 + 2] & 0xff; boolean key = trR >= 0 && r == (trR & 0xff) && g == (trG & 0xff) && bl == (trB & 0xff); px = (key ? 0 : 0xff) << 24 | r << 16 | g << 8 | bl; }
                        case 3 -> { int idx = sample(cur, x, depth); if (idx * 3 + 2 >= plte.length) return null; int a = trns != null && idx < trns.length ? trns[idx] & 0xff : 0xff; px = a << 24 | (plte[idx * 3] & 0xff) << 16 | (plte[idx * 3 + 1] & 0xff) << 8 | (plte[idx * 3 + 2] & 0xff); }
                        case 4 -> { int g = cur[x * 2] & 0xff, a = cur[x * 2 + 1] & 0xff; px = a << 24 | g << 16 | g << 8 | g; }
                        default -> px = (cur[x * 4 + 3] & 0xff) << 24 | (cur[x * 4] & 0xff) << 16 | (cur[x * 4 + 1] & 0xff) << 8 | (cur[x * 4 + 2] & 0xff);
                    }
                    argb[y * w + x] = px;
                }
                byte[] t = prev; prev = cur; cur = t;
            }
            return new Image(w, h, argb, ct, depth);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static int sample(byte[] row, int x, int depth) {
        if (depth == 8) return row[x] & 0xff;
        int perByte = 8 / depth, shift = 8 - depth * (x % perByte + 1);
        return (row[x / perByte] >> shift) & ((1 << depth) - 1);
    }

    private static int scale(int v, int depth) { return depth == 8 ? v : depth == 4 ? v * 17 : depth == 2 ? v * 85 : v * 255; }

    // ------------------------------------------------------------------ encoding

    /** Images with more colours than a palette holds and more pixels than this are not re-encoded (the gain is the chunks only): see {@link #stripAncillary}. */
    public static final int FULL_ENCODE_MAX_PIXELS = 128 * 128;

    /**
     * Copies the critical chunks (IHDR, PLTE, tRNS, IDAT, IEND) and drops everything else (text, gamma, ICC, dpi, time...), without decoding or
     * recompressing a single pixel: exact for ANY png (16-bit, interlaced too) and nearly free. Returns the original when nothing would shrink.
     */
    public static byte[] stripAncillary(byte[] png) {
        if (png.length < 33 || !startsWithSig(png)) return png;
        ByteBuffer b = ByteBuffer.wrap(png);
        ByteArrayOutputStream out = new ByteArrayOutputStream(png.length);
        out.write(png, 0, 8);
        int pos = 8;
        boolean sawEnd = false;
        while (pos + 12 <= png.length) {
            int len = b.getInt(pos);
            if (len < 0 || pos + 12L + len > png.length) return png;
            String type = new String(png, pos + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            boolean critical = type.equals("IHDR") || type.equals("PLTE") || type.equals("IDAT") || type.equals("IEND") || type.equals("tRNS");
            if (critical) out.write(png, pos, 12 + len);
            pos += 12 + len;
            if (type.equals("IEND")) { sawEnd = true; break; }
        }
        if (!sawEnd) return png;
        return out.size() < png.length ? out.toByteArray() : png;
    }

    /** What {@link #encodeBest} chose. */
    public record Encoded(byte[] bytes, String kind) { }

    /**
     * The smallest of palette (1/2/4/8 bit, with tRNS when needed), grayscale, RGB and RGBA for these exact pixels, without
     * ancillary chunks. Never larger than {@code original}: when nothing beats it the original bytes are returned.
     */
    public static Encoded encodeBest(Image img, byte[] original) {
        int w = img.width(), h = img.height();
        int[] px = img.argb();
        boolean opaque = true, gray = true;
        Map<Integer, Integer> colors = new HashMap<>();
        boolean tooMany = false;
        for (int p : px) {
            if ((p >>> 24) != 0xff) opaque = false;
            if (((p >> 16) & 0xff) != ((p >> 8) & 0xff) || ((p >> 8) & 0xff) != (p & 0xff)) gray = false;
            if (!tooMany) { colors.putIfAbsent(p, colors.size()); if (colors.size() > 256) tooMany = true; }
        }
        // not paletteable and big: a full re-encode would cost seconds for bytes-saved-in-the-noise, so only the chunks are stripped
        if (tooMany && px.length > FULL_ENCODE_MAX_PIXELS) return new Encoded(stripAncillary(original), "stripped");
        Encoded best = null;
        if (!tooMany) best = smaller(best, palette(w, h, px, colors));
        if (gray && opaque) best = smaller(best, gray8(w, h, px));
        if (gray && !opaque) best = smaller(best, grayAlpha(w, h, px));
        if (opaque) best = smaller(best, rgb(w, h, px, false));
        else best = smaller(best, rgb(w, h, px, true));
        if (best == null || best.bytes().length >= original.length) return new Encoded(original, "unchanged");
        return best;
    }

    private static Encoded smaller(Encoded a, Encoded b) { return a == null || b.bytes().length < a.bytes().length ? b : a; }

    private static Encoded palette(int w, int h, int[] px, Map<Integer, Integer> seen) {
        // translucent entries first, so tRNS only has to list them
        int[] order = seen.keySet().stream().mapToInt(Integer::intValue).toArray();
        Integer[] boxed = Arrays.stream(order).boxed().toArray(Integer[]::new);
        Arrays.sort(boxed, (x, y) -> {
            boolean tx = (x >>> 24) != 0xff, ty = (y >>> 24) != 0xff;
            if (tx != ty) return tx ? -1 : 1;
            return Integer.compare(seen.get(x), seen.get(y));   // first appearance
        });
        Map<Integer, Integer> index = new HashMap<>();
        byte[] plte = new byte[boxed.length * 3];
        int lastTranslucent = -1;
        for (int i = 0; i < boxed.length; i++) {
            index.put(boxed[i], i);
            plte[i * 3] = (byte) (boxed[i] >> 16); plte[i * 3 + 1] = (byte) (boxed[i] >> 8); plte[i * 3 + 2] = (byte) (int) boxed[i];
            if ((boxed[i] >>> 24) != 0xff) lastTranslucent = i;
        }
        byte[] trns = new byte[lastTranslucent + 1];
        for (int i = 0; i <= lastTranslucent; i++) trns[i] = (byte) (boxed[i] >>> 24);
        int n = boxed.length, depth = n <= 2 ? 1 : n <= 4 ? 2 : n <= 16 ? 4 : 8;
        int stride = (w * depth + 7) / 8;
        byte[] rows = new byte[stride * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int idx = index.get(px[y * w + x]);
            if (depth == 8) rows[y * stride + x] = (byte) idx;
            else { int perByte = 8 / depth; rows[y * stride + x / perByte] |= (byte) (idx << (8 - depth * (x % perByte + 1))); }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        header(out, w, h, depth, 3);
        chunk(out, "PLTE", plte);
        if (trns.length > 0) chunk(out, "tRNS", trns);
        chunk(out, "IDAT", bestIdat(rows, stride, h, 1));
        chunk(out, "IEND", new byte[0]);
        return new Encoded(out.toByteArray(), "palette" + depth);
    }

    private static Encoded gray8(int w, int h, int[] px) {
        byte[] rows = new byte[w * h];
        for (int i = 0; i < rows.length; i++) rows[i] = (byte) px[i];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        header(out, w, h, 8, 0);
        chunk(out, "IDAT", bestIdat(rows, w, h, 1));
        chunk(out, "IEND", new byte[0]);
        return new Encoded(out.toByteArray(), "gray8");
    }

    private static Encoded grayAlpha(int w, int h, int[] px) {
        byte[] rows = new byte[w * h * 2];
        for (int i = 0; i < w * h; i++) { rows[i * 2] = (byte) px[i]; rows[i * 2 + 1] = (byte) (px[i] >>> 24); }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        header(out, w, h, 8, 4);
        chunk(out, "IDAT", bestIdat(rows, w * 2, h, 2));
        chunk(out, "IEND", new byte[0]);
        return new Encoded(out.toByteArray(), "grayalpha");
    }

    private static Encoded rgb(int w, int h, int[] px, boolean alpha) {
        int ch = alpha ? 4 : 3;
        byte[] rows = new byte[w * h * ch];
        for (int i = 0; i < w * h; i++) {
            rows[i * ch] = (byte) (px[i] >> 16); rows[i * ch + 1] = (byte) (px[i] >> 8); rows[i * ch + 2] = (byte) px[i];
            if (alpha) rows[i * ch + 3] = (byte) (px[i] >>> 24);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        header(out, w, h, 8, alpha ? 6 : 2);
        chunk(out, "IDAT", bestIdat(rows, w * ch, h, ch));
        chunk(out, "IEND", new byte[0]);
        return new Encoded(out.toByteArray(), alpha ? "rgba" : "rgb");
    }

    /** Per row the filter (none/sub/up/average/paeth) with the smallest sum of absolute values: the usual cheap heuristic. */
    static byte[] filtered(byte[] rows, int stride, int h, int bpp) {
        byte[] out = new byte[(stride + 1) * h];
        byte[][] cand = new byte[5][stride];
        byte[] zero = new byte[stride];
        for (int y = 0; y < h; y++) {
            int off = y * stride;
            int bestF = 0;
            long bestSum = Long.MAX_VALUE;
            for (int f = 0; f < 5; f++) {
                long sum = 0;
                for (int i = 0; i < stride; i++) {
                    int x = rows[off + i] & 0xff, a = i >= bpp ? rows[off + i - bpp] & 0xff : 0;
                    int up = y > 0 ? rows[off - stride + i] & 0xff : 0, c = i >= bpp && y > 0 ? rows[off - stride + i - bpp] & 0xff : 0, v;
                    switch (f) {
                        case 0 -> v = x;
                        case 1 -> v = x - a;
                        case 2 -> v = x - up;
                        case 3 -> v = x - ((a + up) >> 1);
                        default -> { int p = a + up - c, pa = Math.abs(p - a), pb = Math.abs(p - up), pc = Math.abs(p - c); v = x - (pa <= pb && pa <= pc ? a : pb <= pc ? up : c); }
                    }
                    cand[f][i] = (byte) v;
                    sum += Math.abs((byte) v);
                }
                if (sum < bestSum) { bestSum = sum; bestF = f; }
            }
            out[y * (stride + 1)] = (byte) bestF;
            System.arraycopy(cand[bestF], 0, out, y * (stride + 1) + 1, stride);
        }
        return out;
    }

    /** Heuristic filters vs no filter at all (palette-like noise compresses better unfiltered): whichever deflates smaller. */
    static byte[] bestIdat(byte[] rows, int stride, int h, int bpp) {
        byte[] heuristic = deflate(filtered(rows, stride, h, bpp));
        byte[] plain = new byte[(stride + 1) * h];
        for (int y = 0; y < h; y++) System.arraycopy(rows, y * stride, plain, y * (stride + 1) + 1, stride);
        byte[] none = deflate(plain);
        return none.length < heuristic.length ? none : heuristic;
    }

    private static byte[] deflate(byte[] data) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        d.setInput(data);
        d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 2 + 64);
        byte[] buf = new byte[1 << 15];
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end();
        return out.toByteArray();
    }

    private static void header(ByteArrayOutputStream out, int w, int h, int depth, int colorType) {
        out.write(SIG, 0, 8);
        ByteBuffer b = ByteBuffer.allocate(13);
        b.putInt(w).putInt(h).put((byte) depth).put((byte) colorType).put((byte) 0).put((byte) 0).put((byte) 0);
        chunk(out, "IHDR", b.array());
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        out.write(ByteBuffer.allocate(4).putInt(data.length).array(), 0, 4);
        out.write(t, 0, 4);
        out.write(data, 0, data.length);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        out.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array(), 0, 4);
    }

    /** True when an ancillary chunk that carries meaning for a shader or the game is present (animation sidecars are files, not chunks). */
    public static boolean hasChunk(byte[] png, String wanted) {
        if (png.length < 12 || !startsWithSig(png)) return false;
        ByteBuffer b = ByteBuffer.wrap(png);
        int pos = 8;
        while (pos + 12 <= png.length) {
            int len = b.getInt(pos);
            if (len < 0) return false;
            if (new String(png, pos + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1).equals(wanted)) return true;
            pos += 12 + len;
        }
        return false;
    }
}
