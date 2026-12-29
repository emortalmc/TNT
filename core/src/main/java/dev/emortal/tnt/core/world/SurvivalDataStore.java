package dev.emortal.tnt.core.world;

import com.mojang.serialization.Codec;
import dev.hallock.zstd.Zstd;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Persists vanilla survival sidecar data ({@code raids.dat}, {@code map_*.dat}, {@code idcounts.dat}, etc.) inside
 * TNT worlds when {@code survival: true} is enabled. Works across Paper 1.21.11 ({@code DimensionDataStorage}) and
 * 26.1.2+ ({@code SavedDataStorage}) while cleaning up any temporary unpacked files on unload.
 */
public final class SurvivalDataStore {
    private static final Logger LOGGER = LoggerFactory.getLogger(SurvivalDataStore.class);
    /** "TNTD" */
    private static final int MAGIC = 0x544E5444;
    private static final byte FORMAT_VERSION = 1;
    /** Raw uncompressed NBT entries (0 = legacy gzipped entries, 1 = uncompressed NBT re-gzipped on unpack) */
    private static final byte FLAG_RAW_NBT = 1;
    private static final Set<String> IGNORED_IDS = Set.of(
            "minecraft:world_gen_settings", "world_gen_settings",
            "minecraft:game_rules", "game_rules"
    );

    private final Map<String, byte[]> entries = new ConcurrentHashMap<>();
    private volatile @Nullable Path unpackedDataFolder;

