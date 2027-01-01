package fi.alavesa.packcombiner.http;

/**
 * The single-range subset of HTTP byte ranges a resource-pack download needs (clients resume with {@code Range: bytes=N-}).
 * Multi-range requests and malformed headers are ignored, which RFC 9110 allows: the whole file is served instead.
 */
public final class HttpRange {
    private HttpRange() { }

    /** An inclusive byte span; {@link #UNSATISFIABLE} answers 416. */
    public record Span(long start, long end) {
        public long length() { return end - start + 1; }
    }

    public static final Span UNSATISFIABLE = new Span(-1, -2);

    /** @return null to serve the whole file, a span for a 206, or {@link #UNSATISFIABLE} for a 416 */
    public static Span parse(String header, long size) {
        if (header == null || size <= 0) return null;
        String h = header.trim();
        if (!h.regionMatches(true, 0, "bytes=", 0, 6)) return null;
        String spec = h.substring(6).trim();
        if (spec.isEmpty() || spec.indexOf(',') >= 0) return null;   // several ranges: serve it all
        int dash = spec.indexOf('-');
        if (dash < 0) return null;
        String a = spec.substring(0, dash).trim(), b = spec.substring(dash + 1).trim();
        try {
            if (a.isEmpty()) {   // suffix: the last n bytes
                if (b.isEmpty()) return null;
                long n = Long.parseLong(b);
                if (n < 0) return null;
                if (n == 0) return UNSATISFIABLE;
                return new Span(Math.max(0, size - n), size - 1);
            }
            long start = Long.parseLong(a);
            long end = b.isEmpty() ? size - 1 : Long.parseLong(b);
            if (start < 0 || (!b.isEmpty() && end < start)) return null;   // syntactically invalid: ignored
            if (start >= size) return UNSATISFIABLE;
            return new Span(start, Math.min(end, size - 1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Does an If-Range header (an entity tag) still match, i.e. may the range be honoured? Absent = yes. */
    public static boolean ifRangeMatches(String ifRange, String etag) {
        return ifRange == null || ifRange.isBlank() || ifRange.trim().equals(etag);
    }
}
