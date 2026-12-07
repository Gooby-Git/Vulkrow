package dev.elemore.vulkrow.shaderpack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stage (ii), id maps: {@code block.properties}, {@code item.properties}, {@code entity.properties}, read with
 * the same conditional preprocessing as shaders.properties (standard + option macros).
 * Entry syntax: {@code name}, {@code ns:name}, {@code ns:name:prop=value:prop2=value} (a bare first segment is
 * minecraft:), several values of one property as {@code prop=a,b}. {@code layer.<solid|cutout|translucent>}
 * keys are kept apart. A name mapped twice keeps its first id (recorded as a conflict).
 */
public final class IdMaps implements Json.Dumpable {

    public record Entry(String id, Map<String, String> states) {}

    public static final class Map1 implements Json.Dumpable {
        public final String kind;
        /** file order of the ids (Iris' Int2ObjectLinkedOpenHashMap): a state listed under two ids gets the
         *  FIRST id in the file (Iris putIfAbsent), so the order must survive the dump. Was a TreeMap (numeric order). */
        public final Map<Integer, List<Entry>> ids = new LinkedHashMap<>();
        public final Map<String, List<String>> layers = new LinkedHashMap<>();
        public final List<String> conflicts = new ArrayList<>();
        public final List<String> notes = new ArrayList<>();
        public boolean present;

        Map1(String kind) {
            this.kind = kind;
        }

        @Override
        public Object toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("present", present);
            int entries = 0;
            for (List<Entry> l : ids.values())
                entries += l.size();
            m.put("idCount", ids.size());
            m.put("entryCount", entries);
            Map<String, Object> ix = new LinkedHashMap<>();
            ids.forEach((id, l) -> {
                List<String> s = new ArrayList<>();
                for (Entry e : l) {
                    StringBuilder sb = new StringBuilder(e.id());
                    e.states().forEach((k, v) -> sb.append(':').append(k).append('=').append(v));
                    s.add(sb.toString());
                }
                ix.put(String.valueOf(id), s);
            });
            m.put("ids", ix);
            m.put("layers", layers);
            m.put("conflicts", conflicts);
            m.put("notes", notes);
            return m;
        }
    }

    public final Map1 blocks = new Map1("block");
    public final Map1 items = new Map1("item");
    public final Map1 entities = new Map1("entity");

    /**
     * the id maps exactly as Iris's IdMap read them (jcpp preprocessing with option values and the standard
     * macros, BlockEntry / TagEntry parsing, item and entity maps, layer.* render types). Only presented in this
     * record's shape for the dump and PackIdMaps.
     */
    public static IdMaps fromIris(PackSource pack, dev.elemore.vulkrow.shaderpack.iris.shaderpack.IdMap im) {
        IdMaps m = new IdMaps();
        m.blocks.present = pack.text("block.properties") != null;
        m.items.present = pack.text("item.properties") != null;
        m.entities.present = pack.text("entity.properties") != null;
        im.getBlockProperties().forEach((id, list) -> {
            List<Entry> l = m.blocks.ids.computeIfAbsent(id, x -> new ArrayList<>());
            for (var be : list)
                l.add(new Entry(be.id().toString(), new LinkedHashMap<>(be.propertyPredicates())));
        });
        im.getTagEntries().forEach((id, list) -> {
            List<Entry> l = m.blocks.ids.computeIfAbsent(id, x -> new ArrayList<>());
            for (var te : list)
                l.add(new Entry("#" + te.id().toString(), new LinkedHashMap<>(te.propertyPredicates())));
        });
        for (var e : ((it.unimi.dsi.fastutil.objects.Object2IntMap<dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId>) im.getItemIdMap()).object2IntEntrySet())
            m.items.ids.computeIfAbsent(e.getIntValue(), x -> new ArrayList<>()).add(new Entry(e.getKey().toString(), Map.of()));
        for (var e : ((it.unimi.dsi.fastutil.objects.Object2IntMap<dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId>) im.getEntityIdMap()).object2IntEntrySet())
            m.entities.ids.computeIfAbsent(e.getIntValue(), x -> new ArrayList<>()).add(new Entry(e.getKey().toString(), Map.of()));
        im.getBlockRenderTypeMap().forEach((id, type) ->
                m.blocks.layers.computeIfAbsent(type.name().toLowerCase(java.util.Locale.ROOT), x -> new ArrayList<>()).add(id.toString()));
        return m;
    }

    @Override
    public Object toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("block", blocks);
        m.put("item", items);
        m.put("entity", entities);
        return m;
    }
}
