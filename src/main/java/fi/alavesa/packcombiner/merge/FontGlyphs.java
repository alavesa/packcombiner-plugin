package fi.alavesa.packcombiner.merge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds codepoints two different packs both claim in the same font file (typically a Private Use Area character like
 * U+E000 in minecraft:default). Minecraft silently lets the first provider win, so one plugin's icon turns into the
 * other's - a bug that never shows up in a log. Only bitmap {@code chars} and space {@code advances} claim codepoints.
 */
final class FontGlyphs {
    private FontGlyphs() { }

    /** One finding: the codepoint and the two claimants. */
    record Collision(int codepoint, String sourceA, String claimA, String sourceB, String claimB) {
        String describe(String path) {
            return "[FONT GLYPH COLLISION] " + path + ": U+" + String.format("%04X", codepoint) + " is claimed by " + sourceA + " (" + claimA + ") and " + sourceB + " (" + claimB + ")";
        }
    }

    /** @param bySource the font file's JSON of each contributing source, in priority order (highest first) */
    static List<Collision> collisions(Map<String, JsonObject> bySource) {
        Map<Integer, String[]> seen = new LinkedHashMap<>();   // codepoint -> {source, claim}
        List<Collision> out = new ArrayList<>();
        for (Map.Entry<String, JsonObject> e : bySource.entrySet()) {
            Map<Integer, String> mine = claims(e.getValue());
            for (Map.Entry<Integer, String> c : mine.entrySet()) {
                String[] prev = seen.get(c.getKey());
                if (prev == null) { seen.put(c.getKey(), new String[]{e.getKey(), c.getValue()}); continue; }
                if (!prev[0].equals(e.getKey()) && !prev[1].equals(c.getValue())) out.add(new Collision(c.getKey(), prev[0], prev[1], e.getKey(), c.getValue()));
            }
        }
        return out;
    }

    /** codepoint -> what claims it ("bitmap ns:file.png" / "space"). */
    static Map<Integer, String> claims(JsonObject font) {
        Map<Integer, String> out = new LinkedHashMap<>();
        if (!font.has("providers") || !font.get("providers").isJsonArray()) return out;
        for (JsonElement el : font.getAsJsonArray("providers")) {
            if (!el.isJsonObject()) continue;
            JsonObject p = el.getAsJsonObject();
            String type = JsonMerge.str(p, "type");
            if (type.equals("bitmap") && p.has("chars") && p.get("chars").isJsonArray()) {
                String claim = "bitmap " + JsonMerge.str(p, "file");
                for (JsonElement row : p.getAsJsonArray("chars")) if (row.isJsonPrimitive()) row.getAsString().codePoints().filter(cp -> cp != 0 && cp != ' ').forEach(cp -> out.putIfAbsent(cp, claim));
            } else if (type.equals("space") && p.has("advances") && p.get("advances").isJsonObject()) {
                for (String k : p.getAsJsonObject("advances").keySet()) k.codePoints().forEach(cp -> out.putIfAbsent(cp, "space"));
            }
        }
        return out;
    }
}
