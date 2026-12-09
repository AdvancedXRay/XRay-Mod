package pro.mikey.xray.core;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import pro.mikey.xray.XRay;
import pro.mikey.xray.mixins.GameRendererAccessor;
import pro.mikey.xray.mixins.RenderPipelinesMixin;

import java.io.Closeable;
import java.util.*;

public class OutlineRender {
    public static final RenderPipeline NO_DEPTH_LINES_PIPELINE = RenderPipeline.builder(
        RenderPipelinesMixin.getMatricesFogSnippet())
            .withVertexShader("core/rendertype_lines")
            .withFragmentShader("core/rendertype_lines")
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withCull(false)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH)
            .withPrimitiveTopology(PrimitiveTopology.LINES)
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false)
        )
        .withLocation(XRay.id("pipeline/lines_no_depth"))
        .build();

	private static final Map<ChunkPos, VBOHolder> vertexBuffers = new HashMap<>();

	private static final Set<ChunkPos> chunksToRefresh = Collections.synchronizedSet(new HashSet<>());

	/**
	 * Move rendering to the main render target to avoid issues with "improved transparency"
	 */
	public static void renderToMainTarget(Matrix4fc modelViewMatrix) {
		if (!ScanController.INSTANCE.isXRayActive() || Minecraft.getInstance().player == null || ScanController.INSTANCE.syncRenderList.isEmpty()) {
			return;
		}

		RenderTarget mainTarget = Minecraft.getInstance().gameRenderer.mainRenderTarget();
		try (RenderPass renderPass = RenderSystem.getDevice()
				.createCommandEncoder()
				.createRenderPass(() -> "XRay outlines", RenderPassLayouts.COLOR_DEPTH, mainTarget.getColorTextureView(), Optional.empty(), mainTarget.getDepthTextureView(), OptionalDouble.empty())) {
			renderBlocks(renderPass, modelViewMatrix);
		}
	}

	public static void renderBlocks(RenderPass renderPass, Matrix4fc modelViewMatrix) {
		if (!ScanController.INSTANCE.isXRayActive() || Minecraft.getInstance().player == null) {
			return;
		}

		if (ScanController.INSTANCE.syncRenderList.isEmpty()) {
			return;
		}

		if (!chunksToRefresh.isEmpty()) {
			// Clear the vertex buffers for the chunks that need to be refreshed
			for (ChunkPos pos : chunksToRefresh) {
				VBOHolder holder = vertexBuffers.remove(pos);
				if (holder != null) {
					holder.close();
				}
			}

			chunksToRefresh.clear();
		}

		RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.LINES);
		GpuBufferSlice noFog = ((GameRendererAccessor) Minecraft.getInstance().gameRenderer).getFogRenderer().getBuffer(FogRenderer.FogMode.NONE);

		// Clone the entrySet to avoid concurrent modification exceptions
		var entries = new ArrayList<>(ScanController.INSTANCE.syncRenderList.entrySet());

		for (var chunkWithBlockData : entries) {
			var chunkPos = chunkWithBlockData.getKey();
			var blocksWithProps = chunkWithBlockData.getValue();

			if (blocksWithProps.isEmpty()) {
				continue;
			}

			VBOHolder holder = vertexBuffers.get(chunkPos);
			if (holder == null) {
				try (ByteBufferBuilder byteBufferBuilder = new ByteBufferBuilder(NO_DEPTH_LINES_PIPELINE.getVertexFormatBinding(0).getVertexSize() * 1024)) {
					BufferBuilder bufferBuilder = new BufferBuilder(
							byteBufferBuilder,
							NO_DEPTH_LINES_PIPELINE.getPrimitiveTopology(),
							NO_DEPTH_LINES_PIPELINE.getVertexFormatBinding(0)
					);

					// Edgecase: Vertices are now stored relative to the chunk's corner, when using the absolute world positions
					// 			 the outlines would flicker around the edges of chunks due to floating point precision issues.
					final int originX = chunkPos.getMinBlockX(), originZ = chunkPos.getMinBlockZ();

					var blockPropsClone = new ArrayList<>(blocksWithProps);
					for (var blockProps : blockPropsClone) {
                        Vector3f normal = new Vector3f();
                        if (blockProps == null) continue;
                        final int x = blockProps.x() - originX, y = blockProps.y(), z = blockProps.z() - originZ;
                        int color = blockProps.color();
                        float width = 2.0f;

                        Shapes.block().forAllEdges((x1, y1, z1, x2, y2, z2) -> {
                            normal.set((float)(x2 - x1), (float)(y2 - y1), (float)(z2 - z1)).normalize();
                            bufferBuilder.addVertex((float)(x + x1), (float)(y + y1), (float)(z + z1)).setColor(color).setNormal(normal.x(), normal.y(), normal.z()).setLineWidth(width);
                            bufferBuilder.addVertex((float)(x + x2), (float)(y + y2), (float)(z + z2)).setColor(color).setNormal(normal.x(), normal.y(), normal.z()).setLineWidth(width);
                        });
					}

					try (MeshData meshData = bufferBuilder.buildOrThrow()) {
						int indexCount = meshData.drawState().indexCount();
						GpuBuffer vertexBuffer = RenderSystem.getDevice()
								.createBuffer(() -> "Xray vertex buffer", GpuBuffer.USAGE_VERTEX, meshData.vertexBuffer());
						vertexBuffers.put(chunkPos, new VBOHolder(vertexBuffer, indexCount));
					}
				}
			}

			holder = vertexBuffers.get(chunkPos);
			if (holder == null || holder.vertexBuffer == null || holder.indexCount == 0) {
				continue;
			}

			Vec3 cameraPos = Minecraft.getInstance().gameRenderer.mainCamera().position();

			// Now that we offset, we have to translate to the chunk's offset from the camera in double precision
			Matrix4f chunkModelView = new Matrix4f(modelViewMatrix).translate(
					(float) (chunkPos.getMinBlockX() - cameraPos.x()),
					(float) -cameraPos.y(),
					(float) (chunkPos.getMinBlockZ() - cameraPos.z())
			);
			GpuBufferSlice[] gpubufferslice = RenderSystem.getDynamicUniforms().writeTransforms(new DynamicGpuData.Transform(chunkModelView, new Vector4f(1.0F, 1.0F, 1.0F, 1.0F), new Vector3f(), new Matrix4f()));

			GpuBuffer gpuBuffer = indices.getBuffer(holder.indexCount);

			RenderSystem.bindDefaultUniforms(renderPass);
			// Outlines should stay visible at any distance, so override the bound level fog without touching the global fog state
			renderPass.setUniform("Fog", noFog);
			renderPass.setVertexBuffer(0, holder.vertexBuffer.slice());
			renderPass.setIndexBuffer(gpuBuffer, indices.type());
			renderPass.setUniform("DynamicTransforms", gpubufferslice[0]);
			renderPass.setPipeline(RenderSystem.getCompiledPipeline(NO_DEPTH_LINES_PIPELINE, renderPass.activeSubpass()));
			renderPass.drawIndexed(holder.indexCount, 1, 0, 0, 0);
		}
	}

	public static void clearVBOs() {
		for (VBOHolder holder : vertexBuffers.values()) {
			if (holder != null) {
				holder.close();
			}
		}
		vertexBuffers.clear();
	}

	public static void clearVBOsFor(List<ChunkPos> removedChunks) {
		if (removedChunks.isEmpty()) {
			return;
		}

		chunksToRefresh.addAll(removedChunks);
	}

	public static void refreshVBOForChunk(ChunkPos pos) {
		chunksToRefresh.add(pos);
	}

	private record VBOHolder(GpuBuffer vertexBuffer, int indexCount) implements Closeable {

		@Override
		public void close() {
			if (vertexBuffer != null) {
				vertexBuffer.close();
			}
		}
	}
}
