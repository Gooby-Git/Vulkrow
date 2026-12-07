package dev.elemore.vulkrow.frame;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * compiled graphs cached by configuration. A plan depends on the tier, the
 * shader pack, the enabled options, render and display size and the device profile; never on per-frame data. The frame
 * loop reads {@link #current()} (one field) and only when something announced a configuration change
 * ({@link #invalidate}: option, tier, pack, resize, device) does it build a {@link Key} and {@link #select} a plan: no
 * hashing, lookup or allocation on frames where nothing changed. Plans are kept LRU ({@link #capacity}), so toggling an
 * option back and forth compiles each permutation once.
 * <p>
 * Pure; the executor's transient memory is per plan and rebuilt by the caller when {@link #select} returns true.
 */
public final class GraphCache<K> {
    /** a convenient key for frontends: every input a compiled plan depends on */
    public record Key(int tier, long pack, long options, int renderWidth, int renderHeight, int displayWidth, int displayHeight, long profile,
                      boolean asyncQueue) {}

    private final int capacity;
    private final LinkedHashMap<K, CompiledGraph> plans;
    private K currentKey;
    private CompiledGraph current;
    private boolean dirty = true;
    public long hits, compiles, evictions, selects;

    public GraphCache(int capacity) {
        this.capacity = Math.max(1, capacity);
        this.plans = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, CompiledGraph> e) {
                boolean drop = size() > GraphCache.this.capacity;
                if (drop) evictions++;
                return drop;
            }
        };
    }

    /** the plan to record this frame (null before the first select) */
    public CompiledGraph current() {
        return current;
    }

    public K currentKey() {
        return currentKey;
    }

    /** something the plan depends on changed: the next {@link #needsSelect} is true */
    public void invalidate() {
        dirty = true;
    }

    public boolean needsSelect() {
        return dirty;
    }

    /**
     * Makes the plan for {@code key} current, compiling it on a miss. True when the current plan changed (the executor
     * must rebuild); false when the key is the current one.
     */
    public boolean select(K key, Function<K, CompiledGraph> compiler) {
        selects++;
        if (current != null && key.equals(currentKey)) {
            dirty = false;
            return false;
        }
        CompiledGraph g = plans.get(key);
        if (g == null) {
            g = compiler.apply(key); // a refused graph throws here and leaves the cache dirty (the change is not lost)
            compiles++;
            plans.put(key, g);
        } else hits++;
        dirty = false;
        currentKey = key;
        current = g;
        return true;
    }

    public int size() {
        return plans.size();
    }

    public int capacity() {
        return capacity;
    }

    public void clear() {
        plans.clear();
        current = null;
        currentKey = null;
        dirty = true;
    }
}
