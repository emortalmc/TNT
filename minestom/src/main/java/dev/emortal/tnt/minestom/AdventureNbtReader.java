package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.ByteReader;
import dev.emortal.tnt.core.format.CorruptWorldException;
import dev.emortal.tnt.core.format.NbtShape;
import dev.emortal.tnt.core.format.StreamType;
import net.kyori.adventure.nbt.*;

import java.util.ArrayList;
import java.util.List;

import static dev.emortal.tnt.core.format.StreamType.*;

/** Reads TNT v2 columnar NBT directly into Adventure {@link CompoundBinaryTag} instances. */
final class AdventureNbtReader {
    private static final int MAX_DEPTH = 512;
    private static final int MAX_TAGS = 4_000_000;

    private static final int TAG_END = 0;
    private static final int TAG_BYTE = 1;
    private static final int TAG_SHORT = 2;
    private static final int TAG_INT = 3;
    private static final int TAG_LONG = 4;
    private static final int TAG_FLOAT = 5;
    private static final int TAG_DOUBLE = 6;
    private static final int TAG_BYTE_ARRAY = 7;
    private static final int TAG_STRING = 8;
    private static final int TAG_LIST = 9;
    private static final int TAG_COMPOUND = 10;
    private static final int TAG_INT_ARRAY = 11;
    private static final int TAG_LONG_ARRAY = 12;

    private final NbtShape[] shapes;
    private final String[] strings;
    private final ByteReader[] streams;
    private int tagsRead;

    AdventureNbtReader(NbtShape[] shapes, String[] strings, ByteReader[] streams) {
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

    CompoundBinaryTag readCompound() {
        return readCompound(0);
    }

    private CompoundBinaryTag readCompound(int depth) {
        if (depth > MAX_DEPTH) throw new CorruptWorldException("NBT is nested too deep");
        if (++tagsRead > MAX_TAGS) throw new CorruptWorldException("NBT has too many tags");
        int id = stream(NBT_SHAPES).readVarInt();
        if (id < 0 || id >= shapes.length) throw new CorruptWorldException("Invalid NBT shape " + id);
        NbtShape shape = shapes[id];
        byte[] types = shape.types();
        String[] names = shape.names();
        if (types.length == 0) return CompoundBinaryTag.empty();
        CompoundBinaryTag.Builder builder = CompoundBinaryTag.builder(types.length);
        for (int i = 0; i < types.length; i++) {
            builder.put(names[i], readValue(types[i] & 0xFF, depth));
        }
        return builder.build();
    }

    private BinaryTag readValue(int type, int depth) {
        if (++tagsRead > MAX_TAGS) throw new CorruptWorldException("NBT has too many tags");
        return switch (type) {
            case TAG_BYTE -> ByteBinaryTag.byteBinaryTag(stream(NBT_BYTES).readByte());
            case TAG_SHORT -> ShortBinaryTag.shortBinaryTag(stream(NBT_SHORTS).readShort());
            case TAG_INT -> IntBinaryTag.intBinaryTag(stream(NBT_INTS).readSignedVarInt());
            case TAG_LONG -> LongBinaryTag.longBinaryTag(stream(NBT_LONGS).readLong());
            case TAG_FLOAT -> FloatBinaryTag.floatBinaryTag(Float.intBitsToFloat(stream(NBT_FLOATS).readInt()));
            case TAG_DOUBLE -> DoubleBinaryTag.doubleBinaryTag(Double.longBitsToDouble(stream(NBT_DOUBLES).readLong()));
            case TAG_STRING -> StringBinaryTag.stringBinaryTag(string(stream(NBT_STRINGS).readVarInt()));
            case TAG_COMPOUND -> readCompound(depth + 1);
            case TAG_BYTE_ARRAY -> ByteArrayBinaryTag.byteArrayBinaryTag(stream(NBT_ARRAYS).readBytes(arrayLength(1)));
            case TAG_INT_ARRAY -> {
                int[] ints = new int[arrayLength(4)];
                ByteReader arrays = stream(NBT_ARRAYS);
                for (int i = 0; i < ints.length; i++) ints[i] = arrays.readInt();
                yield IntArrayBinaryTag.intArrayBinaryTag(ints);
            }
            case TAG_LONG_ARRAY -> {
                long[] longs = new long[arrayLength(8)];
                ByteReader arrays = stream(NBT_ARRAYS);
                for (int i = 0; i < longs.length; i++) longs[i] = arrays.readLong();
                yield LongArrayBinaryTag.longArrayBinaryTag(longs);
            }
            case TAG_LIST -> {
                if (depth > MAX_DEPTH) throw new CorruptWorldException("NBT is nested too deep");
                ByteReader lengths = stream(NBT_LENGTHS);
                int elementType = lengths.readByte() & 0xFF;
                int size = lengths.readVarInt();
                if (size < 0 || (elementType == TAG_END && size != 0)) {
                    throw new CorruptWorldException("Invalid NBT list");
                }
                if (size == 0) yield ListBinaryTag.empty();
                if (elementType == AdventureNbtWriter.MIXED_LIST) {
                    ListBinaryTag.Builder<BinaryTag> b = ListBinaryTag.heterogeneousListBinaryTag(Math.min(size, 64));
                    for (int i = 0; i < size; i++) {
                        b.add(readValue(lengths.readByte() & 0xFF, depth + 1));
                    }
                    yield b.build();
                }
                List<BinaryTag> elements = new ArrayList<>(Math.min(size, 64));
                for (int i = 0; i < size; i++) {
                    elements.add(readValue(elementType, depth + 1));
                }
                yield ListBinaryTag.listBinaryTag(tagType(elementType), elements);
            }
            default -> throw new CorruptWorldException("Invalid NBT type " + type);
        };
    }

    private static BinaryTagType<? extends BinaryTag> tagType(int id) {
        return switch (id) {
            case TAG_END -> BinaryTagTypes.END;
            case TAG_BYTE -> BinaryTagTypes.BYTE;
            case TAG_SHORT -> BinaryTagTypes.SHORT;
            case TAG_INT -> BinaryTagTypes.INT;
            case TAG_LONG -> BinaryTagTypes.LONG;
            case TAG_FLOAT -> BinaryTagTypes.FLOAT;
            case TAG_DOUBLE -> BinaryTagTypes.DOUBLE;
            case TAG_BYTE_ARRAY -> BinaryTagTypes.BYTE_ARRAY;
            case TAG_STRING -> BinaryTagTypes.STRING;
            case TAG_LIST -> BinaryTagTypes.LIST;
            case TAG_COMPOUND -> BinaryTagTypes.COMPOUND;
            case TAG_INT_ARRAY -> BinaryTagTypes.INT_ARRAY;
            case TAG_LONG_ARRAY -> BinaryTagTypes.LONG_ARRAY;
            default -> throw new CorruptWorldException("Invalid NBT type " + id);
        };
    }

    private int arrayLength(int elementSize) {
        int length = stream(NBT_LENGTHS).readVarInt();
        if (length < 0 || (long) length * elementSize > stream(NBT_ARRAYS).remaining()) {
            throw new CorruptWorldException("Invalid NBT array length " + length);
        }
        return length;
    }
}
