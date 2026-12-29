package dev.emortal.tnt.core.world;

import ca.spottedleaf.dataconverter.minecraft.MCDataConverter;
import ca.spottedleaf.dataconverter.minecraft.datatypes.MCTypeRegistry;
import ca.spottedleaf.moonrise.common.PlatformHooks;
import com.mojang.datafixers.DSL;
import com.mojang.datafixers.DataFixer;
import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.fixes.References;

import java.util.Map;
import java.util.TreeMap;

/** Upgrades the contents of worlds saved on an older Minecraft version. Uses Minecraft's own data fixers by default */
public interface TntDataConverter {
    TntDataConverter DEFAULT = new TntDataConverter() {
    };

    /** Block states have "id" and "properties" since this version, and "Name" and "Properties" before it */
    int BLOCK_STATE_NAMES_VERSION = 5006;

    static int currentDataVersion() {
        return SharedConstants.getCurrentVersion().dataVersion().version();
    }

    /** @param blockState for example minecraft:oak_stairs[facing=north,half=top] */
    default String convertBlockState(String blockState, int fromVersion, int toVersion) {
        boolean oldNames = fromVersion < BLOCK_STATE_NAMES_VERSION;
        CompoundTag tag = new CompoundTag();
        int bracket = blockState.indexOf('[');
        tag.putString(oldNames ? "Name" : "id", bracket < 0 ? blockState : blockState.substring(0, bracket));
        if (bracket >= 0) {
            CompoundTag properties = new CompoundTag();
            for (String property : blockState.substring(bracket + 1).replace("]", "").split(",")) {
                int equals = property.indexOf('=');
                if (equals > 0) properties.putString(property.substring(0, equals), property.substring(equals + 1));
            }
            tag.put(oldNames ? "Properties" : "properties", properties);
        }
        Tag result = update(References.BLOCK_STATE, tag, fromVersion, toVersion);
        // Since 26.3 a block with its default properties can be just the name
        if (!(result instanceof CompoundTag converted)) return result.asString().orElse(blockState);
        String name = converted.getStringOr("id", converted.getStringOr("Name", blockState));
        CompoundTag properties = converted.getCompoundOrEmpty(converted.contains("properties") ? "properties" : "Properties");
        if (properties.isEmpty()) return name;
        Map<String, String> sorted = new TreeMap<>();
        for (String key : properties.keySet()) sorted.put(key, properties.getStringOr(key, ""));
        StringBuilder builder = new StringBuilder(name);
        char separator = '[';
        for (Map.Entry<String, String> property : sorted.entrySet()) {
            builder.append(separator).append(property.getKey()).append('=').append(property.getValue());
            separator = ',';
        }
        return builder.append(']').toString();
    }

    /** @param block for example minecraft:oak_stairs */
    default String convertBlock(String block, int fromVersion, int toVersion) {
        String state = convertBlockState(block, fromVersion, toVersion);
        int bracket = state.indexOf('[');
        return bracket < 0 ? state : state.substring(0, bracket);
    }

    default String convertBiome(String biome, int fromVersion, int toVersion) {
        return update(References.BIOME, StringTag.valueOf(biome), fromVersion, toVersion).asString().orElse(biome);
    }

    /** @param data without its position */
    default BlockEntityData convertBlockEntity(BlockEntityData data, int fromVersion, int toVersion) {
        CompoundTag tag = data.data() == null ? new CompoundTag() : data.data();
        tag.putString("id", data.id());
        CompoundTag converted = MCDataConverter.convertTag(MCTypeRegistry.TILE_ENTITY, tag, fromVersion, toVersion);
        String id = converted.getStringOr("id", data.id());
        converted.remove("id");
        return new BlockEntityData(data.x(), data.y(), data.z(), id, converted.isEmpty() ? null : converted);
    }

    default CompoundTag convertEntity(CompoundTag entity, int fromVersion, int toVersion) {
        return PlatformHooks.get().convertNBT(References.ENTITY, MinecraftServer.getServer().getFixerUpper(), entity, fromVersion, toVersion);
    }

    /** For types Paper's own, faster converter doesn't offer in the same way on every version */
    private static Tag update(DSL.TypeReference type, Tag tag, int fromVersion, int toVersion) {
        DataFixer fixer = MinecraftServer.getServer().getFixerUpper();
        return fixer.update(type, new Dynamic<>(NbtOps.INSTANCE, tag), fromVersion, toVersion).getValue();
    }
}
