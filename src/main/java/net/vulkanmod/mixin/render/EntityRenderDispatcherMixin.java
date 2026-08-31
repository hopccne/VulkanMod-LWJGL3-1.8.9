package net.vulkanmod.mixin.render;

import net.minecraft.client.render.CameraView;
import net.minecraft.client.render.entity.EntityRenderDispatcher;
import net.minecraft.entity.Entity;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.EntityOcclusionCuller;
import net.vulkanmod.vulkan.FrustumCuller;
import net.vulkanmod.vulkan.VRenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EntityRenderDispatcher.class)
public class EntityRenderDispatcherMixin {

    // Fog-limit entity culling: skip entities fully covered by fog.
    // Frustum culling is handled by MC's built-in CameraView test in shouldRender(),
    // which runs after this hook if we don't cancel.
    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true)
    private void onShouldRender(Entity entity, CameraView frustum, double camX, double camY, double camZ, CallbackInfoReturnable<Boolean> cir) {
        if (!Initializer.vulkanReady) return;

        // Fog-limit culling — entity fully covered by fog, skip pipeline
        float fogEnd = VRenderSystem.getShaderFogEnd();
        double fogEndSq = (double) fogEnd * fogEnd;
        double distSq = FrustumCuller.getDistanceSq(entity.x, entity.y + entity.height * 0.5, entity.z);
        if (distSq > fogEndSq) {
            cir.setReturnValue(false);
            return;
        }

        // Occlusion: MC only frustum-culls entities, so a mob behind a wall is still fully
        // modelled and submitted.
        if (!EntityOcclusionCuller.isVisible(entity, camX, camY, camZ)) {
            cir.setReturnValue(false);
        }
    }
}
