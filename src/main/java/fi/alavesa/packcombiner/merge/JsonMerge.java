package fi.alavesa.packcombiner.merge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Comparator;
import java.util.function.Consumer;

/**
 * Type-aware merging of the JSON files two packs can both ship. Every method takes the higher-priority file as
 * {@code a} and the lower-priority one as {@code b} and returns a NEW element; where the two disagree and no
 * sensible union exists, {@code a} wins and {@code warn} gets a line. Nothing here mutates its arguments.
 */
final class JsonMerge {
    private JsonMerge() { }

    private static final String VANILLA_PREFIX = "minecraft:";

    // ------------------------------------------------------------------ small files: union of keys / lists

    /** lang/*.json: a flat key -> text map. */
    static JsonObject lang(JsonObject a, JsonObject b, Consumer<String> warn) {
        JsonObject out = a.deepCopy();
        for (var e : b.entrySet()) {
            if (!out.has(e.getKey())) out.add(e.getKey(), e.getValue().deepCopy());
            else if (!out.get(e.getKey()).equals(e.getValue())) warn.accept("lang key '" + e.getKey() + "' differs, higher priority kept");
        }
        return out;
    }

    /** font/*.json: providers are tried in order, so the higher-priority pack's come first; exact duplicates are dropped. */
    static JsonObject font(JsonObject a, JsonObject b) { return concat(a, b, "providers"); }

    /** atlases/*.json: sources of both, without duplicates. */
    static JsonObject atlas(JsonObject a, JsonObject b) { return concat(a, b, "sources"); }

    /** Legacy models/item/*.json: the predicate overrides of both (the same list of overrides, in priority order). */
    static JsonObject model(JsonObject a, JsonObject b, Consumer<String> warn) {
        if (!a.has("overrides") && !b.has("overrides")) { if (!a.equals(b)) warn.accept("model differs and has no overrides to merge, higher priority kept"); return a.deepCopy(); }
        JsonObject out = concat(a, b, "overrides");
        JsonObject restA = a.deepCopy(), restB = b.deepCopy();
        restA.remove("overrides"); restB.remove("overrides");
        if (!restA.equals(restB) && !restA.entrySet().isEmpty() && !restB.entrySet().isEmpty()) warn.accept("model bodies differ, higher priority kept (overrides merged)");
        else if (restA.entrySet().isEmpty()) for (var e : restB.entrySet()) out.add(e.getKey(), e.getValue().deepCopy());
        return out;
    }

    private static JsonObject concat(JsonObject a, JsonObject b, String key) {
        JsonObject out = a.deepCopy();
        JsonArray list = out.has(key) && out.get(key).isJsonArray() ? out.getAsJsonArray(key) : new JsonArray();
        if (b.has(key) && b.get(key).isJsonArray()) for (JsonElement e : b.getAsJsonArray(key)) if (!contains(list, e)) list.add(e.deepCopy());
        out.add(key, list);
        for (var e : b.entrySet()) if (!out.has(e.getKey())) out.add(e.getKey(), e.getValue().deepCopy());
        return out;
    }

    /**
     * sounds.json: events only one pack defines are kept. An event BOTH define is a collision (reported through
     * {@code collision}): APPEND_SOUNDS_ARRAY joins the sound lists ("replace" stays true when either wants it),
     * HIGHEST_PRIORITY_WINS keeps the higher-priority pack's event whole.
     */
    static JsonObject sounds(JsonObject a, JsonObject b, MergeRules.SoundsPolicy policy, Consumer<String> collision) {
        JsonObject out = a.deepCopy();
        for (var e : b.entrySet()) {
            if (!out.has(e.getKey())) { out.add(e.getKey(), e.getValue().deepCopy()); continue; }
            if (!out.get(e.getKey()).isJsonObject() || !e.getValue().isJsonObject()) continue;
            JsonObject ea = out.getAsJsonObject(e.getKey()), eb = e.getValue().getAsJsonObject();
            if (ea.equals(eb)) continue;
            collision.accept(e.getKey());
            if (policy == MergeRules.SoundsPolicy.HIGHEST_PRIORITY_WINS) continue;
            JsonArray list = ea.has("sounds") && ea.get("sounds").isJsonArray() ? ea.getAsJsonArray("sounds") : new JsonArray();
            if (eb.has("sounds") && eb.get("sounds").isJsonArray()) for (JsonElement s : eb.getAsJsonArray("sounds")) if (!contains(list, s)) list.add(s.deepCopy());
            ea.add("sounds", list);
            if (bool(ea, "replace") || bool(eb, "replace")) ea.addProperty("replace", true);
            for (var f : eb.entrySet()) if (!ea.has(f.getKey())) ea.add(f.getKey(), f.getValue().deepCopy());
        }
        return out;
    }

