package net.vulkanmod.mixin.render;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.ClientPlayerEntity;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.input.Mouse;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public class GameRendererMixin {

    @Shadow private MinecraftClient client;
    @Shadow private float cursorDeltaX;
    @Shadow private float cursorDeltaY;

    @Unique
    private float vulkanmod$tickDelta;

    @Unique
    private double vulkanmod$precisionDX;
    @Unique
    private double vulkanmod$precisionDY;

    /**
     * Between the world and the hand: the world is complete and its depth has not been cleared for
     * the hand yet. "hand" is the profiler section pushed right before that clear.
     */
    @Inject(method = "renderWorld(IFJ)V", at = @At(value = "CONSTANT", args = "stringValue=hand"))
    private void captureWorldForFrameGen(int anaglyphFilter, float tickDelta, long limitTime, CallbackInfo ci) {
        if (!net.vulkanmod.Initializer.vulkanReady) return;
        net.vulkanmod.vulkan.framegen.FrameGen.checkpoint(false);
        net.vulkanmod.vulkan.Drawer.getInstance().captureForFrameGen(false);
    }

    @Inject(method = "updateTargetedEntity", at = @At("HEAD"))
    private void captureTickDelta(float tickDelta, CallbackInfo ci) {
        this.vulkanmod$tickDelta = tickDelta;
    }

    @Redirect(
            method = "updateTargetedEntity",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/entity/Entity;getBoundingBox()Lnet/minecraft/util/math/Box;",
                    ordinal = 1
            )
    )
    private Box interpolateEntityHitbox(Entity entity) {
        Box box = entity.getBoundingBox();
        float t = this.vulkanmod$tickDelta;
        double dx = (entity.prevTickX - entity.x) * (1.0 - t);
        double dy = (entity.prevTickY - entity.y) * (1.0 - t);
        double dz = (entity.prevTickZ - entity.z) * (1.0 - t);
        return box.offset(dx, dy, dz);
    }

    /**
     * Fixes false negatives at the exact edge of 3.0 block reach caused by
     * floating-point imprecision in distanceTo(). Vanilla compares with
     * strict > 3.0, which rejects distances like 3.0000000000000004.
     * Adding epsilon to the constant so the comparison uses > 3.0000001.
     */
    @ModifyConstant(
            method = "updateTargetedEntity",
            constant = @Constant(doubleValue = 3.0, ordinal = 1)
    )
    private double addReachEpsilon(double original) {
        return original + 1.0E-7;
    }

    /**
     * After MouseInput.updateMouse() is called, capture the high-precision
     * double deltas and compute the sensitivity-scaled rotation in double
     * precision, storing for use when increaseTransforms is called.
     */
    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/MouseInput;updateMouse()V",
                    shift = At.Shift.AFTER
            )
    )
    private void captureDoublePrecisionDeltas(float tickDelta, long startTime, CallbackInfo ci) {
        double rawDX = Mouse.getDXDouble();
        double rawDY = Mouse.getDYDouble();

        double sens = (double) this.client.options.sensitivity;
        double f = sens * 0.6 + 0.2;
        double scaled = f * f * f * 8.0;

        this.vulkanmod$precisionDX = rawDX * scaled;
        this.vulkanmod$precisionDY = rawDY * scaled;
    }

    /**
     * Redirect both increaseTransforms calls in render() to use the
     * double-precision deltas computed above, applying the same 0.15
     * multiplier that vanilla uses inside increaseTransforms, but
     * staying in double precision throughout.
     */
    @Redirect(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/entity/player/ClientPlayerEntity;increaseTransforms(FF)V"
            )
    )
    private void precisionIncreaseTransforms(ClientPlayerEntity player, float yawDelta, float pitchDelta) {
        double dxd = this.vulkanmod$precisionDX;
        double dyd = this.vulkanmod$precisionDY;

        // Smooth camera path: vanilla accumulates cursorDelta and applies
        // smoothing. If smoothCameraEnabled, yawDelta/pitchDelta already
        // went through the smoothing filter — use vanilla values but in
        // double precision. The precision gain here is smaller but still
        // preserves sub-pixel smoothing accuracy.
        if (this.client.options.smoothCameraEnabled) {
            player.increaseTransforms(yawDelta, pitchDelta);
            return;
        }

        // Normal path: apply the 0.15 multiplier in double precision
        // Replicate increaseTransforms logic exactly but with double input
        boolean invertY = this.client.options.invertYMouse;
        double dySign = invertY ? -1.0 : 1.0;

        float oldYaw = player.yaw;
        float oldPitch = player.pitch;

        // Vanilla: yaw = (float)((double)yaw + (double)param1 * 0.15)
        // We keep the delta in double: dxd already has sensitivity applied
        player.yaw = (float) ((double) player.yaw + dxd * 0.15);
        player.pitch = (float) ((double) player.pitch - dyd * dySign * 0.15);

        // Clamp pitch to [-90, 90]
        if (player.pitch > 90.0F) player.pitch = 90.0F;
        if (player.pitch < -90.0F) player.pitch = -90.0F;

        player.prevPitch += player.pitch - oldPitch;
        player.prevYaw += player.yaw - oldYaw;
    }
}
