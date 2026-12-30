package fi.alavesa.packcombiner.merge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Merges the copies of one core shader (typically {@code core/text.vsh/.fsh}) several plugins ship.
 * <p>
 * Minecraft runs only ONE copy of a core shader, so two packs that each patch the text shader for their HUD
 * (CCTV, Intercom, Radio, SCP079, SCP049, ScpAccess...) cancel each other: whichever is on top wins and the other's
 * HUD or captions silently stop working. All of those plugins mark what they add to the vanilla shader as
 * <pre>
 * // ===== NAME BEGIN =====
 * ...
 * // ===== NAME END =====
 * </pre>
 * so this class lifts every plugin's blocks out of its copy, remembers the vanilla line each block followed (its
 * anchor), and puts the blocks of ALL plugins onto one copy. The unit of merging is one plugin in one source:
 * all of its blocks are inserted or none are (a hook call without its #include would not compile, and a core shader
 * that does not compile makes the client drop every server pack).
 * <p>
 * Shaders without markers are not merged: they are identical, or the higher-priority copy wins.
 */
final class ShaderMerge {
    private ShaderMerge() { }

    private static final Pattern BEGIN = Pattern.compile("^\\s*//\\s*=+\\s*([A-Za-z0-9_\\- ]+?)\\s+BEGIN\\s*=+\\s*$");
    private static final Pattern END = Pattern.compile("^\\s*//\\s*=+\\s*([A-Za-z0-9_\\- ]+?)\\s+END\\s*=+\\s*$");

    /** One marked block: the plugin's name, the vanilla line before it, and its lines including the markers. */
    record Block(String name, String anchor, List<String> lines) { }

    /** A shader split into the lines that are not inside any block, and the blocks. */
    record Parsed(List<String> base, List<Block> blocks) { }

    /** A candidate copy of the shader and where it came from (for the log). */
    record Candidate(String source, String text) { }

    static boolean hasMarkers(String text) {
        for (String l : text.split("\n", -1)) if (BEGIN.matcher(l).matches()) return true;
        return false;
    }

    static Parsed parse(String text) {
        List<String> base = new ArrayList<>(), cur = null;
        List<Block> blocks = new ArrayList<>();
        String name = null, anchor = null;
        for (String line : text.replace("\r\n", "\n").split("\n", -1)) {
            Matcher b = BEGIN.matcher(line);
            if (cur == null && b.matches()) { name = b.group(1); cur = new ArrayList<>(); cur.add(line); continue; }
            if (cur != null) {
                cur.add(line);
                Matcher e = END.matcher(line);
                if (e.matches() && e.group(1).equals(name)) { blocks.add(new Block(name, anchor, cur)); cur = null; }
                continue;
            }
            base.add(line);
            if (!line.isBlank()) anchor = line;   // a block follows the nearest non-blank vanilla line
        }
        if (cur != null) throw new IllegalArgumentException("block '" + name + "' has no END marker");
        return new Parsed(base, blocks);
    }

