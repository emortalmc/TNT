package dev.emortal.tnt.core.userdata;

import org.jetbrains.annotations.Nullable;
import org.joml.Vector3i;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;

public class WorldUserData {
    private static final Logger LOGGER = LoggerFactory.getLogger(WorldUserData.class);

    private static final byte SCHEMATIC_CENTER_VERSION = 1;

    public static @Nullable Vector3i readSchematicOffset(byte[] userData) {
        if (userData.length == 0) return null;

        try {
            ByteBuffer buffer = ByteBuffer.wrap(userData);
            byte version = buffer.get();
            if (version != SCHEMATIC_CENTER_VERSION) return null;
            return new Vector3i(buffer.getInt(), buffer.getInt(), buffer.getInt());
        } catch (BufferUnderflowException e) {
            LOGGER.error("Error reading schematic offset", e);
            return null;
        }
    }

    public static byte[] writeSchematicOffset(Vector3i offset) {
        return ByteBuffer.allocate(1 + 3 * Integer.BYTES)
                .put(SCHEMATIC_CENTER_VERSION)
                .putInt(offset.x()).putInt(offset.y()).putInt(offset.z())
                .array();
    }
}
