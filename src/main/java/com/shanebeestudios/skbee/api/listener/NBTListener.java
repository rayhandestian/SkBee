package com.shanebeestudios.skbee.api.listener;

import com.shanebeestudios.skbee.SkBee;
import com.shanebeestudios.skbee.config.Config;
import de.tr7zw.changeme.nbtapi.NBT;
import de.tr7zw.changeme.nbtapi.NBTCompound;
import de.tr7zw.changeme.nbtapi.NBTContainer;
import de.tr7zw.changeme.nbtapi.iface.ReadWriteNBT;
import de.tr7zw.changeme.nbtapi.iface.ReadableNBT;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.Bisected;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.plugin.PluginManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class NBTListener {

    private static final String BLOCKS_KEY = "blocks";

    private static final class ReadOnlySnapshot extends NBTContainer {
        private ReadOnlySnapshot(Object compound) {
            super(compound);
            setReadOnly(true);
        }
    }

    public NBTListener(SkBee plugin) {
        Config config = plugin.getPluginConfig();
        PluginManager pluginManager = Bukkit.getPluginManager();

        // Register listeners only if enabled in config

        // Note regarding event priority:
        // We use EventPriority.MONITOR, to make sure any event
        // called in Skript is handled before we touch it
        // This way a user can retrieve the nbt before it's deleted

        if (config.nbt_events_break_block) {
            // If a player breaks a block with NBT, remove the NBT
            pluginManager.registerEvents(new Listener() {
                @EventHandler(priority = EventPriority.MONITOR)
                private void onBlockBreak(BlockBreakEvent event) {
                    if (event.isCancelled()) return;
                    breakBlock(event.getBlock());
                }
            }, plugin);
        }

        if (config.nbt_events_entity_change_block) {
            pluginManager.registerEvents(new Listener() {
                // If an entity breaks a block with NBT, remove the NBT
                @EventHandler(priority = EventPriority.MONITOR)
                private void onEntityBreakBlock(EntityChangeBlockEvent event) {
                    if (event.isCancelled()) return;
                    switch (event.getEntity().getType()) {
                        // enderman = pickup blocks
                        // zombie = break doors
                        // silverfish = changes block when entering
                        // rabbit = breaks carrots
                        // ravager = tramples blocks
                        // wither = I dunno what they do
                        case ENDERMAN, ZOMBIE, SILVERFISH, RABBIT, RAVAGER, WITHER -> breakBlock(event.getBlock());
                    }
                }
            }, plugin);
        }

        if (config.nbt_events_block_explode) {
            pluginManager.registerEvents(new Listener() {
                // If a block explodes, remove NBT from the exploded blocks
                @EventHandler(priority = EventPriority.MONITOR)
                private void onExplode(BlockExplodeEvent event) {
                    if (event.isCancelled()) return;
                    breakBlocks(event.blockList());
                }
            }, plugin);
        }

        if (config.nbt_events_entity_explode) {
            pluginManager.registerEvents(new Listener() {
                // If an entity explodes, remove NBT from the exploded blocks
                @EventHandler(priority = EventPriority.MONITOR)
                private void onEntityExplode(EntityExplodeEvent event) {
                    if (event.isCancelled()) return;
                    breakBlocks(event.blockList());
                }
            }, plugin);
        }

        if (config.nbt_events_piston_extend) {
            pluginManager.registerEvents(new Listener() {
                // If a piston moves a block with NBT, we remove the NBT
                @EventHandler(priority = EventPriority.MONITOR)
                private void onPistonPush(BlockPistonExtendEvent event) {
                    if (event.isCancelled()) return;
                    Block piston = event.getBlock();
                    BlockState blockState = piston.getState();

                    if (event.isSticky()) return;
                    if (blockState instanceof TileState) return;
                    breakBlocks(event.getBlocks());
                }
            }, plugin);
        }
    }

    private void breakBlock(Block block) {
        breakBlocks(Collections.singletonList(block));
    }

    // Removes stored NBT for a batch of blocks (a piston push, an explosion, or a single break).
    //
    // Group blocks by chunk and inspect one shallow root snapshot per chunk before writing.
    // Read-only PDC lookups still rebuild the root map when resolving nested compounds.
    // The write pass only runs for matching keys or an empty blocks compound.
    private void breakBlocks(List<Block> blocks) {
        Map<Chunk, List<Block>> blocksByChunk = new HashMap<>();
        for (Block block : blocks) {
            // Minecraft will remove the NBT
            if (block.getState() instanceof TileState) continue;
            blocksByChunk.computeIfAbsent(block.getChunk(), chunk -> new ArrayList<>()).add(block);
        }
        blocksByChunk.forEach(this::breakChunkBlocks);
    }

    private void breakChunkBlocks(Chunk chunk, List<Block> blocks) {
        List<String> keysToRemove = NBT.readAndGetChunkPDC(chunk, nbt -> {
            // NBT API 2.16.0 exposes the PDC root through NBTCompound.getCompound().
            // Keep this snapshot local and only read it: nested tags share the live PDC data.
            ReadableNBT snapshot = new ReadOnlySnapshot(((NBTCompound) nbt).getCompound());
            if (!snapshot.hasTag(BLOCKS_KEY)) return null;
            ReadableNBT blocksContainer = snapshot.getCompound(BLOCKS_KEY);
            if (blocksContainer == null) return null;

            Set<String> storedKeys = blocksContainer.getKeys();
            // Nothing stored, but the empty container is still there. Fall through to the write
            // pass so it gets cleaned up, as it would have been before.
            if (storedKeys.isEmpty()) return Collections.emptyList();

            List<String> found = new ArrayList<>();
            for (Block block : blocks) {
                collectKey(storedKeys, found, block);

                // Process joined blocks (ie: doors)
                if (block.getBlockData() instanceof Bisected bisected) {
                    BlockFace face = bisected.getHalf() == Bisected.Half.BOTTOM ? BlockFace.UP : BlockFace.DOWN;
                    collectKey(storedKeys, found, block.getRelative(face));
                }
            }
            return found.isEmpty() ? null : found;
        });

        if (keysToRemove == null) return;

        NBT.modifyChunkPDC(chunk, nbt -> {
            if (!nbt.hasTag(BLOCKS_KEY)) return;
            ReadWriteNBT blocksContainer = nbt.getOrCreateCompound(BLOCKS_KEY);
            keysToRemove.forEach(blocksContainer::removeKey);
            if (blocksContainer.getKeys().isEmpty()) nbt.removeKey(BLOCKS_KEY);
        });
    }

    private void collectKey(Set<String> storedKeys, List<String> found, Block block) {
        String blockKey = String.format("%s_%s_%s", block.getX(), block.getY(), block.getZ());
        if (storedKeys.contains(blockKey)) found.add(blockKey);
    }

}