    /**
     * @param candidates the copies, highest priority first
     * @return the merged text, or null when the copies are identical/unmarked and the caller should just take the first
     */
    static String merge(String path, List<Candidate> candidates, Consumer<String> warn) {
        // 26.2 shaders use #moj_import, 26.3 uses #include: a 26.2 copy would not compile on the target, so it is dropped when a 26.3 copy exists
        boolean any263 = candidates.stream().anyMatch(c -> c.text.contains("#include <"));
        List<Candidate> usable = new ArrayList<>();
        for (Candidate c : candidates) {
            if (any263 && c.text.contains("#moj_import") && !c.text.contains("#include <")) { warn.accept(path + ": " + c.source + "'s copy uses the 26.2 shader syntax and was left out"); continue; }
            usable.add(c);
        }
        if (usable.isEmpty()) return null;
        if (usable.stream().noneMatch(c -> hasMarkers(c.text))) return null;

        List<Parsed> parsed = new ArrayList<>();
        for (Candidate c : usable) {
            try { parsed.add(parse(c.text)); }
            catch (IllegalArgumentException e) { warn.accept(path + ": " + c.source + "'s copy is skipped (" + e.getMessage() + ")"); parsed.add(null); }
        }
        // The base is the MOST COMPLETE copy: plugins that adopt a sibling's code (SuperbVehicles' inline HUD, carried by the
        // Intercom/Radio/SCP079 packs) have extra unmarked lines; starting from a plainer copy would silently drop them.
        int baseIdx = -1, best = -1;
        for (int i = 0; i < parsed.size(); i++) {
            if (parsed.get(i) == null) continue;
            int n = lineSet(parsed.get(i).base).size();
            if (n > best) { best = n; baseIdx = i; }   // ties keep the higher-priority copy
        }
        if (baseIdx < 0) return null;
        List<String> base = parsed.get(baseIdx).base;
        java.util.Set<String> baseLines = lineSet(base);
        for (int i = 0; i < parsed.size(); i++) {
            if (parsed.get(i) == null || i == baseIdx) continue;
            java.util.Set<String> missing = lineSet(parsed.get(i).base);
            missing.removeAll(baseLines);
            if (!missing.isEmpty())
                warn.accept(path + ": " + usable.get(i).source + "'s copy has " + missing.size() + " line(s) outside its marked blocks that " + usable.get(baseIdx).source + "'s copy lacks (e.g. '" + missing.iterator().next() + "'); they are not carried over");
        }

        // insertions[k] = block texts to put after base line k, in insertion order
        Map<Integer, List<List<String>>> insertions = new LinkedHashMap<>();
        Map<String, String> applied = new LinkedHashMap<>();   // plugin name -> source that supplied it
        for (int i = 0; i < parsed.size(); i++) {
            Parsed p = parsed.get(i);
            if (p == null) continue;
            Map<String, List<Block>> byName = new LinkedHashMap<>();
            for (Block b : p.blocks) byName.computeIfAbsent(b.name, k -> new ArrayList<>()).add(b);
            for (Map.Entry<String, List<Block>> e : byName.entrySet()) {
                if (applied.containsKey(e.getKey())) {
                    if (!sameContent(e.getValue(), blocksOf(parsed.get(indexOf(usable, applied.get(e.getKey()))), e.getKey())))
                        warn.accept(path + ": " + e.getKey() + "'s blocks differ between " + applied.get(e.getKey()) + " and " + usable.get(i).source + "; the higher priority one is used");
                    continue;
                }
                // all blocks of this plugin find their anchor, or none go in
                Map<Integer, List<List<String>>> pending = new LinkedHashMap<>();
                boolean ok = true;
                for (Block b : e.getValue()) {
                    int at = anchorIndex(base, b.anchor);
                    if (at == -2) { warn.accept(path + ": " + e.getKey() + " (from " + usable.get(i).source + ") not merged - its anchor line '" + String.valueOf(b.anchor).trim() + "' is not unique in the shader"); ok = false; break; }
                    if (at == -1) { warn.accept(path + ": " + e.getKey() + " (from " + usable.get(i).source + ") not merged - its anchor line '" + String.valueOf(b.anchor).trim() + "' is missing from the shader"); ok = false; break; }
                    pending.computeIfAbsent(at, k -> new ArrayList<>()).add(b.lines);
                }
                if (!ok) continue;
                pending.forEach((k, v) -> insertions.computeIfAbsent(k, x -> new ArrayList<>()).addAll(v));
                applied.put(e.getKey(), usable.get(i).source);
            }
        }

        StringBuilder out = new StringBuilder();
        // blocks anchored before the first base line (anchor == null) go on top
        for (int k = 0; k < base.size(); k++) {
            out.append(base.get(k));
            if (k < base.size() - 1) out.append('\n');
            List<List<String>> ins = insertions.get(k);
            if (ins != null) {
                if (k == base.size() - 1) out.append('\n');
                for (int n = 0; n < ins.size(); n++) { out.append(String.join("\n", ins.get(n))); if (!(k == base.size() - 1 && n == ins.size() - 1)) out.append('\n'); }
            }
        }
        return out.toString();
    }

    /** Index of the single base line equal to the anchor, -1 if none, -2 if several. */
    private static int anchorIndex(List<String> base, String anchor) {
        if (anchor == null) return -1;
        int found = -1;
        for (int i = 0; i < base.size(); i++) if (base.get(i).strip().equals(anchor.strip()) && !anchor.isBlank()) { if (found >= 0) return -2; found = i; }
        return found;
    }

    private static List<Block> blocksOf(Parsed p, String name) { return p == null ? List.of() : p.blocks.stream().filter(b -> b.name.equals(name)).toList(); }

    private static boolean sameContent(List<Block> a, List<Block> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).lines.equals(b.get(i).lines)) return false;
        return true;
    }

    private static int indexOf(List<Candidate> l, String source) {
        for (int i = 0; i < l.size(); i++) if (l.get(i).source.equals(source)) return i;
        return 0;
    }

    /** The distinct non-blank lines, ignoring indentation, comments' trailing whitespace and the #version/#extension preamble. */
    private static java.util.Set<String> lineSet(List<String> lines) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String l : lines) {
            String t = l.strip();
            if (t.isEmpty() || t.startsWith("#version") || t.startsWith("#extension")) continue;
            out.add(t);
        }
        return out;
    }
}
