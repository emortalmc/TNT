package dev.emortal.tnt.util;

import dev.emortal.tnt.core.world.TntWorldAccess;
import org.bukkit.plugin.Plugin;

public class NoopWorldAccess implements TntWorldAccess {
    private final Plugin plugin;
    public NoopWorldAccess(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public Plugin getPlugin() {
        return plugin;
    }
}
