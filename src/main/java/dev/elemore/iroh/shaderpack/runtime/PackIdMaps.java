package dev.elemore.iroh.shaderpack.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.elemore.iroh.shaderpack.graph.PackData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The pack's block / item / entity id maps (block.properties, item.properties, entity.properties) as lookups for the
 * mesher (mc_Entity.x), entityId, blockEntityId, heldItemId (P3-5 "id maps"). Built from the front end's dump
 * (pack.json idMaps, ids in FILE order). -1 when the pack does not list a name (Iris' default).
 * <p>
 * Block states (IRIS-4b, Iris BlockMaterialMapping semantics): an entry may carry property filters
 * ("redstone_lamp:lit=true"); a block STATE gets the id of the first entry, in file order, whose filters all match
 * that state's property values (exact string compare, as Iris' checkState). A filter naming a property the block
 * does not have is ignored (Iris logs and drops it). Before IRIS-4b every state got the id of the first plain entry,
 * else the first stated one: a lit redstone lamp read as the unlit 10636 (solid, no emission, no coloured light).
 */
public final class PackIdMaps {

    /** one block.properties entry: its id and property filters (empty = every state) */
    public record StateRule(int id, Map<String, String> props) {}

    private final Map<String, Map<String, Integer>> byKind = new HashMap<>();
    private final Map<String, List<StateRule>> blockRules = new HashMap<>();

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
        List<StateRule> rules = blockRules.get(id);
        if (rules == null)
            return -1;
        for (StateRule r : rules)
            if (matches(r, prop))
                return r.id();
        return -1;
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
