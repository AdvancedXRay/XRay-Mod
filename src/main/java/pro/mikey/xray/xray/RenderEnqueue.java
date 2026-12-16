package pro.mikey.xray.xray;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import pro.mikey.xray.utils.BlockData;
import pro.mikey.xray.utils.RenderBlockProps;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class RenderEnqueue {
    static Map<String, Integer> activeTargetColors() {
        Map<String, Integer> colors = new HashMap<>();
        for (BlockData data : Controller.getBlockStore().getStore().values()) {
            if (data.isDrawing()) {
                colors.put(data.getBlockName(), data.getColor());
            }
        }
        return colors;
    }

    /**
     * Use Controller.requestBlockFinder() to trigger a scan.
     */
    static Set<RenderBlockProps> blockFinder(Level world, ChunkPos center, int range,
                                            Map<String, Integer> targetColors, boolean showLava) {
        Set<RenderBlockProps> renderQueue = new HashSet<>();
        if (targetColors.isEmpty() && !showLava) {
            return renderQueue;
        }

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = center.x - range; i <= center.x + range; i++) {
            int chunkStartX = i << 4;
            for (int j = center.z - range; j <= center.z + range; j++) {
                int chunkStartZ = j << 4;
                for (int x = chunkStartX; x < chunkStartX + 16; x++) {
                    for (int z = chunkStartZ; z < chunkStartZ + 16; z++) {
                        for (int y = world.getMinBuildHeight(); y < world.getMaxBuildHeight(); y++) {
                            BlockState state = world.getBlockState(pos.set(x, y, z));
                            Integer color = lavaColor(state, showLava);
                            if (color == null) {
                                String name = targetName(state);
                                color = name == null ? null : targetColors.get(name);
                            }
                            if (color != null) {
                                renderQueue.add(new RenderBlockProps(x, y, z, color));
                            }
                        }
                    }
                }
            }
        }
        return renderQueue;
    }

    static void checkBlock(BlockPos pos, BlockState state) {
        Integer color = lavaColor(state, Controller.isLavaActive());
        if (color == null) {
            String name = targetName(state);
            var data = name == null ? null : Controller.getBlockStore().getStoreByReference(name);
            if (data != null && data.getKey().isDrawing()) {
                color = data.getKey().getColor();
            }
        }

        boolean removed = Controller.syncRenderList.remove(new RenderBlockProps(pos, 0));
        if (color != null) {
            Controller.syncRenderList.add(new RenderBlockProps(pos.immutable(), color));
        }
        if (removed || color != null) {
            Render.requestedRefresh = true;
        }
    }

    private static Integer lavaColor(BlockState state, boolean showLava) {
        if (showLava) {
            var fluid = state.getFluidState().getType();
            if (fluid == Fluids.LAVA || fluid == Fluids.FLOWING_LAVA) {
                return 0xff0000;
            }
        }
        return null;
    }

    private static String targetName(BlockState state) {
        if (state.isAir() || Controller.blackList.contains(state.getBlock())) {
            return null;
        }
        var key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return key == null ? null : key.toString();
    }
}
