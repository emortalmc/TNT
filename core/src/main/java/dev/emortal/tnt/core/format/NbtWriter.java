package dev.emortal.tnt.core.format;

import net.minecraft.nbt.*;

import java.util.Objects;
import java.util.Set;

import static dev.emortal.tnt.core.format.StreamType.*;

/** Splits NBT into its shapes and one stream per type of value */
final class NbtWriter {
    static final int MIXED_LIST = 0xFF;

    private final NbtTables tables;
    private final ByteWriter[] streams;

    NbtWriter(NbtTables tables, ByteWriter[] streams) {
        this.tables = tables;
        this.streams = streams;
    }

    private ByteWriter stream(StreamType type) {
        return streams[type.ordinal()];
    }

    void writeCompound(CompoundTag compound) {
        Set<String> keys = compound.keySet();
        String[] names = keys.toArray(new String[0]);
        // The order of a compound's map depends on its history, sort so equal compounds share a shape
        java.util.Arrays.sort(names);
        byte[] types = new byte[names.length];
        Tag[] values = new Tag[names.length];
        for (int i = 0; i < names.length; i++) {
            values[i] = Objects.requireNonNull(compound.get(names[i]));
            types[i] = values[i].getId();
        }
        stream(NBT_SHAPES).writeVarInt(tables.shape(new NbtShape(types, names)));
        for (Tag value : values) writeValue(value);
    }

    private void writeValue(Tag tag) {
        switch (tag) {
            case ByteTag value -> stream(NBT_BYTES).writeByte(value.byteValue());
            case ShortTag value -> stream(NBT_SHORTS).writeShort(value.shortValue());
            case IntTag value -> stream(NBT_INTS).writeSignedVarInt(value.intValue());
            case LongTag value -> stream(NBT_LONGS).writeLong(value.longValue());
            case FloatTag value -> stream(NBT_FLOATS).writeInt(Float.floatToRawIntBits(value.floatValue()));
            case DoubleTag value -> stream(NBT_DOUBLES).writeLong(Double.doubleToRawLongBits(value.doubleValue()));
            case StringTag value -> stream(NBT_STRINGS).writeVarInt(tables.string(value.asString().orElseThrow()));
            case CompoundTag value -> writeCompound(value);
            case ByteArrayTag value -> {
                byte[] bytes = value.getAsByteArray();
                stream(NBT_LENGTHS).writeVarInt(bytes.length);
                stream(NBT_ARRAYS).writeBytes(bytes);
            }
            case IntArrayTag value -> {
                int[] ints = value.getAsIntArray();
                stream(NBT_LENGTHS).writeVarInt(ints.length);
                for (int element : ints) stream(NBT_ARRAYS).writeInt(element);
            }
            case LongArrayTag value -> {
                long[] longs = value.getAsLongArray();
                stream(NBT_LENGTHS).writeVarInt(longs.length);
                for (long element : longs) stream(NBT_ARRAYS).writeLong(element);
            }
            case ListTag list -> {
                int type = list.isEmpty() ? Tag.TAG_END : list.get(0).getId();
                for (Tag element : list) {
                    if (element.getId() != type) {
                        type = MIXED_LIST;
                        break;
                    }
                }
                stream(NBT_LENGTHS).writeByte(type);
                stream(NBT_LENGTHS).writeVarInt(list.size());
                for (Tag element : list) {
                    if (type == MIXED_LIST) stream(NBT_LENGTHS).writeByte(element.getId());
                    writeValue(element);
                }
            }
            default -> throw new IllegalArgumentException("Unexpected tag " + tag.getClass());
        }
    }
}