    /** blockstates/*.json: variants by key, multipart parts of both. */
    static JsonObject blockstate(JsonObject a, JsonObject b, Consumer<String> warn) {
        JsonObject out = a.deepCopy();
        if (b.has("variants") && b.get("variants").isJsonObject()) {
            JsonObject va = out.has("variants") && out.get("variants").isJsonObject() ? out.getAsJsonObject("variants") : new JsonObject();
            for (var e : b.getAsJsonObject("variants").entrySet()) {
                if (!va.has(e.getKey())) va.add(e.getKey(), e.getValue().deepCopy());
                else if (!va.get(e.getKey()).equals(e.getValue())) warn.accept("blockstate variant '" + e.getKey() + "' differs, higher priority kept");
            }
            out.add("variants", va);
        }
        if (b.has("multipart") && b.get("multipart").isJsonArray()) {
            JsonArray list = out.has("multipart") && out.get("multipart").isJsonArray() ? out.getAsJsonArray("multipart") : new JsonArray();
            for (JsonElement e : b.getAsJsonArray("multipart")) if (!contains(list, e)) list.add(e.deepCopy());
            out.add("multipart", list);
        }
        return out;
    }

    // ------------------------------------------------------------------ items/*.json (26.x item model definitions)

    /**
     * Two definitions of the same item (every plugin that adds a custom_model_data variant of paper, carrot_on_a_stick...
     * ships its own items/paper.json): the dispatch trees are merged so every pack's variants stay selectable.
     */
    static JsonObject itemDefinition(JsonObject a, JsonObject b, Consumer<String> warn) {
        JsonObject out = a.deepCopy();
        if (a.has("model") && b.has("model") && a.get("model").isJsonObject() && b.get("model").isJsonObject())
            out.add("model", itemModel(a.getAsJsonObject("model"), b.getAsJsonObject("model"), warn));
        else if (!a.has("model") && b.has("model")) out.add("model", b.get("model").deepCopy());
        // swapping the stack must not replay the hand-raise animation if ANY pack asked for that (guns), and an oversized GUI model if any needs it
        if (a.has("hand_animation_on_swap") || b.has("hand_animation_on_swap")) out.addProperty("hand_animation_on_swap", (!a.has("hand_animation_on_swap") || bool(a, "hand_animation_on_swap")) && (!b.has("hand_animation_on_swap") || bool(b, "hand_animation_on_swap")));
        if (bool(a, "oversized_in_gui") || bool(b, "oversized_in_gui")) out.addProperty("oversized_in_gui", true);
        for (var e : b.entrySet()) if (!out.has(e.getKey())) out.add(e.getKey(), e.getValue().deepCopy());
        return out;
    }

    static JsonObject itemModel(JsonObject a, JsonObject b, Consumer<String> warn) {
        if (a.equals(b)) return a.deepCopy();
        if (isVanillaPlain(b)) return a.deepCopy();
        if (isVanillaPlain(a)) return withFallback(b, a);
        String ta = str(a, "type"), tb = str(b, "type");
        if (ta.equals("minecraft:select") && tb.equals("minecraft:select") && same(a, b, "property", "component", "block_state_property", "data_component") && same(a, b, "index")) {
            JsonObject out = a.deepCopy();
            JsonArray cases = out.has("cases") ? out.getAsJsonArray("cases") : new JsonArray();
            if (b.has("cases")) for (JsonElement c : b.getAsJsonArray("cases")) mergeCase(cases, c.getAsJsonObject(), warn);
            out.add("cases", cases);
            return fallbackOf(out, b, warn);
        }
        if (ta.equals("minecraft:range_dispatch") && tb.equals("minecraft:range_dispatch") && same(a, b, "property", "index", "scale", "target", "period", "source", "wrap", "component")) {
            JsonObject out = a.deepCopy();
            JsonArray entries = out.has("entries") ? out.getAsJsonArray("entries") : new JsonArray();
            if (b.has("entries")) for (JsonElement n : b.getAsJsonArray("entries")) mergeEntry(entries, n.getAsJsonObject(), warn);
            out.add("entries", sortByThreshold(entries));
            return fallbackOf(out, b, warn);
        }
        if (ta.equals("minecraft:condition") && tb.equals("minecraft:condition") && same(a, b, "property", "component", "predicate", "index", "extra_predicate")) {
            JsonObject out = a.deepCopy();
            for (String k : new String[]{"on_true", "on_false"}) {
                if (a.has(k) && b.has(k)) out.add(k, itemModel(a.getAsJsonObject(k), b.getAsJsonObject(k), warn));
                else if (b.has(k)) out.add(k, b.get(k).deepCopy());
            }
            return out;
        }
        // different dispatch kinds on the same item (e.g. a select on custom_model_data and a range_dispatch on it):
        // the other pack's tree becomes what the first one falls back to
        if (isDispatch(ta) && isDispatch(tb)) return fallbackOf(a.deepCopy(), b, warn);
        warn.accept("item model trees of type " + ta + " and " + tb + " cannot be merged, higher priority kept");
        return a.deepCopy();
    }