    public SurvivalDataStore() {
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public Map<String, byte[]> entries() {
        return Collections.unmodifiableMap(entries);
    }

    /** Deserializes a sidecar blob (ZSTD-compressed or raw TNTD), or returns an empty store if empty/null */
    public static SurvivalDataStore deserialize(byte @Nullable [] data) {
        SurvivalDataStore store = new SurvivalDataStore();
        if (data == null || data.length == 0) return store;
        try {
            byte[] raw = isRawTntd(data) ? data : decompressZstd(data);
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
                int magic = in.readInt();
                byte verAndFlags = in.readByte();
                int ver = verAndFlags & 0x0F;
                boolean rawNbt = (verAndFlags & (FLAG_RAW_NBT << 4)) != 0;
                if (magic != MAGIC || ver != FORMAT_VERSION) {
                    LOGGER.warn("Ignoring unknown survival sidecar format (magic={}, version={})", magic, ver);
                    return store;
                }
                int count = in.readInt();
                if (count < 0 || count > raw.length / 6) {
                    LOGGER.warn("Ignoring survival sidecar with invalid entry count {}", count);
                    return store;
                }
                for (int i = 0; i < count; i++) {
                    String key = in.readUTF();
                    int len = in.readInt();
                    if (len < 0 || len > raw.length) {
                        LOGGER.warn("Ignoring survival sidecar entry '{}' with invalid length {}", key, len);
                        return store;
                    }
                    byte[] bytes = in.readNBytes(len);
                    if (bytes.length == len) {
                        store.entries.put(key, rawNbt ? gzipNbt(bytes) : bytes);
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to deserialize survival sidecar data", e);
        }
        return store;
    }

    private static boolean isRawTntd(byte[] data) {
        return data.length >= 5
                && data[0] == (byte) (MAGIC >>> 24)
                && data[1] == (byte) (MAGIC >>> 16)
                && data[2] == (byte) (MAGIC >>> 8)
                && data[3] == (byte) MAGIC;
    }

    private static byte[] gzipNbt(byte[] rawNbt) throws IOException {
        CompoundTag root = NbtIo.read(new DataInputStream(new ByteArrayInputStream(rawNbt)), net.minecraft.nbt.NbtAccounter.create(64L << 20));
        ByteArrayOutputStream baos = new ByteArrayOutputStream(rawNbt.length);
        NbtIo.writeCompressed(root, baos);
        return baos.toByteArray();
    }

    /** Serializes all sidecar entries to a standalone ZSTD blob (for regional data.tnt) */
    public byte[] serialize() {
        return serialize(true);
    }

    /**
     * Serializes all sidecar entries. Stores raw NBT entries (no inner GZIP) to avoid double/triple compression;
     * when {@code compressOuter} is true (standalone regional {@code data.tnt}), wraps the result in ZSTD.
     */
    public byte[] serialize(boolean compressOuter) {
        if (entries.isEmpty()) return new byte[0];
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(1024);
            try (DataOutputStream out = new DataOutputStream(baos)) {
                out.writeInt(MAGIC);
                out.writeByte(FORMAT_VERSION | (FLAG_RAW_NBT << 4));
                List<Map.Entry<String, byte[]>> sorted = new ArrayList<>(entries.entrySet());
                sorted.sort(Map.Entry.comparingByKey());
                out.writeInt(sorted.size());
                for (Map.Entry<String, byte[]> e : sorted) {
                    out.writeUTF(e.getKey());
                    byte[] payload = e.getValue();
                    CompoundTag root = NbtIo.readCompressed(new ByteArrayInputStream(payload), net.minecraft.nbt.NbtAccounter.create(64L << 20));
                    ByteArrayOutputStream rawBuf = new ByteArrayOutputStream(payload.length * 2);
                    NbtIo.write(root, new DataOutputStream(rawBuf));
                    payload = rawBuf.toByteArray();
                    out.writeInt(payload.length);
                    out.write(payload);
                }
            }
            byte[] bytes = baos.toByteArray();
            return compressOuter ? compressZstd(bytes) : bytes;
        } catch (IOException e) {
            LOGGER.warn("Failed to serialize survival sidecar data", e);
            return new byte[0];
        }
    }

    /**
     * Unpacks saved {@code .dat} entries into the level's temporary {@code data/} directory so Minecraft's native
     * {@code SavedDataStorage}/{@code DimensionDataStorage} loads them with full DataFixer support.
     */
    public void unpackToLevel(ServerLevel level) {
        if (entries.isEmpty()) return;
        try {
            Object storage = getDataStorage(level);
            if (storage == null) return;
            Path dataFolder = getDataFolder(storage);
            if (dataFolder == null) return;
            boolean usesIdentifiers = storageUsesIdentifiers(storage);
            Files.createDirectories(dataFolder);
            this.unpackedDataFolder = dataFolder;

            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                Path target = resolveTargetPath(dataFolder, entry.getKey(), usesIdentifiers);
                if (target == null || !target.normalize().startsWith(dataFolder.normalize())) continue;
                Files.createDirectories(target.getParent());
                Files.write(target, entry.getValue());
            }
        } catch (Throwable e) {
            LOGGER.warn("Failed to unpack survival sidecar data for level {}", level.dimension(), e);
        }
    }

    /**
     * Snapshots all live {@link SavedData} entries from {@code level}'s data storage cache into this store (preserving
     * any unopened entries from previous loads) and returns the serialized ZSTD bytes. Must run on the main thread.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public byte[] captureFromLevel(ServerLevel level) {
        return captureFromLevel(level, true);
    }

    public byte[] captureFromLevel(ServerLevel level, boolean compressOuter) {
        try {
            Object storage = getDataStorage(level);
            if (storage != null) {
                Field cacheField = storage.getClass().getField("cache");
                Map<SavedDataType<?>, Optional<SavedData>> cache = (Map<SavedDataType<?>, Optional<SavedData>>) cacheField.get(storage);
                RegistryOps<Tag> registryOps = level.registryAccess().createSerializationContext(NbtOps.INSTANCE);

                for (Map.Entry<SavedDataType<?>, Optional<SavedData>> entry : cache.entrySet()) {
                    Optional<SavedData> opt = entry.getValue();
                    if (opt == null || opt.isEmpty()) continue;
                    SavedDataType type = entry.getKey();
                    SavedData data = opt.get();
                    String key = canonicalKey(type);
                    if (key == null || IGNORED_IDS.contains(key)) continue;

                    // Encode only if dirty OR not yet present in our store
                    if (!data.isDirty() && entries.containsKey(key)) continue;
                    try {
                        Codec codec = type.codec();
                        Tag encoded = (Tag) codec.encodeStart(registryOps, data).getOrThrow();
                        CompoundTag root = new CompoundTag();
                        root.put("data", encoded);
                        NbtUtils.addCurrentDataVersion(root);
                        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
                        NbtIo.writeCompressed(root, baos);
                        entries.put(key, baos.toByteArray());
                        data.setDirty(false);
                    } catch (Throwable e) {
                        LOGGER.debug("Skipping non-serializable SavedData {}: {}", key, e.getMessage());
                    }
                }
            }
        } catch (Throwable e) {
            LOGGER.warn("Failed to capture survival sidecar data for level {}", level.dimension(), e);
        }
        return serialize(compressOuter);
    }

    /** Deletes any temporary unpacked {@code .dat} files created on load (called on world unload) */
    public void cleanupTempFiles() {
        Path folder = this.unpackedDataFolder;
        this.unpackedDataFolder = null;
        if (folder == null || !Files.exists(folder)) return;
        try (Stream<Path> paths = Files.walk(folder)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException _) {
                }
            });
        } catch (IOException _) {
        }
    }

    private static @Nullable Object getDataStorage(ServerLevel level) {
        try {
            Method m = ServerLevel.class.getMethod("getDataStorage");
            return m.invoke(level);
        } catch (Throwable e) {
            return null;
        }
    }

    private static @Nullable Path getDataFolder(Object storage) {
        Class<?> cls = storage.getClass();
        while (cls != null && cls != Object.class) {
            try {
                Field f = cls.getDeclaredField("dataFolder");
                f.setAccessible(true);
                return (Path) f.get(storage);
            } catch (NoSuchFieldException _) {
                cls = cls.getSuperclass();
            } catch (Throwable e) {
                return null;
            }
        }
        return null;
    }

    private static boolean storageUsesIdentifiers(Object storage) {
        Class<?> cls = storage.getClass();
        while (cls != null && cls != Object.class) {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals("getDataFile") && m.getParameterCount() == 1) {
                    return !m.getParameterTypes()[0].equals(String.class);
                }
            }
            cls = cls.getSuperclass();
        }
        return true;
    }

    private static @Nullable String canonicalKey(SavedDataType<?> type) {
        try {
            Object id = type.getClass().getMethod("id").invoke(type);
            if (id == null) return null;
            String s = id.toString();
            return s.indexOf(':') >= 0 ? s : "minecraft:" + s;
        } catch (Throwable e) {
            return null;
        }
    }

    private static @Nullable Path resolveTargetPath(Path dataFolder, String canonicalKey, boolean usesIdentifiers) {
        int colon = canonicalKey.indexOf(':');
        String ns = colon >= 0 ? canonicalKey.substring(0, colon) : "minecraft";
        String path = colon >= 0 ? canonicalKey.substring(colon + 1) : canonicalKey;
        if (path.contains("..") || ns.contains("..")) return null;
        if (usesIdentifiers) {
            return dataFolder.resolve(ns).resolve(path + ".dat");
        }
        return dataFolder.resolve(path + ".dat");
    }

    private static byte[] compressZstd(byte[] raw) {
        try (Arena arena = Arena.ofConfined(); var ctx = Zstd.zstd().createCompressionContext()) {
            ctx.parameter(dev.hallock.zstd.ZstdCompressionParameter.COMPRESSION_LEVEL, 7);
            ctx.parameter(dev.hallock.zstd.ZstdCompressionParameter.CHECKSUM_FLAG, 1);
            MemorySegment in = arena.allocate(Math.max(1, raw.length)).asSlice(0, raw.length);
            in.copyFrom(MemorySegment.ofArray(raw));
            long bound = Zstd.zstd().compressBound(raw.length);
            MemorySegment out = arena.allocate(Math.max(1, bound));
            long written = ctx.compress(out, bound, in, raw.length);
            return out.asSlice(0, written).toArray(ValueLayout.JAVA_BYTE);
        }
    }

    private static byte[] decompressZstd(byte[] compressed) throws IOException {
        try (Arena arena = Arena.ofConfined(); var ctx = Zstd.zstd().createDecompressionContext()) {
            MemorySegment in = arena.allocate(Math.max(1, compressed.length)).asSlice(0, compressed.length);
            in.copyFrom(MemorySegment.ofArray(compressed));
            long rawSize = Zstd.zstd().frameContentSize(in, compressed.length);
            if (rawSize < 0 || rawSize > (64L << 20)) throw new IOException("Invalid sidecar frame size " + rawSize);
            MemorySegment out = arena.allocate(Math.max(1, rawSize));
            long actual = ctx.decompress(out, rawSize, in, compressed.length);
            return out.asSlice(0, actual).toArray(ValueLayout.JAVA_BYTE);
        }
    }
}
