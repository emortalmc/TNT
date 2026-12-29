package dev.emortal.tnt.core.format;

import net.minecraft.nbt.*;

import static dev.emortal.tnt.core.format.StreamType.*;

final class NbtReader {
    private static final int MAX_DEPTH = 512;
    private static final int MAX_TAGS = 4_000_000;
    private static final java.lang.invoke.MethodHandle COMPOUND_MAP_CTOR = findCompoundMapCtor();

    private static java.lang.invoke.MethodHandle findCompoundMapCtor() {
        try {
            return java.lang.invoke.MethodHandles.privateLookupIn(CompoundTag.class, java.lang.invoke.MethodHandles.lookup())
                    .findConstructor(CompoundTag.class, java.lang.invoke.MethodType.methodType(void.class, java.util.Map.class));
        } catch (Throwable _) {
            return null;
        }
    }

    private final NbtShape[] shapes;
    private final String[] strings;
    private final ByteReader[] streams;
    private int tagsRead;

    NbtReader(NbtShape[] shapes, String[] strings, ByteReader[] streams) {
        this.shapes = shapes;
        this.strings = strings;
        this.streams = streams;
    }

    private ByteReader stream(StreamType type) {
        return streams[type.ordinal()];
    }

    String string(int id) {
        if (id < 0 || id >= strings.length) throw new CorruptWorldException("Invalid string " + id);
        return strings[id];
    }

    CompoundTag readCompound() {
        return readCompound(0);
    }

    private CompoundTag readCompound(int depth) {
        if (depth > MAX_DEPTH) throw new CorruptWorldException("NBT is nested too deep");
        if (++tagsRead > MAX_TAGS) throw new CorruptWorldException("NBT has too many tags");
        int id = stream(NBT_SHAPES).readVarInt();
        if (id < 0 || id >= shapes.length) throw new CorruptWorldException("Invalid NBT shape " + id);
        NbtShape shape = shapes[id];
        byte[] types = shape.types();
        String[] names = shape.names();
        CompoundTag compound = newCompound(types.length);
        for (int i = 0; i < types.length; i++) compound.put(names[i], readValue(types[i], depth));
        return compound;
    }

    private static CompoundTag newCompound(int expectedSize) {
        if (COMPOUND_MAP_CTOR != null) {
            try {
                java.util.Map<String, Tag> map = java.util.HashMap.newHashMap(expectedSize);
                return (CompoundTag) COMPOUND_MAP_CTOR.invokeExact(map);
            } catch (Throwable _) {
            }
        }
        return new CompoundTag();
    }

    private Tag readValue(int type, int depth) {
        if (++tagsRead > MAX_TAGS) throw new CorruptWorldException("NBT has too many tags");
        return switch (type) {
            case Tag.TAG_BYTE -> ByteTag.valueOf(stream(NBT_BYTES).readByte());
            case Tag.TAG_SHORT -> ShortTag.valueOf(stream(NBT_SHORTS).readShort());
            case Tag.TAG_INT -> IntTag.valueOf(stream(NBT_INTS).readSignedVarInt());
            case Tag.TAG_LONG -> LongTag.valueOf(stream(NBT_LONGS).readLong());
            case Tag.TAG_FLOAT -> FloatTag.valueOf(Float.intBitsToFloat(stream(NBT_FLOATS).readInt()));
            case Tag.TAG_DOUBLE -> DoubleTag.valueOf(Double.longBitsToDouble(stream(NBT_DOUBLES).readLong()));
            case Tag.TAG_STRING -> StringTag.valueOf(string(stream(NBT_STRINGS).readVarInt()));
            case Tag.TAG_COMPOUND -> readCompound(depth + 1);
            case Tag.TAG_BYTE_ARRAY -> new ByteArrayTag(stream(NBT_ARRAYS).readBytes(arrayLength(1)));
            case Tag.TAG_INT_ARRAY -> {
                int[] ints = new int[arrayLength(4)];
                for (int i = 0; i < ints.length; i++) ints[i] = stream(NBT_ARRAYS).readInt();
                yield new IntArrayTag(ints);
            }
            case Tag.TAG_LONG_ARRAY -> {
                long[] longs = new long[arrayLength(8)];
                for (int i = 0; i < longs.length; i++) longs[i] = stream(NBT_ARRAYS).readLong();
                yield new LongArrayTag(longs);
            }
            case Tag.TAG_LIST -> {
                if (depth > MAX_DEPTH) throw new CorruptWorldException("NBT is nested too deep");
                ByteReader lengths = stream(NBT_LENGTHS);
                int elementType = lengths.readByte() & 0xFF;
                int size = lengths.readVarInt();
                if (size < 0 || elementType == Tag.TAG_END && size != 0) throw new CorruptWorldException("Invalid NBT list");
                ListTag list = new ListTag(); // not sized up front, the size may be corrupt
                for (int i = 0; i < size; i++) {
                    list.add(readValue(elementType == NbtWriter.MIXED_LIST ? lengths.readByte() : elementType, depth + 1));
                }
                yield list;
            }
            default -> throw new CorruptWorldException("Invalid NBT type " + type);
        };
    }

    private int arrayLength(int elementSize) {
        int length = stream(NBT_LENGTHS).readVarInt();
        if (length < 0 || (long) length * elementSize > stream(NBT_ARRAYS).remaining()) throw new CorruptWorldException("Invalid NBT array length " + length);
        return length;
    }
}