    private static boolean isDispatch(String t) { return t.equals("minecraft:select") || t.equals("minecraft:range_dispatch") || t.equals("minecraft:condition"); }

    /** {@code out.fallback} becomes the merge of its own fallback and {@code other}'s (or {@code other} itself when it has none). */
    private static JsonObject fallbackOf(JsonObject out, JsonObject other, Consumer<String> warn) {
        // dispatches of different kinds: the whole other tree is the fallback candidate; of the same kind: its fallback is
        JsonObject theirs = !sameKind(out, other) ? other : other.has("fallback") && other.get("fallback").isJsonObject() ? other.getAsJsonObject("fallback") : null;
        if (theirs == null) return out;
        if (out.has("fallback") && out.get("fallback").isJsonObject()) out.add("fallback", itemModel(out.getAsJsonObject("fallback"), theirs, warn));
        else out.add("fallback", theirs.deepCopy());
        return out;
    }

    private static boolean sameKind(JsonObject a, JsonObject b) { return str(a, "type").equals(str(b, "type")); }

    private static JsonObject withFallback(JsonObject dispatch, JsonObject plain) {
        JsonObject out = dispatch.deepCopy();
        if (isDispatch(str(out, "type")) && !out.has("fallback")) out.add("fallback", plain.deepCopy());
        return out;
    }

    /** The model is vanilla's own (minecraft:item/...): the "nothing special" answer a custom pack's tree falls back to. */
    static boolean isVanillaPlain(JsonObject m) {
        if (!str(m, "type").equals("minecraft:model") || !m.has("model") || !m.get("model").isJsonPrimitive()) return false;
        String id = m.get("model").getAsString();
        return (id.startsWith(VANILLA_PREFIX) || !id.contains(":")) && !m.has("tints");
    }

    private static void mergeCase(JsonArray cases, JsonObject incoming, Consumer<String> warn) {
        for (int i = 0; i < cases.size(); i++) {
            JsonObject c = cases.get(i).getAsJsonObject();
            if (c.has("when") && c.get("when").equals(incoming.get("when"))) {
                if (c.has("model") && incoming.has("model")) c.add("model", itemModel(c.getAsJsonObject("model"), incoming.getAsJsonObject("model"), warn));
                return;
            }
        }
        cases.add(incoming.deepCopy());
    }

    private static void mergeEntry(JsonArray entries, JsonObject incoming, Consumer<String> warn) {
        for (int i = 0; i < entries.size(); i++) {
            JsonObject c = entries.get(i).getAsJsonObject();
            if (c.has("threshold") && incoming.has("threshold") && c.get("threshold").getAsDouble() == incoming.get("threshold").getAsDouble()) {
                if (c.has("model") && incoming.has("model")) c.add("model", itemModel(c.getAsJsonObject("model"), incoming.getAsJsonObject("model"), warn));
                return;
            }
        }
        entries.add(incoming.deepCopy());
    }

    private static JsonArray sortByThreshold(JsonArray entries) {
        java.util.List<JsonElement> l = new java.util.ArrayList<>();
        entries.forEach(l::add);
        l.sort(Comparator.comparingDouble(e -> e.getAsJsonObject().has("threshold") ? e.getAsJsonObject().get("threshold").getAsDouble() : 0));
        JsonArray out = new JsonArray();
        l.forEach(out::add);
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static boolean same(JsonObject a, JsonObject b, String... keys) {
        for (String k : keys) {
            JsonElement x = a.get(k), y = b.get(k);
            if (x == null ? y != null : !x.equals(y)) return false;
        }
        return true;
    }

    static String str(JsonObject o, String key) { return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : ""; }

    private static boolean bool(JsonObject o, String key) { return o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean(); }

    private static boolean contains(JsonArray list, JsonElement e) {
        for (JsonElement x : list) if (x.equals(e)) return true;
        return false;
    }
}
