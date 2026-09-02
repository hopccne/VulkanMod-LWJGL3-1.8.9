package net.vulkanmod.mixin.render;

import net.minecraft.client.MinecraftClient;
import net.minecraft.world.level.LevelGeneratorType;
import net.minecraft.world.level.LevelInfo;
import net.vulkanmod.Initializer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Development harness: loads a world automatically so the renderer can be exercised without a
 * human at the keyboard. Enabled only by -Dvulkanmod.autoworld=true, and inert otherwise.
 *
 * <p>Every rendering bug this mod has had showed up in the world, not the menus, so being able to
 * run `gradlew runClient` straight into a world is what makes the diagnostics worth anything.
 */
@Mixin(MinecraftClient.class)
public class AutoWorldMixin {

    @Unique private static final boolean AUTO_WORLD = Boolean.getBoolean("vulkanmod.autoworld");
    @Unique private static int vulkanmod$ticks = 0;
    @Unique private static boolean vulkanmod$started = false;
    @Unique private static int vulkanmod$posed = 0;

    @Inject(method = "runGameLoop", at = @At("RETURN"))
    private void vulkanmod$autoLoadWorld(CallbackInfo ci) {
        if (!AUTO_WORLD || vulkanmod$started) return;
        if (!Initializer.vulkanReady) return;

        // Give the title screen a moment so resource loading has settled.
        if (++vulkanmod$ticks < 120) return;
        vulkanmod$started = true;

        MinecraftClient client = (MinecraftClient) (Object) this;
        Initializer.LOGGER.warn("[AutoWorld] starting a flat test world");
        client.startIntegratedServer("vulkanmod_test", "vulkanmod_test",
                new LevelInfo(12345L, LevelInfo.GameMode.CREATIVE, false, false, LevelGeneratorType.DEFAULT));
    }

    /**
     * Points the camera at the horizon in daylight once the world is up. Looking at the sky at
     * night measures nothing: distant-terrain filtering and how many chunks the indirect batch
     * actually collects only show up with the horizon in view.
     */
    @Inject(method = "runGameLoop", at = @At("RETURN"))
    private void vulkanmod$poseCamera(CallbackInfo ci) {
        if (!AUTO_WORLD || !vulkanmod$started) return;

        MinecraftClient client = (MinecraftClient) (Object) this;
        if (client.player == null || client.world == null) return;
        if (vulkanmod$posed > 300) return;

        vulkanmod$posed++;
        client.world.setTimeOfDay(6000L);   // noon
        client.player.pitch = 5.0f;         // just below the horizon
        client.player.yaw = 45.0f;
    }
}
