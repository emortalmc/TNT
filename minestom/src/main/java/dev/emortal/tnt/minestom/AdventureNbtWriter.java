package dev.emortal.tnt.minestom;

import dev.emortal.tnt.core.format.ByteWriter;
import dev.emortal.tnt.core.format.NbtShape;
import dev.emortal.tnt.core.format.NbtTables;
import dev.emortal.tnt.core.format.StreamType;
import net.kyori.adventure.nbt.*;

import java.util.Arrays;
import java.util.Objects;
import java.util.Set;

import static dev.emortal.tnt.core.format.StreamType.*;

/** Writes Adventure {@link CompoundBinaryTag} directly into TNT v2 columnar NBT streams. */
final class AdventureNbtWriter {
    static final int MIXED_LIST = 0xFF;

    private final NbtTables tables;
    private final ByteWriter[] streams;

    AdventureNbtWriter(NbtTables tables, ByteWriter[] streams) {
        this.tables = tables;
        this.streams = streams;
    }

    private ByteWriter stream(StreamType type) {
        return streams[type.ordinal()];
    }

    void writeCompound(CompoundBinaryTag compound) {
        Set<String> keys = compound.keySet();
        String[] names = keys.toArray(new String[0]);
        Arrays.sort(names);
        byte[] types = new byte[names.length];
        BinaryTag[] values = new BinaryTag[names.length];
        for (int i = 0; i < names.length; i++) {
            BinaryTag tag = Objects.requireNonNull(compound.get(names[i]));
            values[i] = tag;
            types[i] = tag.type().id();
        }
        stream(NBT_SHAPES).writeVarInt(tables.shape(new NbtShape(types, names)));
        for (BinaryTag value : values) writeValue(value);
    }

    private void writeValue(BinaryTag tag) {
        switch (tag) {
            case ByteBinaryTag value -> stream(NBT_BYTES).writeByte(value.value());
            case ShortBinaryTag value -> stream(NBT_SHORTS).writeShort(value.value());
            case IntBinaryTag value -> stream(NBT_INTS).writeSignedVarInt(value.value());
            case LongBinaryTag value -> stream(NBT_LONGS).writeLong(value.value());
            case FloatBinaryTag value -> stream(NBT_FLOATS).writeInt(Float.floatToRawIntBits(value.value()));
            case DoubleBinaryTag value -> stream(NBT_DOUBLES).writeLong(Double.doubleToRawLongBits(value.value()));
            case StringBinaryTag value -> stream(NBT_STRINGS).writeVarInt(tables.string(value.value()));
            case CompoundBinaryTag value -> writeCompound(value);
            case ByteArrayBinaryTag value -> {
                byte[] bytes = value.value();
                stream(NBT_LENGTHS).writeVarInt(bytes.length);
                stream(NBT_ARRAYS).writeBytes(bytes);
            }
            case IntArrayBinaryTag value -> {
                int[] ints = value.value();
                stream(NBT_LENGTHS).writeVarInt(ints.length);
                ByteWriter arrays = stream(NBT_ARRAYS);
                for (int element : ints) arrays.writeInt(element);
            }
            case LongArrayBinaryTag value -> {
                long[] longs = value.value();
                stream(NBT_LENGTHS).writeVarInt(longs.length);
                ByteWriter arrays = stream(NBT_ARRAYS);
                for (long element : longs) arrays.writeLong(element);
            }
            case ListBinaryTag list -> {
                int size = list.size();
                int type;
                if (size == 0) {
                    type = 0; // TAG_END
                } else {
                    type = list.get(0).type().id() & 0xFF;
                    for (int i = 1; i < size; i++) {
                        if ((list.get(i).type().id() & 0xFF) != type) {
                            type = MIXED_LIST;
                            break;
                        }
                    }
                }
                stream(NBT_LENGTHS).writeByte(type);
                stream(NBT_LENGTHS).writeVarInt(size);
                for (int i = 0; i < size; i++) {
                    BinaryTag element = list.get(i);
                    if (type == MIXED_LIST) stream(NBT_LENGTHS).writeByte(element.type().id());
                    writeValue(element);
                }
            }
            default -> throw new IllegalArgumentException("Unexpected NBT tag " + tag.getClass());
        }
    }
}
