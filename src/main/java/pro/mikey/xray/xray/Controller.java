package pro.mikey.xray.xray;

import com.mojang.logging.LogUtils;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import pro.mikey.xray.Configuration;
import pro.mikey.xray.store.BlockStore;
import pro.mikey.xray.utils.RenderBlockProps;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

public class Controller {
    private static final int maxStepsToScan = 5;

    private static boolean isSearching = false;

    // Block blackList
    // Todo: move this to a configurable thing
    public static ArrayList<Block> blackList = new ArrayList<>() {{
        add(Blocks.AIR);
        add(Blocks.BEDROCK);
        add(Blocks.STONE);
        add(Blocks.GRASS_BLOCK);
        add(Blocks.DIRT);
    }};

    private static ChunkPos lastChunkPos = null;
    private static Level lastScanLevel;
    private static final Set<BlockPos> changedDuringScan = new HashSet<>();

    public static final Set<RenderBlockProps> syncRenderList = new HashSet<>();

    /**
     * Global blockStore used for:
     * [Rendering, GUI, Configuration Handling]
     */
    private static BlockStore blockStore = new BlockStore();

    // Thread management

    // Draw states
    private static boolean xrayActive = false; // Off by default
    private static boolean lavaActive = Configuration.store.lavaActive.get();

    public static BlockStore getBlockStore() {
        return blockStore;
    }

    // Public accessors
    public static boolean isXRayActive() {
        return xrayActive && Minecraft.getInstance().level != null && Minecraft.getInstance().player != null;
    }

    public static void toggleXRay() {
        if (!xrayActive) // enable drawing
        {
            syncRenderList.clear(); // first, clear the buffer
            Render.requestedRefresh = true;
            xrayActive = true; // then, enable drawing
            requestBlockFinder(true); // finally, force a refresh

            if (!Configuration.general.showOverlay.get() && Minecraft.getInstance().player != null)
                Minecraft.getInstance().player.displayClientMessage(Component.translatable("xray.toggle.activated"), false);
        } else // disable drawing
        {
            if (!Configuration.general.showOverlay.get() && Minecraft.getInstance().player != null)
                Minecraft.getInstance().player.displayClientMessage(Component.translatable("xray.toggle.deactivated"), false);

            xrayActive = false;
        }
    }

    public static boolean isLavaActive() {
        return lavaActive;
    }

    public static void toggleLava() {
        lavaActive = !lavaActive;
        Configuration.store.lavaActive.set(lavaActive);
    }

    public static int getRadius() {
        return Mth.clamp(Configuration.store.radius.get(), 0, maxStepsToScan) * 3;
    }

    public static int getHalfRange() {
        return Math.max(0, getRadius() / 2);
    }

    public static int getVisualRadius() {
        return Math.max(1, getRadius());
    }

    public static void incrementCurrentDist() {
        if (Configuration.store.radius.get() < maxStepsToScan)
            Configuration.store.radius.set(Configuration.store.radius.get() + 1);
        else
            Configuration.store.radius.set(0);
    }

    public static void decrementCurrentDist() {
        if (Configuration.store.radius.get() > 0)
            Configuration.store.radius.set(Configuration.store.radius.get() - 1);
        else
            Configuration.store.radius.set(maxStepsToScan);
    }

    /**
     * Precondition: world and player must be not null
     * Has player moved since the last region scan?
     * This method does not update the last player location so consecutive
     * calls yield the same result.
     *
     * @return true if the player has moved since the last blockFinder call
     */
    private static boolean playerHasMoved() {
        if (Minecraft.getInstance().player == null)
            return false;

        ChunkPos plyChunkPos = Minecraft.getInstance().player.chunkPosition();
        int range = getHalfRange();

        return lastChunkPos == null ||
                plyChunkPos.x > lastChunkPos.x + range || plyChunkPos.x < lastChunkPos.x - range ||
                plyChunkPos.z > lastChunkPos.z + range || plyChunkPos.z < lastChunkPos.z - range;
    }

    public static void onBlockUpdate(Level level, BlockPos pos) {
        if (!isXRayActive() || Minecraft.getInstance().level != level) {
            return;
        }

        if (isSearching && lastScanLevel == level) {
            changedDuringScan.add(pos.immutable());
        }
        RenderEnqueue.checkBlock(pos, level.getBlockState(pos));
    }

    /**
     * Starts a region scan thread if possible, that is if:
     * - we actually want to draw syncRenderList
     * - we are not already scanning an area
     * - either the player has moved since the last call
     * - or we want to (and can) force a scan
     *
     * @param force should we force a block scan even if the player hasn't moved?
     */
    public static void requestBlockFinder(boolean force) {
        if (!isXRayActive()) {
            return;
        }

        Minecraft client = Minecraft.getInstance();
        Level level = client.level;
        if (force || lastScanLevel != level) {
            lastChunkPos = null;
        }
        if (isSearching || !playerHasMoved()) {
            return;
        }

        lastScanLevel = level;
        ChunkPos center = client.player.chunkPosition();
        lastChunkPos = center;
        int range = getHalfRange();
        var targetColors = RenderEnqueue.activeTargetColors();
        boolean showLava = isLavaActive();
        isSearching = true;
        CompletableFuture
                .supplyAsync(() -> RenderEnqueue.blockFinder(level, center, range, targetColors, showLava),
                        Util.backgroundExecutor())
                .whenCompleteAsync((result, error) -> {
                    try {
                        if (error != null) {
                            LogUtils.getLogger().error("Advanced XRay block scan failed", error);
                            return;
                        }
                        if (isXRayActive() && client.level == level && lastChunkPos != null) {
                            syncRenderList.clear();
                            syncRenderList.addAll(result);
                            for (BlockPos pos : changedDuringScan) {
                                RenderEnqueue.checkBlock(pos, level.getBlockState(pos));
                            }
                            Render.requestedRefresh = true;
                        }
                    } finally {
                        changedDuringScan.clear();
                        isSearching = false;
                    }
                }, client);
    }
}
