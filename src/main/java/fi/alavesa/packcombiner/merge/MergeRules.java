package fi.alavesa.packcombiner.merge;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The knobs of one merge (merge-rules.yml + the pack metadata of config.yml), as plain values so the engine runs and is
 * tested without a server. Priorities everywhere: HIGHER number wins an unmergeable clash and is applied last.
 */
public record MergeRules(String description, int formatMajor, int formatMinor, int legacyPackFormat,
                         ShaderPolicy shaderPolicy, Map<String, String> shaderPins, SoundsPolicy soundsPolicy,
                         InvalidJson onInvalidJson, List<String> excludeGlobs, long maxSizeBytes, Set<String> storedExtensions) {

    public enum ShaderPolicy { BLOCK_MERGE, PRIORITY }
    public enum SoundsPolicy { HIGHEST_PRIORITY_WINS, APPEND_SOUNDS_ARRAY }
    public enum InvalidJson { QUARANTINE_FILE, SKIP_SOURCE }

    public static final long MAX_SIZE_CEILING = 250L << 20;

    public static MergeRules defaults() {
        return new MergeRules("PackCombiner", 97, 1, 97, ShaderPolicy.BLOCK_MERGE, Map.of(), SoundsPolicy.APPEND_SOUNDS_ARRAY,
            InvalidJson.QUARANTINE_FILE, List.of(), 245L << 20, Set.of("png", "ogg"));
    }

    public MergeRules withDescription(String d) { return new MergeRules(d, formatMajor, formatMinor, legacyPackFormat, shaderPolicy, shaderPins, soundsPolicy, onInvalidJson, excludeGlobs, maxSizeBytes, storedExtensions); }

    /** Does {@code path} match one of the exclude globs? ({@code **} any depth, {@code *} within a folder, {@code ?} one char.) */
    public boolean excluded(String path) {
        for (String g : excludeGlobs) if (glob(g).matcher(path).matches()) return true;
        return false;
    }

    static Pattern glob(String g) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < g.length(); i++) {
            char c = g.charAt(i);
            if (c == '*') {
                if (i + 1 < g.length() && g.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < g.length() && g.charAt(i + 1) == '/') { i++; re.append("(?:.*/)?"); } else re.append(".*");
                } else re.append("[^/]*");
            } else if (c == '?') re.append("[^/]");
            else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) re.append('\\').append(c);
            else re.append(c);
        }
        return Pattern.compile(re.toString(), Pattern.CASE_INSENSITIVE);
    }

    public boolean stored(String path) {
        int dot = path.lastIndexOf('.');
        return dot >= 0 && storedExtensions.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }
}
