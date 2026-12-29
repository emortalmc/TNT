package dev.emortal.tnt.minestom;

import net.minestom.server.instance.block.Block;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fast block-state string parser/formatter and full-registry hash for Minestom.
 * Uses the exact same registry hash formula as Paper's {@code BlockStateStrings} so matching servers skip
 * block-state string parsing completely on cold open.
 */
public final class TntBlockStateCodec {
    private static final Logger LOGGER = LoggerFactory.getLogger(TntBlockStateCodec.class);
    private static final int AIR_STATE_ID = Block.AIR.stateId();

    private static final Map<String, Integer> PARSED_STATE_IDS = new ConcurrentHashMap<>();
    private static volatile String[] TO_STRING_CACHE;
    private static volatile long REGISTRY_HASH;

    private TntBlockStateCodec() {
    }

    /** Pre-warms block state string cache and registry hash */
    public static void prewarm() {
        registryHash();
    }

    /** Stable hash of the entire block-state registry layout so matching servers skip string parsing safely */
    public static long registryHash() {
        long hash = REGISTRY_HASH;
        if (hash != 0) return hash;
        int size = Block.statesCount();
        long h = 0x9E3779B97F4A7C15L ^ (size * 0xBF58476D1CE4E5B9L);
        for (int i = 0; i < size; i++) {
            Block b = Block.fromStateId(i);
            if (b != null) {
                long mix = (toString(i).hashCode() & 0xFFFFFFFFL) ^ ((long) i << 32);
                h = Long.rotateLeft(h ^ mix, 13) * 0x100000001B3L;
            }
        }
        if (h == 0) h = 1;
        REGISTRY_HASH = h;
        return h;
    }

    /** Parses a canonical block state string (e.g. {@code minecraft:oak_stairs[facing=north,half=top]}) to a stateId */
    public static int parseStateId(String state) {
        if (state.equals("minecraft:air") || state.equals("air")) return AIR_STATE_ID;
        Integer cached = PARSED_STATE_IDS.get(state);
        if (cached != null) return cached;

        Block parsed = Block.fromState(state);
        if (parsed != null) {
            int id = parsed.stateId();
            PARSED_STATE_IDS.putIfAbsent(state, id);
            return id;
        }
        // Fallback: try parsing without properties if unknown property exists
        int bracket = state.indexOf('[');
        if (bracket > 0) {
            Block base = Block.fromKey(state.substring(0, bracket));
            if (base != null) {
                int id = base.stateId();
                LOGGER.warn("Unknown block state properties, using default state for: {}", state);
                PARSED_STATE_IDS.putIfAbsent(state, id);
                return id;
            }
        }
        LOGGER.warn("Unknown block state, using air instead: {}", state);
        return AIR_STATE_ID;
    }

    /** Formats a Minestom block {@code stateId} to canonical {@code minecraft:name[k=v,...]} string */
    public static String toString(int stateId) {
        String[] cache = TO_STRING_CACHE;
        if (cache == null || stateId >= cache.length) {
            cache = new String[Math.max(Block.statesCount(), stateId + 1)];
            TO_STRING_CACHE = cache;
        }
        if (stateId >= 0) {
            String cached = cache[stateId];
            if (cached != null) return cached;
            Block block = Block.fromStateId(stateId);
            String formatted = block == null ? "minecraft:air" : formatBlock(block);
            cache[stateId] = formatted;
            return formatted;
        }
        return "minecraft:air";
    }

    private static String formatBlock(Block block) {
        String state = block.state();
        if (state != null && !state.isEmpty()) return state;
        return block.name();
    }
}
