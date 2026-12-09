package pro.mikey.xray.core;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.HashSet;
import java.util.Set;

public class ChunkScanTask implements Runnable {
    private static final Logger LOGGER = LogManager.getLogger();

    private final Level level;
    private final LevelChunk chunk;

    private final int startX;
    private final int startZ;

    public ChunkScanTask(Level level, LevelChunk chunk, ChunkPos pos) {
        this.chunk = chunk;
        // Move the chunk pos to block pos by multiplying by 16
        this.startX = pos.x() << 4;
        this.startZ = pos.z() << 4;

        this.level = level;
    }

    @Override
    public void run() {
        try {
            scan();
        } catch (Throwable t) {
            ScanController.INSTANCE.onScanFinished(new ChunkPos(startX >> 4, startZ >> 4), this, null);
            // Executor#submit swallows exceptions, so make sure scan failures are visible
            LOGGER.error("XRay chunk scan failed for chunk [{}, {}]", startX >> 4, startZ >> 4, t);
        }
    }

    private void scan() {
        final Set<OutlineRenderTarget> renderQueue = new HashSet<>();

        BlockState state;
        FluidState fluidState;

        for (int k = startX; k < startX + 16; k++) {
            for (int l = startZ; l < startZ + 16; l++) {
                for (int m = level.getMinY(); m < level.getMaxY(); m++) {
                    BlockPos pos = new BlockPos(k, m, l);

                    state = chunk.getBlockState(pos);
                    fluidState = state.getFluidState();

                    if ((fluidState.getType() == Fluids.LAVA) && ScanController.INSTANCE.isLavaActive()) {
                        renderQueue.add(new OutlineRenderTarget(pos.getX(), pos.getY(), pos.getZ(), 0xffff0000));
                        continue;
                    }

                    // Reject blacklisted blocks
                    if (ScanController.blackList.contains(state.getBlock()))
                        continue;

                    for (var target : ScanController.INSTANCE.scanStore.activeScanTargets()) {
                        if (target.matches(level, pos, state, fluidState)) {
                            renderQueue.add(new OutlineRenderTarget(pos.getX(), pos.getY(), pos.getZ(), target.colorInt()));
                        }
                    }
                }
            }
        }

        ScanController.INSTANCE.onScanFinished(new ChunkPos(startX >> 4, startZ >> 4), this, renderQueue);
    }
}
