package dev.emortal.tnt.core;

import dev.emortal.tnt.core.userdata.EntitySerializer;
import org.jetbrains.annotations.Nullable;

/** Holds the implementations for the running server, set once when the plugin enables */
public final class NmsCompats {
    private static volatile @Nullable NmsCompat instance;
    private static volatile @Nullable EntitySerializer entitySerializer;

    private NmsCompats() {
    }

    public static void install(NmsCompat nmsCompat, EntitySerializer serializer) {
        instance = nmsCompat;
        entitySerializer = serializer;
    }

    public static NmsCompat get() {
        NmsCompat nmsCompat = instance;
        if (nmsCompat == null) throw new IllegalStateException("The TNT plugin isn't enabled");
        return nmsCompat;
    }

    public static EntitySerializer entities() {
        EntitySerializer serializer = entitySerializer;
        if (serializer == null) throw new IllegalStateException("The TNT plugin isn't enabled");
        return serializer;
    }
}
