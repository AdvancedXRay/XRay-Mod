package pro.mikey.xray.core;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import pro.mikey.xray.XRay;
import pro.mikey.xray.core.scanner.ScanStore;
import pro.mikey.xray.core.scanner.ScanType;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public enum ScanController {
    INSTANCE;

    // Ensure this thread is shutdown when the game exists.
    private final ExecutorService SCANNER = Executors.newFixedThreadPool(4, r -> {
        Thread thread = new Thread(r, "XRay-Scanner");
        thread.setDaemon(true); // Daemon threads do not prevent the JVM from exiting
        return thread;
    });

    private final int maxStepsToScan = 5;

    // Block blackList
    // Todo: move this to a configurable thing
    public static final Set<Block> blackList = new HashSet<>() {{
        add(Blocks.AIR);
        add(Blocks.BEDROCK);
        add(Blocks.STONE);
        add(Blocks.GRASS_BLOCK);
        add(Blocks.DIRT);
    }};


    public final Map<ChunkPos, Set<OutlineRenderTarget>> syncRenderList = Collections.synchronizedMap(new HashMap<>()); // this is accessed by threads
    private ChunkPos lastChunkPos = null;

    // Chunks that currently have a scan queued or running, so we never submit the same chunk twice
    private final Map<ChunkPos, ChunkScanTask> inFlightScans = new ConcurrentHashMap<>();

    // True when a chunk in range wasn't loaded on the client yet. Scanning it would read an EmptyLevelChunk (all air),
    // cache an empty result and never rescan it, so we keep retrying each tick until it arrives.
    private boolean hasPendingChunks = false;

    public final ScanStore scanStore = new ScanStore();

//    private BlockStore blockStore = new BlockStore();

    // Thread management

    // Draw states
    private boolean xrayActive = false; // Off by default

    public void init() {
        this.scanStore.load();
    }

//    public static BlockStore getBlockStore() {
//        return blockStore;
//    }

    // Public accessors
    public boolean isXRayActive() {
        return this.xrayActive && Minecraft.getInstance().level != null && Minecraft.getInstance().player != null;
    }

    public void toggleXRay() {
        if (!xrayActive) // enable drawing
        {
            syncRenderList.clear(); // first, clear the buffer
            xrayActive = true; // then, enable drawing
            requestBlockFinder(true); // finally, force a refresh

            if (!XRay.config().showOverlay.get() && Minecraft.getInstance().player != null)
                Minecraft.getInstance().player.sendSystemMessage(Component.translatable("xray.toggle.activated"));
        } else // disable drawing
        {
            if (!XRay.config().showOverlay.get() && Minecraft.getInstance().player != null)
                Minecraft.getInstance().player.sendSystemMessage(Component.translatable("xray.toggle.deactivated"));

            xrayActive = false;
        }
    }

    public boolean isLavaActive() {
        return XRay.config().lavaActive.get();
    }

    public void toggleLava() {
        XRay.config().lavaActive.set(!XRay.config().lavaActive.get());
    }

    public int getRadius() {
        return Math.clamp(XRay.config().radius.get(), 0, maxStepsToScan) * 3;
    }

    public int getHalfRange() {
        return Math.max(0, getRadius() / 2);
    }

    public int getVisualRadius() {
        return Math.max(1, getRadius());
    }

    public void incrementCurrentDist() {
        if (XRay.config().radius.get() < maxStepsToScan)
            XRay.config().radius.set(XRay.config().radius.get() + 1);
        else
            XRay.config().radius.set(0);
    }

    public void decrementCurrentDist() {
        if (XRay.config().radius.get() > 0)
            XRay.config().radius.set(XRay.config().radius.get() - 1);
        else
            XRay.config().radius.set(maxStepsToScan);
    }

    private boolean playerHasMoved() {
        if (Minecraft.getInstance().player == null)
            return false;

        ChunkPos plyChunkPos = Minecraft.getInstance().player.chunkPosition();

        return lastChunkPos == null || !lastChunkPos.equals(plyChunkPos);
    }

    private void updatePlayerPosition() {
        lastChunkPos = Minecraft.getInstance().player.chunkPosition();
    }

    public synchronized void requestBlockFinder(boolean force) {
        var player = Minecraft.getInstance().player;
        if (player == null) {
            return;
        }

        if (isXRayActive() && (force || playerHasMoved() || hasPendingChunks)) {
            updatePlayerPosition(); // since we're about to run, update the last known position

            if (force) {
                // Clear the render list if we are forcing a scan
                syncRenderList.clear();
                OutlineRender.clearVBOs(); // Clear the VBOs as well
                inFlightScans.clear();
            }

            hasPendingChunks = false;

            if (this.scanStore.activeScanTargets().isEmpty() && !isLavaActive()) {
                return;
            }

            int range = this.getHalfRange();

            List<ChunkPos> chunksToScan = new ArrayList<>();
            var playerChunkPos = player.chunkPosition();
            for (int i = playerChunkPos.x() - range; i <= playerChunkPos.x() + range; i++) {
                for (int j = playerChunkPos.z() - range; j <= playerChunkPos.z() + range; j++) {
                    chunksToScan.add(new ChunkPos(i, j));
                }
            }

            // Sort the chunks by distance to the player
            chunksToScan.sort(Comparator.comparingDouble(chunk -> chunk.distanceSquared(playerChunkPos)));

            // Snapshot the known chunks to avoid concurrent modification exceptions
            Set<ChunkPos> knownChunks;
            synchronized (syncRenderList) {
                knownChunks = new HashSet<>(syncRenderList.keySet());
            }

            // New chunks
            var newChunks = chunksToScan.stream().filter(chunk -> !knownChunks.contains(chunk)).toList();
            var removedChunks = knownChunks.stream().filter(chunk -> !chunksToScan.contains(chunk)).toList();

            if (!removedChunks.isEmpty()) {
                OutlineRender.clearVBOsFor(removedChunks);
            }

            // Push the new chunks to the scanner, remove the old ones from the render list
            for (ChunkPos chunk : removedChunks) {
                syncRenderList.remove(chunk);
            }

            // Anything still scanning that is now out of range should be discarded when it finishes
            var inRange = new HashSet<>(chunksToScan);
            inFlightScans.keySet().removeIf(chunk -> !inRange.contains(chunk));

            var level = player.level();
            for (ChunkPos chunk : newChunks) {
                // Grab the chunk on the game thread and hand that exact instance to the scanner. Looking blocks up through
                // the level from the scanner threads could read air for chunks that were loaded.
                if (!(level.getChunk(chunk.x(), chunk.z(), ChunkStatus.FULL, false) instanceof LevelChunk levelChunk)) {
                    // Not received from the server yet, try again next tick
                    hasPendingChunks = true;
                    continue;
                }

                if (!inFlightScans.containsKey(chunk)) {
                    var task = new ChunkScanTask(level, levelChunk, chunk);
                    inFlightScans.put(chunk, task);
                    SCANNER.submit(task);
                }
            }
        }
    }

    /**
     * Called from the scanner threads. Results are only accepted if this task is still the current scan for the chunk,
     * so scans for chunks that left the range, or that were superseded by a forced rescan, are discarded.
     *
     * @param results the found targets, or null if the scan failed (the chunk is then retried on a later request)
     */
    void onScanFinished(ChunkPos pos, ChunkScanTask task, Set<OutlineRenderTarget> results) {
        if (!inFlightScans.remove(pos, task)) {
            return;
        }

        if (results != null) {
            syncRenderList.put(pos, results);
        }
    }

    public static void onBlockChange(Level level, BlockPos pos, BlockState state) {
        if (!ScanController.INSTANCE.isXRayActive()) {
            return;
        }

        var chunkPos = new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4);

        Set<OutlineRenderTarget> outlineRenderTargets = ScanController.INSTANCE.syncRenderList.get(chunkPos);
        if (outlineRenderTargets == null) {
            // It's not being rendered, so we don't care
            return;
        }

        // We're now air baby!
        if (state.isAir()) {
            // Remove the block from the render list
            var removed = outlineRenderTargets.removeIf(target -> target.x() == pos.getX() && target.y() == pos.getY() && target.z() == pos.getZ());
            if (removed) {
                // We need to tell the outline render to refresh the VBO for this chunk
                OutlineRender.refreshVBOForChunk(chunkPos);
            }

            return;
        }

        if (ScanController.INSTANCE.isLavaActive() && state.is(Blocks.LAVA)) {
            // We're actively looking at this chunk so let's inject this block
            outlineRenderTargets.add(new OutlineRenderTarget(pos.getX(), pos.getY(), pos.getZ(), 0xff0000));

            // Tell the VBO to refresh for this chunk
            OutlineRender.refreshVBOForChunk(chunkPos);
        }

        // Otherwise, do we have scantarget in the active list of things to find?
        var noMatchesFound = true;

        Set<ScanType> activeScanTargets = ScanController.INSTANCE.scanStore.activeScanTargets();
        for (var scanType : activeScanTargets) {
            if (scanType.matches(level, pos, state, state.getFluidState())) {
                // We need to tell the render system to refresh. We should manually add this black to the renderlist
                // We're actively looking at this chunk so let's inject this block
                outlineRenderTargets.add(new OutlineRenderTarget(pos.getX(), pos.getY(), pos.getZ(), scanType.colorInt()));

                // Tell the VBO to refresh for this chunk
                OutlineRender.refreshVBOForChunk(chunkPos);
                noMatchesFound = false; // We found a match, so we can stop checking
                break; // We found a match, so we can stop checking
            }
        }

        // If no matches are found AND the block pos is currently in the render list, we need to remove it and ask the chunk to refresh
        var blockFromRenderList = outlineRenderTargets.stream()
                .filter(target -> target.x() == pos.getX() && target.y() == pos.getY() && target.z() == pos.getZ())
                .findFirst();

        if (blockFromRenderList.isEmpty()) {
            return;
        }

        if (noMatchesFound) {
            // We didn't find any matches, so we need to remove the block from the render list
            outlineRenderTargets.remove(blockFromRenderList.get());

            // Tell the VBO to refresh for this chunk
            OutlineRender.refreshVBOForChunk(chunkPos);
        }
    }
}
