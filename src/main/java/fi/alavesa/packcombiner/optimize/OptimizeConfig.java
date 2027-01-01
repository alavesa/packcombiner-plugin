package fi.alavesa.packcombiner.optimize;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The settings of the optimisation passes (optimize.yml) as plain values, so the passes run and are tested without a
 * server. {@link #off()} leaves the pack exactly as merged (only the zip is written with the default levels).
 *
 * @param treeShake        OFF, REPORT (default: list unreferenced files, remove nothing) or PRUNE (remove them)
 * @param protectedGlobs   files no pass may touch, byte for byte: png markers a shader reads by value, and anything listed in a source's manifest
 * @param maxTextureSize   textures wider or taller than this are flagged in the report
 * @param downscale        shrink flagged textures to maxTextureSize (lossy, OFF by default)
 * @param threads          worker threads for the passes (the build never uses more)
 */
public record OptimizeConfig(boolean enabled, boolean minifyJson, boolean png, boolean pngSkipAnimated, boolean dedupe, TreeShake treeShake,
                             boolean audit, int maxTextureSize, boolean downscale, List<String> protectedGlobs, long oggWarnBytes,
                             int textLevel, int binaryLevel, boolean storeIncompressible, int threads, int textLevelLarge, int largePackFiles,
                             int pngMaxPixels, int pngTimeBudgetSeconds, java.nio.file.Path cacheDir) {

    /** The 0.3.0 shape without the png budgets and the cache: pixel budget 1448x1448, 60 s, no cache. */
    public OptimizeConfig(boolean enabled, boolean minifyJson, boolean png, boolean pngSkipAnimated, boolean dedupe, TreeShake treeShake, boolean audit, int maxTextureSize,
                          boolean downscale, List<String> protectedGlobs, long oggWarnBytes, int textLevel, int binaryLevel, boolean storeIncompressible, int threads, int textLevelLarge, int largePackFiles) {
        this(enabled, minifyJson, png, pngSkipAnimated, dedupe, treeShake, audit, maxTextureSize, downscale, protectedGlobs, oggWarnBytes, textLevel, binaryLevel, storeIncompressible, threads,
            textLevelLarge, largePackFiles, 2_097_152, 60, null);
    }

    /** The same settings with an on-disk result cache (build/opt-cache). */
    public OptimizeConfig withCache(java.nio.file.Path dir) {
        return new OptimizeConfig(enabled, minifyJson, png, pngSkipAnimated, dedupe, treeShake, audit, maxTextureSize, downscale, protectedGlobs, oggWarnBytes, textLevel, binaryLevel, storeIncompressible, threads, textLevelLarge, largePackFiles, pngMaxPixels, pngTimeBudgetSeconds, dir);
    }

    public OptimizeConfig withPngBudget(int maxPixels, int timeBudgetSeconds) {
        return new OptimizeConfig(enabled, minifyJson, png, pngSkipAnimated, dedupe, treeShake, audit, maxTextureSize, downscale, protectedGlobs, oggWarnBytes, textLevel, binaryLevel, storeIncompressible, threads, textLevelLarge, largePackFiles, maxPixels, timeBudgetSeconds, cacheDir);
    }

    public enum TreeShake { OFF, REPORT, PRUNE }

    /** Files whose bytes must stay exactly as shipped unless the admin lists more: shader marker textures. */
    public static final List<String> DEFAULT_PROTECTED = List.of("assets/*/textures/**/*marker*", "assets/*/textures/**/*_marker.png", "assets/*/textures/**/*dye*tint*");

    public static OptimizeConfig defaults() {
        return new OptimizeConfig(true, true, true, true, true, TreeShake.REPORT, true, 512, false, DEFAULT_PROTECTED, 500 * 1024L, 9, 6, true,
            Math.max(1, Runtime.getRuntime().availableProcessors() - 1), 6, 30_000);
    }

    /** No pass runs; the merge result is zipped as before. Used by the tests that predate the optimiser. */
    public static OptimizeConfig off() {
        return new OptimizeConfig(false, false, false, true, false, TreeShake.OFF, false, 512, false, List.of(), 500 * 1024L, 9, 6, true, 1, 6, 30_000);
    }

    private static final java.util.concurrent.ConcurrentHashMap<List<String>, List<Pattern>> COMPILED = new java.util.concurrent.ConcurrentHashMap<>();

    public boolean isProtected(String path) {
        if (protectedGlobs.isEmpty()) return false;
        for (Pattern p : COMPILED.computeIfAbsent(protectedGlobs, l -> l.stream().map(OptimizeConfig::glob).toList())) if (p.matcher(path).matches()) return true;
        return false;
    }

    /** {@code **} crosses folders, {@code *} stays inside one, {@code ?} is one character; case-insensitive. */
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

    public static TreeShake parseTreeShake(String s, TreeShake def) {
        try { return TreeShake.valueOf(s.trim().toUpperCase(Locale.ROOT)); } catch (RuntimeException e) { return def; }
    }
}
