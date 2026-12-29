package dev.emortal.tnt;

import io.papermc.paper.persistence.PersistentDataContainerView;
import dev.emortal.tnt.commands.WandCommand;
import dev.emortal.tnt.core.config.Config;
import dev.emortal.tnt.core.generator.TntGenerator;
import dev.emortal.tnt.schematic.Schematic;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

@SuppressWarnings("unused")
public class TntListener implements Listener {

    @EventHandler(ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent event) { // coral death
        TntGenerator generator = TntGenerator.fromWorld(event.getBlock().getWorld());
        if (generator == null) return;
        Config config = generator.getConfig();
        Object enabled = config.gamerules().get("blockFade");
        if (!(enabled instanceof Boolean enabledBool)) return;
        event.setCancelled(!enabledBool);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockFromTo(BlockFromToEvent event) { // liquid flow / dragon egg
        TntGenerator generator = TntGenerator.fromWorld(event.getBlock().getWorld());
        if (generator == null) return;
        Config config = generator.getConfig();
        Object enabled = config.gamerules().getOrDefault("liquidPhysics", true);
        if (!(enabled instanceof Boolean enabledBool)) return;
        event.setCancelled(!enabledBool);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockPhysics(BlockPhysicsEvent event) { // block placement rules
        TntGenerator generator = TntGenerator.fromWorld(event.getBlock().getWorld());
        if (generator == null) return;
        Config config = generator.getConfig();
        Object enabled = config.gamerules().getOrDefault("blockPhysics", true);
        if (!(enabled instanceof Boolean enabledBool)) return;
        event.setCancelled(!enabledBool);
    }

    @EventHandler(ignoreCancelled = true)
    public void onChangeBlock(EntityChangeBlockEvent event) { // gravity blocks
        if (!event.getBlock().getType().hasGravity()) return;

        TntGenerator generator = TntGenerator.fromWorld(event.getBlock().getWorld());
        if (generator == null) return;
        Config config = generator.getConfig();
        Object enabled = config.gamerules().getOrDefault("blockGravity", true);
        if (!(enabled instanceof Boolean enabledBool)) return;
        event.setCancelled(!enabledBool);
    }

    @EventHandler(ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        Tnt.stopAutoSaveTask(event.getWorld().getKey());
        TntGenerator generator = TntGenerator.fromWorld(event.getWorld());
        if (generator != null) generator.close();
    }

    // Paper doesn't fire chunk unload events when a world unloads. Fire them so plugins can clean up and the world can be garbage collected
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void fireChunkUnloadEvents(WorldUnloadEvent event) {
        if (TntGenerator.fromWorld(event.getWorld()) == null) return;

        ServerLevel level = ((CraftWorld) event.getWorld()).getHandle();
        for (LevelChunk chunk : level.moonrise$getLoadedChunks().copy()) {
            // includes ordinary chunks outside the inserted area (loaded by a player or a ticket), Paper doesn't fire the events for those either
            chunk.unloadCallback();
            // unloadCallback sets mustNotSave from the event's isSaveChunk (true by default), a tnt level must never write its chunks
            chunk.mustNotSave = true;
        }
    }


    // PROACTIVE LAZY CHUNK PREFETCH (bypasses ProtoChunk + Starlight on lazy worlds without a Paper fork)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!event.hasChangedBlock()) return;
        int fromCx = event.getFrom().getBlockX() >> 4;
        int fromCz = event.getFrom().getBlockZ() >> 4;
        int toCx = event.getTo().getBlockX() >> 4;
        int toCz = event.getTo().getBlockZ() >> 4;
        if (fromCx == toCx && fromCz == toCz) return;
        TntGenerator generator = TntGenerator.fromWorld(event.getTo().getWorld());
        if (generator != null) generator.prefetchAround(toCx, toCz);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (event.getTo() == null || event.getTo().getWorld() == null) return;
        TntGenerator generator = TntGenerator.fromWorld(event.getTo().getWorld());
        if (generator != null) generator.prefetchAround(event.getTo().getBlockX() >> 4, event.getTo().getBlockZ() >> 4);
    }

    // WAND
    @EventHandler(ignoreCancelled = true)
    public void onChangeWorld(PlayerChangedWorldEvent event) {
        // clear wand properties
        PersistentDataContainer data = event.getPlayer().getPersistentDataContainer();
        data.remove(Schematic.POS_1_KEY);
        data.remove(Schematic.POS_2_KEY);
        TntGenerator generator = TntGenerator.fromWorld(event.getPlayer().getWorld());
        if (generator != null) {
            var loc = event.getPlayer().getLocation();
            generator.prefetchAround(loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        }
    }
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        // clear wand properties
        PersistentDataContainer data = event.getPlayer().getPersistentDataContainer();
        data.remove(Schematic.POS_1_KEY);
        data.remove(Schematic.POS_2_KEY);
        TntGenerator generator = TntGenerator.fromWorld(event.getPlayer().getWorld());
        if (generator != null) {
            var loc = event.getPlayer().getLocation();
            generator.prefetchAround(loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        }
    }
    @EventHandler
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (!player.hasPermission("tnt.wand")) return;
        ItemStack item = player.getInventory().getItemInMainHand();
        PersistentDataContainerView itemData = item.getPersistentDataContainer();
        if (!itemData.has(WandCommand.ITEM_STACK_KEY)) return;

        PersistentDataContainer data = player.getPersistentDataContainer();

        Vector blockPos = event.getBlock().getLocation().toVector();
        int[] array = new int[] { blockPos.getBlockX(), blockPos.getBlockY(), blockPos.getBlockZ() };
        data.set(Schematic.POS_1_KEY, PersistentDataType.INTEGER_ARRAY, array);

        event.setCancelled(true);
        String formattedPos = String.format("%s, %s, %s", blockPos.getBlockX(), blockPos.getBlockY(), blockPos.getBlockZ());
        player.sendMessage(Component.text("Set first corner position to " + formattedPos, NamedTextColor.AQUA));
    }
    @EventHandler
    public void onBlockBreak(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player player = event.getPlayer();
        if (!player.hasPermission("tnt.wand")) return;
        ItemStack item = player.getInventory().getItemInMainHand();
        PersistentDataContainerView itemData = item.getPersistentDataContainer();
        if (!itemData.has(WandCommand.ITEM_STACK_KEY)) return;

        PersistentDataContainer data = player.getPersistentDataContainer();

        Vector blockPos = event.getClickedBlock().getLocation().toVector();
        int[] array = new int[] { blockPos.getBlockX(), blockPos.getBlockY(), blockPos.getBlockZ() };
        data.set(Schematic.POS_2_KEY, PersistentDataType.INTEGER_ARRAY, array);

        event.setCancelled(true);
        String formattedPos = String.format("%s, %s, %s", blockPos.getBlockX(), blockPos.getBlockY(), blockPos.getBlockZ());
        player.sendMessage(Component.text("Set second corner position to " + formattedPos, NamedTextColor.AQUA));
    }

}
