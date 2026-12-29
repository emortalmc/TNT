package dev.emortal.tnt.core.util;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.emortal.tnt.core.NmsCompats;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class BlockStateStrings {
    private static final Logger LOGGER = LoggerFactory.getLogger(BlockStateStrings.class);

    /** Parsing takes longer than anything else that is done for a palette entry. Limited by how many block states exist */
    private static final Map<String, BlockState> PARSED = new ConcurrentHashMap<>();
    private static volatile @Nullable String[] TO_STRING_CACHE;
    private static volatile long REGISTRY_HASH;

    private BlockStateStrings() {
    }

    /** Stable hash of the ENTIRE BLOCK_STATE_REGISTRY layout so matching servers can skip string parsing safely */
    public static long registryHash() {
        long hash = REGISTRY_HASH;
        if (hash != 0) return hash;
        int size = Block.BLOCK_STATE_REGISTRY.size();
        long h = 0x9E3779B97F4A7C15L ^ (size * 0xBF58476D1CE4E5B9L);
        for (int i = 0; i < size; i++) {
            BlockState s = Block.BLOCK_STATE_REGISTRY.byId(i);
            if (s != null) {
                long mix = (toString(s).hashCode() & 0xFFFFFFFFL) ^ ((long) i << 32);
                h = Long.rotateLeft(h ^ mix, 13) * 0x100000001B3L;
            }
        }
        if (h == 0) h = 1;
        REGISTRY_HASH = h;
        return h;
    }

    /** Air if the block state doesn't exist */
    public static BlockState parse(String string) {
        BlockState known = PARSED.get(string);
        if (known != null) return known;

        BlockState fast = parseFast(string);
        if (fast != null) {
            if (string.equals(toString(fast))) PARSED.put(string, fast);
            return fast;
        }

        try {
            StringReader reader = new StringReader(string);
            BlockState state = NmsCompats.get().parseBlockState(reader);
            if (!reader.canRead()) {
                // Properties can be left out or in any order, which are too many ways to write the same block
                if (string.equals(toString(state))) PARSED.put(string, state);
                return state;
            }
        } catch (CommandSyntaxException | IllegalArgumentException _) {
        }
        LOGGER.warn("Unknown block state, using air instead: {}", string);
        return Blocks.AIR.defaultBlockState();
    }

    /** Direct zero-Brigadier parser for canonical strings like minecraft:oak_stairs[facing=north,half=top] */
    private static @Nullable BlockState parseFast(String string) {
        int bracket = string.indexOf('[');
        String blockName = bracket < 0 ? string : string.substring(0, bracket);
        Identifier id = Identifier.tryParse(blockName);
        if (id == null) return null;
        Optional<Block> optBlock = BuiltInRegistries.BLOCK.getOptional(id);
        if (optBlock.isEmpty()) return null;
        Block block = optBlock.get();
        BlockState state = block.defaultBlockState();
        if (bracket < 0) return state;

        int len = string.length();
        if (len < bracket + 2 || string.charAt(len - 1) != ']') return null;
        if (bracket + 2 == len) return state; // empty []

        StateDefinition<Block, BlockState> definition = block.getStateDefinition();
        int pos = bracket + 1;
        int end = len - 1;
        while (pos < end) {
            int eq = string.indexOf('=', pos);
            if (eq < 0 || eq >= end) return null;
            int comma = string.indexOf(',', eq + 1);
            int valEnd = (comma < 0 || comma > end) ? end : comma;
            String key = string.substring(pos, eq);
            String val = string.substring(eq + 1, valEnd);
            Property<?> prop = definition.getProperty(key);
            if (prop == null) return null;
            state = setProperty(state, prop, val);
            if (state == null) return null;
            pos = valEnd + 1;
        }
        return state;
    }

    private static <T extends Comparable<T>> @Nullable BlockState setProperty(BlockState state, Property<T> prop, String val) {
        Optional<T> parsed = prop.getValue(val);
        return parsed.isPresent() ? state.setValue(prop, parsed.get()) : null;
    }

    /** minecraft:oak_stairs[facing=north,half=top,...] */
    public static String toString(BlockState state) {
        int id = Block.getId(state);
        String[] cache = TO_STRING_CACHE;
        if (cache == null || id >= cache.length) {
            cache = new String[Math.max(Block.BLOCK_STATE_REGISTRY.size(), id + 1)];
            TO_STRING_CACHE = cache;
        }
        if (id >= 0) {
            String cached = cache[id];
            if (cached != null) return cached;
            String formatted = formatState(state);
            cache[id] = formatted;
            return formatted;
        }
        return formatState(state);
    }

    private static String formatState(BlockState state) {
        return state.toString().replace("Block{", "").replace("}", "");
    }
}
