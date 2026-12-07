package dev.elemore.vulkrow.shaderpack.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.elemore.vulkrow.shaderpack.graph.PackData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The pack's block / item / entity id maps (block.properties, item.properties, entity.properties) as lookups for the
 * mesher (mc_Entity.x), entityId, blockEntityId, heldItemId ("id maps"). Built from the front end's dump
 * (pack.json idMaps, ids in FILE order). -1 when the pack does not list a name (Iris' default).
 * <p>
 * Block states (Iris BlockMaterialMapping semantics): an entry may carry property filters
 * ("redstone_lamp:lit=true"); a block STATE gets the id of the first entry, in file order, whose filters all match
 * that state's property values (exact string compare, as Iris' checkState). A filter naming a property the block
 * does not have is ignored (Iris logs and drops it). Without this every state got the id of the first plain entry,
 * else the first stated one: a lit redstone lamp read as the unlit 10636 (solid, no emission, no coloured light).
 */
public final class PackIdMaps {

    /** one block.properties entry: its id and property filters (empty = every state) */
    public record StateRule(int id, Map<String, String> props) {}

    private final Map<String, Map<String, Integer>> byKind = new HashMap<>();
    private final Map<String, List<StateRule>> blockRules = new HashMap<>();
    /**
     * block.properties tag entries ({@code %leaves}, dumped as "#minecraft:leaves"), in dump order:
     * tag id (lower case, "ns:path") and the rule. Iris BlockMaterialMapping.createBlockStateIdMap maps every plain
     * entry first and the tags after them with putIfAbsent, so a tag only numbers states no plain entry matched.
     */
    private final List<Map.Entry<String, StateRule>> tagRules = new ArrayList<>();

    private PackIdMaps() {}

    public static PackIdMaps of(PackData data) {
        return ofIdMaps(data.pack.has("idMaps") ? data.pack.getAsJsonObject("idMaps") : new JsonObject());
    }

    /** from the pack.json "idMaps" object (IdMaps dump) */
    public static PackIdMaps ofIdMaps(JsonObject maps) {
        PackIdMaps m = new PackIdMaps();
        for (String kind : new String[]{"block", "item", "entity"}) {
            Map<String, Integer> plain = new HashMap<>(), stated = new HashMap<>();
            if (maps.has(kind) && maps.getAsJsonObject(kind).has("ids"))
                for (Map.Entry<String, JsonElement> e : maps.getAsJsonObject(kind).getAsJsonObject("ids").entrySet()) {
                    int id;
                    try {
                        id = Integer.parseInt(e.getKey());
                    } catch (NumberFormatException ex) {
                        continue;
                    }
                    for (JsonElement n : e.getValue().getAsJsonArray()) {
                        String s = n.isJsonPrimitive() ? n.getAsString() : n.getAsJsonObject().get("id").getAsString();
                        StateRule r = parseRule(id, s);
                        String name = s.substring(0, nameEnd(s));
                        if (name.startsWith("#")) { // a TagEntry (block map only: Iris has no item / entity tags)
                            if (kind.equals("block")) {
                                String tag = name.substring(1).toLowerCase(java.util.Locale.ROOT);
                                m.tagRules.add(Map.entry(tag.contains(":") ? tag : "minecraft:" + tag, r));
                            }
                            continue;
                        }
                        if (!name.contains(":"))
                            name = "minecraft:" + name;
                        if (r.props().isEmpty())
                            plain.putIfAbsent(name, id);
                        else
                            stated.putIfAbsent(name, id);
                        if (kind.equals("block"))
                            m.blockRules.computeIfAbsent(name, k -> new ArrayList<>()).add(r);
                    }
                }
            stated.forEach(plain::putIfAbsent);
            m.byKind.put(kind, plain);
        }
        return m;
    }

    /** end of the "ns:name" part of a dumped entry ("minecraft:redstone_lamp:lit=true" -> index of the second ':') */
    static int nameEnd(String s) {
        int c1 = s.indexOf(':');
        if (c1 < 0)
            return s.length();
        int c2 = s.indexOf(':', c1 + 1);
        if (s.substring(c1 + 1, c2 < 0 ? s.length() : c2).contains("=")) // "name:prop=v" (no namespace)
            return c1;
        return c2 < 0 ? s.length() : c2;
    }

    static StateRule parseRule(int id, String s) {
        int end = nameEnd(s);
        Map<String, String> props = new java.util.LinkedHashMap<>();
        if (end < s.length())
            for (String kv : s.substring(end + 1).split(":")) {
                int eq = kv.indexOf('=');
                if (eq > 0)
                    props.put(kv.substring(0, eq), kv.substring(eq + 1));
            }
        return new StateRule(id, Map.copyOf(props));
    }

    /** registry id -> mc_Entity.x with no state (first plain entry, else the first stated one); synthetic scenes */
    public Map<String, Integer> blockMap() {
        return java.util.Collections.unmodifiableMap(new HashMap<>(byKind.get("block")));
    }

    public int block(String id) {
        return byKind.get("block").getOrDefault(id, -1);
    }

    /**
     * mc_Entity.x for one block STATE (Iris semantics, see the class comment): {@code prop} answers the state's value
     * of a property by name, or null when the block has no such property.
     */
    public int block(String id, Function<String, String> prop) {
        return block(id, prop, null);
    }

    /**
     * As {@link #block(String, Function)}, then the tag entries (Iris order: plain entries win, tags in file order, the
     * first matching tag rule numbers the state). {@code inTag} answers whether the block is in a block tag ("ns:path",
     * lower case; Iris matches tag names ignoring case); null = no tag lookup.
     */
    public int block(String id, Function<String, String> prop, java.util.function.Predicate<String> inTag) {
        List<StateRule> rules = blockRules.get(id);
        if (rules != null)
            for (StateRule r : rules)
                if (matches(r, prop))
                    return r.id();
        if (inTag != null)
            for (Map.Entry<String, StateRule> t : tagRules)
                if (inTag.test(t.getKey()) && matches(t.getValue(), prop))
                    return t.getValue().id();
        return -1;
    }

    /** the tag ids block.properties names (lower case "ns:path"), dump order, duplicates kept */
    public List<String> blockTags() {
        return tagRules.stream().map(Map.Entry::getKey).toList();
    }

    static boolean matches(StateRule r, Function<String, String> prop) {
        for (Map.Entry<String, String> c : r.props().entrySet()) {
            String actual = prop.apply(c.getKey());
            if (actual != null && !actual.equals(c.getValue()))
                return false;
        }
        return true;
    }

    public int item(String id) {
        return byKind.get("item").getOrDefault(id, -1);
    }

    public int entity(String id) {
        return byKind.get("entity").getOrDefault(id, -1);
    }

    public int size(String kind) {
        return byKind.getOrDefault(kind, Map.of()).size();
    }
}
