package pro.mikey.xray.fabric.mixins;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import pro.mikey.xray.core.OutlineRender;

@Mixin(LevelRenderer.class)
public class LevelRendererMixin {
    @Inject(method = "executeOutline", at = @At("HEAD"))
    public void onBeforeOutline(FeatureRenderDispatcher.PreparedFrame featureFrame, CallbackInfo ci) {
        OutlineRender.renderToMainTarget(RenderSystem.getModelViewStack());
    }
}
