package dev.emortal.tnt.core.util;

import dev.emortal.tnt.core.world.ChunkStructures;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Map;

/**
 * Version-adaptive serialization and deserialization of vanilla chunk structure starts and references across
 * Paper 1.21.11 through 26.4. Zero-allocation fast path when a chunk has no structures.
 */
public final class StructureUtil {
    private static final Logger LOGGER = LoggerFactory.getLogger(StructureUtil.class);

    /** 26.4: StructureStart.load(StructurePieceSerializationContext, CompoundTag, long, Structure) */
    private static final @Nullable MethodHandle LOAD_26_4;
    /** 1.21.11 - 26.3: StructureStart.loadStaticStart(StructurePieceSerializationContext, CompoundTag, long) */
    private static final @Nullable MethodHandle LOAD_LEGACY;

    static {
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        MethodHandle load264 = null;
        MethodHandle loadLegacy = null;
        try {
            load264 = lookup.findStatic(StructureStart.class, "load",
                    MethodType.methodType(StructureStart.class, StructurePieceSerializationContext.class, CompoundTag.class, long.class, Structure.class));
        } catch (NoSuchMethodException | IllegalAccessException _) {
            try {
                loadLegacy = lookup.findStatic(StructureStart.class, "loadStaticStart",
                        MethodType.methodType(StructureStart.class, StructurePieceSerializationContext.class, CompoundTag.class, long.class));
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new RuntimeException("Could not find StructureStart load method", e);
            }
        }
        LOAD_26_4 = load264;
        LOAD_LEGACY = loadLegacy;
    }

    private StructureUtil() {
    }

    /** Lightweight main-thread snapshot capturing references before off-thread NBT encoding */
    public record RawSnapshot(ServerLevel level, ChunkPos pos,
                              Map<Structure, StructureStart> starts,
                              Map<Structure, long[]> references) {
    }

    /** Fast main-thread capture; returns null with zero allocations if chunk has no structures */
    public static @Nullable RawSnapshot capture(ServerLevel level, ChunkAccess chunk) {
        Map<Structure, StructureStart> starts = chunk.getAllStarts();
        Map<Structure, LongSet> refs = chunk.getAllReferences();
        if (starts.isEmpty() && refs.isEmpty()) return null;

        Map<Structure, StructureStart> copiedStarts = null;
        if (!starts.isEmpty()) {
            for (Map.Entry<Structure, StructureStart> entry : starts.entrySet()) {
                StructureStart start = entry.getValue();
                if (start == null || start.getPieces().isEmpty()) continue;
                if (copiedStarts == null) copiedStarts = new HashMap<>(4);
                copiedStarts.put(entry.getKey(), start);
            }
        }

        Map<Structure, long[]> copiedRefs = null;
        if (!refs.isEmpty()) {
            for (Map.Entry<Structure, LongSet> entry : refs.entrySet()) {
                LongSet set = entry.getValue();
                if (set == null || set.isEmpty()) continue;
                if (copiedRefs == null) copiedRefs = new HashMap<>(4);
                copiedRefs.put(entry.getKey(), set.toLongArray());
            }
        }

        if (copiedStarts == null && copiedRefs == null) return null;
        return new RawSnapshot(level, chunk.getPos(),
                copiedStarts == null ? Map.of() : copiedStarts,
                copiedRefs == null ? Map.of() : copiedRefs);
    }

    /** Off-thread conversion of {@link RawSnapshot} into version-neutral {@link ChunkStructures} */
    public static @Nullable ChunkStructures finish(@Nullable RawSnapshot raw) {
        if (raw == null) return null;
        Registry<Structure> registry = raw.level().registryAccess().lookupOrThrow(Registries.STRUCTURE);

        Map<String, CompoundTag> startsOut = Map.of();
        if (!raw.starts().isEmpty()) {
            StructurePieceSerializationContext ctx = StructurePieceSerializationContext.fromLevel(raw.level());
            startsOut = new HashMap<>(raw.starts().size() * 2);
            for (Map.Entry<Structure, StructureStart> entry : raw.starts().entrySet()) {
                Identifier id = registry.getKey(entry.getKey());
                if (id == null) continue;
                CompoundTag tag = entry.getValue().createTag(ctx, raw.pos());
                if (tag != null && !tag.isEmpty()) {
                    startsOut.put(id.toString(), tag);
                }
            }
        }

        Map<String, long[]> refsOut = Map.of();
        if (!raw.references().isEmpty()) {
            refsOut = new HashMap<>(raw.references().size() * 2);
            for (Map.Entry<Structure, long[]> entry : raw.references().entrySet()) {
                Identifier id = registry.getKey(entry.getKey());
                if (id == null || entry.getValue().length == 0) continue;
                refsOut.put(id.toString(), entry.getValue());
            }
        }

        if (startsOut.isEmpty() && refsOut.isEmpty()) return null;
        return new ChunkStructures(startsOut, refsOut);
    }

    /** Applies saved structures onto {@code chunk}. Safe to run off-thread during {@code PreparedChunk.create}. */
    public static void apply(ServerLevel level, ChunkAccess chunk, @Nullable ChunkStructures structures) {
        if (structures == null || structures.isEmpty()) return;
        Registry<Structure> registry = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);

        if (!structures.starts().isEmpty()) {
            StructurePieceSerializationContext ctx = StructurePieceSerializationContext.fromLevel(level);
            long seed = level.getSeed();
            Map<Structure, StructureStart> startsMap = new HashMap<>(structures.starts().size() * 2);
            for (Map.Entry<String, CompoundTag> entry : structures.starts().entrySet()) {
                Identifier id = Identifier.tryParse(entry.getKey());
                if (id == null) continue;
                Structure structure = registry.getValue(id);
                if (structure == null) continue;
                StructureStart loaded = loadStart(ctx, entry.getValue(), seed, structure);
                if (loaded != null && !loaded.getPieces().isEmpty()) {
                    startsMap.put(structure, loaded);
                }
            }
            if (!startsMap.isEmpty()) chunk.setAllStarts(startsMap);
        }

        if (!structures.references().isEmpty()) {
            Map<Structure, LongSet> refsMap = new HashMap<>(structures.references().size() * 2);
            for (Map.Entry<String, long[]> entry : structures.references().entrySet()) {
                Identifier id = Identifier.tryParse(entry.getKey());
                if (id == null) continue;
                Structure structure = registry.getValue(id);
                if (structure == null) continue;
                long[] arr = entry.getValue();
                if (arr.length == 0) continue;
                LongOpenHashSet set = new LongOpenHashSet(arr.length);
                for (long pos : arr) set.add(pos);
                refsMap.put(structure, set);
            }
            if (!refsMap.isEmpty()) chunk.setAllReferences(refsMap);
        }
    }

    private static @Nullable StructureStart loadStart(StructurePieceSerializationContext ctx, CompoundTag tag, long seed, Structure structure) {
        try {
            if (LOAD_26_4 != null) {
                return (StructureStart) LOAD_26_4.invokeExact(ctx, tag, seed, structure);
            }
            return (StructureStart) LOAD_LEGACY.invokeExact(ctx, tag, seed);
        } catch (Throwable e) {
            LOGGER.warn("Failed to deserialize structure start {}", structure, e);
            return null;
        }
    }
}
