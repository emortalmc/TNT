package dev.emortal.tnt.core.format;

import org.jetbrains.annotations.Nullable;

public enum CompressionType {
    NONE,
    ZSTD,
    ZSTD_DICT;

    private static final CompressionType[] VALUES = values();

    public static @Nullable CompressionType fromId(int id) {
        return id < 0 || id >= VALUES.length ? null : VALUES[id];
    }
}
