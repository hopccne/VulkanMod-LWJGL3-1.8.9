package net.vulkanmod.vulkan.framegen;

import net.vulkanmod.Initializer;
import net.vulkanmod.config.VulkanModConfig;
import net.vulkanmod.vulkan.Drawer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.compute.ComputePipeline;
import net.vulkanmod.vulkan.memory.MemoryManager;
import org.joml.Matrix3d;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Frame generation: one extra frame between every two real ones.
 *
 * <p>The generated frame is the last real frame reprojected to the camera half way between that
 * frame and the next. Both cameras are exact: the next frame's camera is computed from real input
 * at the start of that frame, before any of its rendering, so nothing has to be predicted and no
 * frame is held back (no added latency, unlike interpolation of images). The generated frame is
 * presented half way through the next frame's work, which is when it belongs on screen.
 *
 * <p>What is exact and what is not: the world in 1.8.9 is static apart from entities and its
 * lighting is baked into the vertices, so terrain and sky reproject exactly. Disoccluded pixels have
 * no source and take the background next to them; moving entities and animated textures are half a
 * frame behind. The hand, the HUD and open screens are screen-attached and are copied as they were.
 *
 * <p>Everything runs on the client thread: the extra frame is recorded, submitted and presented
 * from a checkpoint inside the next real frame, so no queue is shared between threads. When the
 * swapchain has no free image the generated frame is skipped instead of waiting for one.
 */
public final class FrameGen {

    private FrameGen() {}

    private static final int SLOTS = 2;
    private static final int ITERATIONS = 8;

    // GPU resources
    private static boolean failed, ready;
    private static int width, height;
    // A: the world before the hand.  B: after the hand and the full screen overlays, before the HUD.
    private static long worldImage, worldMem, worldView;
    private static long depthImage, depthMem, depthView;
    private static long hudImage, hudMem, hudView;
    private static long hudDepthImage, hudDepthMem, hudDepthView;
    private static long finalImage, finalMem, finalView;
    private static long outImage, outMem, outView;
    private static long linearSampler, nearestSampler;
    private static ComputePipeline pipeline;
    private static final long[] sets = new long[SLOTS];
    private static final VkCommandBuffer[] cmds = new VkCommandBuffer[SLOTS];
    private static final long[] acquireSem = new long[SLOTS], doneSem = new long[SLOTS], fences = new long[SLOTS];
    private static int slot = 0;
    /** The capture images are in SHADER_READ_ONLY_OPTIMAL once written for the first time. */
    private static boolean worldInit, depthInit, hudInit, hudDepthInit, finalInit;

    // Per frame state
    private static final Camera prev = new Camera(), cur = new Camera();
    /** The captures and {@link #prev} describe the last real frame that reached the screen. */
    private static boolean prevValid;
    private static boolean capturedWorld, capturedHud, capturedFinal;
    /** A generated frame is owed for the real frame being recorded. */
    private static boolean pending;

    // Pacing (nanoseconds)
    private static long lastPresent = 0, interval = 16_666_666L, genCost = 300_000L;

    // Statistics for the HUD
    private static int genCount, realCount, skipped;
    private static long secondStart = 0;
    private static int genPerSecond, realPerSecond;

    /** Camera of a real frame: projection, camera-only modelview and the base it is relative to. */
    private static final class Camera {
        final Matrix4d proj = new Matrix4d(), view = new Matrix4d();
        double x, y, z;
        boolean valid;

        void set(Matrix4f p, Matrix4f v, double x, double y, double z) {
            proj.set(p);
            view.set(v);
            this.x = x; this.y = y; this.z = z;
            valid = true;
        }

        void copy(Camera o) {
            proj.set(o.proj); view.set(o.view);
            x = o.x; y = o.y; z = o.z; valid = o.valid;
        }
    }

    // ------------------------------------------------------------------ queries

    /** The option is on and frame generation has not been disabled by an error. */
    public static boolean wanted() {
        return VulkanModConfig.FRAME_GEN.value && !failed;
    }

    public static boolean enabled() {
        return wanted() && Initializer.vulkanReady;
    }

    /** Whether this swapchain was created with what frame generation needs. */
    public static boolean active() {
        return enabled() && Vulkan.isFrameGenConfigured();
    }

    public static int generatedPerSecond() { return genPerSecond; }

    public static int realPerSecond() { return realPerSecond; }

    // ------------------------------------------------------------------ frame hooks

    /** Start of a real frame, after its swapchain image is acquired. */
    public static void onFrameStart() {
        // The option changed: the swapchain (transfer usage) and depth buffers need recreating.
        // Compared with the same predicate the swapchain was created with, or a failure would ask for
        // a recreation every frame.
        if (wanted() != Vulkan.isFrameGenConfigured()) Drawer.shouldRecreate = true;

        capturedWorld = false;
        capturedHud = false;
        capturedFinal = false;
        cur.valid = false;
        pending = active() && prevValid;
    }

    /** The camera of the real frame being recorded, known before any of its geometry is drawn. */
    public static void onCamera(Matrix4f proj, Matrix4f view, double x, double y, double z) {
        if (!active() || cur.valid) return;
        cur.set(proj, view, x, y, z);
    }

    /**
     * Called at a few points spread over the real frame's work. Generates the extra frame at the
     * first one that is late enough for it to land half way between the last real frame and this one.
     *
     * @param lastChance the real frame is about to be submitted
     */
    public static void checkpoint(boolean lastChance) {
        if (!pending || !cur.valid || !prev.valid) return;
        long now = System.nanoTime();
        long since = now - lastPresent;
        if (!lastChance && since < interval / 2 - genCost) return;
        pending = false;
        // Too late to be half way: presenting it right before the real frame would only add judder.
        if (lastChance && since > interval * 3 / 4) {
            skipped++;
            return;
        }
        long t0 = System.nanoTime();
        try {
            generate();
        } catch (RuntimeException e) {
            failed = true;
            Initializer.LOGGER.error("[FrameGen] disabled after an error", e);
        }
        genCost += ((System.nanoTime() - t0) - genCost) / 8;
    }

    /** After the real frame was presented. */
    public static void onRealPresent() {
        long now = System.nanoTime();
        if (lastPresent != 0) {
            long dt = Math.max(2_000_000L, Math.min(100_000_000L, now - lastPresent));
            interval += (dt - interval) / 8;
        }
        lastPresent = now;
        prevValid = active() && capturedWorld && capturedHud && capturedFinal && cur.valid;
        if (prevValid) prev.copy(cur);

        realCount++;
        if (now - secondStart >= 1_000_000_000L) {
            genPerSecond = genCount;
            realPerSecond = realCount;
            genCount = 0;
            realCount = 0;
            secondStart = now;
        }
    }

    /** The swapchain is being recreated: nothing captured so far matches the new one. */
    public static void invalidate() {
        prevValid = false;
        pending = false;
    }

    // ------------------------------------------------------------------ captures (inside the real frame)

    /** Whether there is something to capture at this point (the caller ends the render pass for it). */
    public static boolean canCapture(boolean hud) {
        if (!active() || !ensureResources()) return false;
        return hud ? capturedWorld && !capturedHud : !capturedWorld;
    }

    /**
     * Records a copy of colour and depth into the real frame's command buffer. The render pass is not
     * active: the caller ended it and resumes it after.
     *
     * @param hud false for point A (the world, before the hand), true for point B (hand and full
     *            screen overlays drawn, HUD not yet)
     */
    public static void capture(VkCommandBuffer cb, int imageIndex, boolean hud) {
        if (!hud) {
            copyColorDepth(cb, imageIndex, worldImage, worldInit, depthImage, depthInit);
            worldInit = depthInit = true;
            capturedWorld = true;
        } else {
            if (!capturedWorld) return;
            copyColorDepth(cb, imageIndex, hudImage, hudInit, hudDepthImage, hudDepthInit);
            hudInit = hudDepthInit = true;
            capturedHud = true;
        }
    }

    private static void copyColorDepth(VkCommandBuffer cb, int imageIndex, long colorDst, boolean colorInit,
                                       long depthDst, boolean depthInitDone) {
        long color = Vulkan.getSwapChainImages().get(imageIndex);
        long depth = Vulkan.getDepthImage(imageIndex);
        int da = depthAspect();

        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer pre = VkImageMemoryBarrier.callocStack(4, stack);
            barrier(pre.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            barrier(pre.get(1), depth, da, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            barrier(pre.get(2), colorDst, VK_IMAGE_ASPECT_COLOR_BIT,
                    colorInit ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier(pre.get(3), depthDst, da,
                    depthInitDone ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, pre);

            copy(stack, cb, color, colorDst, VK_IMAGE_ASPECT_COLOR_BIT);
            copy(stack, cb, depth, depthDst, VK_IMAGE_ASPECT_DEPTH_BIT);

            VkImageMemoryBarrier.Buffer post = VkImageMemoryBarrier.callocStack(4, stack);
            barrier(post.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_ACCESS_TRANSFER_READ_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
            barrier(post.get(1), depth, da, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, VK_ACCESS_TRANSFER_READ_BIT,
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
            barrier(post.get(2), colorDst, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            barrier(post.get(3), depthDst, da, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, null, post);
        }
    }

    /**
     * Records the copy of the finished image (hand and HUD included), after the render pass ended.
     * Without a point B (the HUD hidden with F1) the end of the frame stands in for it: nothing was
     * drawn after the hand, and the hand's depth is still in the depth buffer.
     */
    public static void captureFinal(VkCommandBuffer cb, int imageIndex) {
        if (!capturedWorld || !active()) return;
        if (!capturedHud) {
            // copyColorDepth leaves the attachments in attachment layouts; after the pass the colour
            // image is in PRESENT_SRC, which is what it expects, and the depth is in attachment layout.
            copyColorDepth(cb, imageIndex, hudImage, hudInit, hudDepthImage, hudDepthInit);
            hudInit = hudDepthInit = true;
            capturedHud = true;
            restorePresentLayout(cb, imageIndex);
        }
        long color = Vulkan.getSwapChainImages().get(imageIndex);
        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer pre = VkImageMemoryBarrier.callocStack(2, stack);
            barrier(pre.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            barrier(pre.get(1), finalImage, VK_IMAGE_ASPECT_COLOR_BIT,
                    finalInit ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, pre);

            copy(stack, cb, color, finalImage, VK_IMAGE_ASPECT_COLOR_BIT);

            VkImageMemoryBarrier.Buffer post = VkImageMemoryBarrier.callocStack(2, stack);
            barrier(post.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_TRANSFER_READ_BIT, 0);
            barrier(post.get(1), finalImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, null, post);
        }
        capturedFinal = true;
        finalInit = true;
    }

    /** After copyColorDepth outside a pass: the colour image back to PRESENT_SRC for the final copy. */
    private static void restorePresentLayout(VkCommandBuffer cb, int imageIndex) {
        long color = Vulkan.getSwapChainImages().get(imageIndex);
        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.callocStack(1, stack);
            barrier(b.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, b);
        }
    }

    // ------------------------------------------------------------------ the generated frame

    private static void generate() {
        if (!ensureResources()) return;
        VkDevice device = Vulkan.getDevice();
        int s = slot;

        // The slot's previous frame still executing means the GPU is behind: skip, never wait.
        if (vkGetFenceStatus(device, fences[s]) != VK_SUCCESS) {
            skipped++;
            return;
        }

        try (MemoryStack stack = stackPush()) {
            IntBuffer pIndex = stack.mallocInt(1);
            int res = vkAcquireNextImageKHR(device, Vulkan.getSwapChain(), 0L, acquireSem[s], VK_NULL_HANDLE, pIndex);
            if (res == VK_ERROR_OUT_OF_DATE_KHR) {
                Drawer.shouldRecreate = true;
                return;
            }
            if (res != VK_SUCCESS && res != VK_SUBOPTIMAL_KHR) {
                skipped++;               // no free image right now (NOT_READY / TIMEOUT)
                return;
            }
            int image = pIndex.get(0);
            long swapImage = Vulkan.getSwapChainImages().get(image);

            writeDescriptors(stack, sets[s]);

            VkCommandBuffer cmd = cmds[s];
            vkResetCommandBuffer(cmd, 0);
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.callocStack(stack);
            begin.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO);
            begin.flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            vkBeginCommandBuffer(cmd, begin);

            // The captures were written by an earlier submission on this queue.
            VkMemoryBarrier.Buffer mem = VkMemoryBarrier.callocStack(1, stack);
            mem.sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER);
            mem.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            mem.dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            VkImageMemoryBarrier.Buffer toGeneral = VkImageMemoryBarrier.callocStack(1, stack);
            barrier(toGeneral.get(0), outImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_GENERAL, VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, mem, null, toGeneral);

            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.getPipeline());
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.getPipelineLayout(),
                    0, stack.longs(sets[s]), null);
            ByteBuffer pc = stack.malloc(128);
            Matrix4d fwd = forwardMatrix();
            new Matrix4f(fwd).get(0, pc);
            putInfinityInverse(fwd, pc);
            pc.putInt(64, width).putInt(68, height);
            pc.putInt(72, VulkanModConfig.FRAME_GEN_TINT.value ? 1 : 0).putInt(76, ITERATIONS);
            vkCmdPushConstants(cmd, pipeline.getPipelineLayout(), VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1);

            VkImageMemoryBarrier.Buffer toCopy = VkImageMemoryBarrier.callocStack(1, stack);
            barrier(toCopy.get(0), outImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, toCopy);
            // Its own barrier, from the TRANSFER stage the acquire semaphore is waited at: the layout
            // transition must not run before the presentation engine has released the image.
            VkImageMemoryBarrier.Buffer swapToDst = VkImageMemoryBarrier.callocStack(1, stack);
            barrier(swapToDst.get(0), swapImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, swapToDst);

            copy(stack, cmd, outImage, swapImage, VK_IMAGE_ASPECT_COLOR_BIT);

            VkImageMemoryBarrier.Buffer toPresent = VkImageMemoryBarrier.callocStack(1, stack);
            barrier(toPresent.get(0), swapImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_TRANSFER_WRITE_BIT, 0);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    0, null, null, toPresent);

            vkEndCommandBuffer(cmd);

            VkSubmitInfo submit = VkSubmitInfo.callocStack(stack);
            submit.sType(VK_STRUCTURE_TYPE_SUBMIT_INFO);
            submit.waitSemaphoreCount(1);
            submit.pWaitSemaphores(stack.longs(acquireSem[s]));
            submit.pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_TRANSFER_BIT));
            submit.pCommandBuffers(stack.pointers(cmd));
            submit.pSignalSemaphores(stack.longs(doneSem[s]));
            vkResetFences(device, stack.longs(fences[s]));
            if (vkQueueSubmit(Vulkan.getGraphicsQueue(), submit, fences[s]) != VK_SUCCESS) {
                throw new RuntimeException("Failed to submit the generated frame");
            }

            VkPresentInfoKHR present = VkPresentInfoKHR.callocStack(stack);
            present.sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR);
            present.pWaitSemaphores(stack.longs(doneSem[s]));
            present.swapchainCount(1);
            present.pSwapchains(stack.longs(Vulkan.getSwapChain()));
            present.pImageIndices(stack.ints(image));
            int pres = vkQueuePresentKHR(Vulkan.getPresentQueue(), present);
            if (pres == VK_ERROR_OUT_OF_DATE_KHR || pres == VK_SUBOPTIMAL_KHR) Drawer.shouldRecreate = true;
        }
        slot = (s + 1) % SLOTS;
        genCount++;
    }

    /**
     * Writes, as three vec4 rows at byte 80, the inverse of the map at infinite depth (depth 1): a
     * homography, so the exact backward warp of everything far away (and of any pure rotation). The
     * shader starts its search there; only parallax is left for the iterations.
     */
    private static void putInfinityInverse(Matrix4d f, ByteBuffer pc) {
        Matrix3d h = new Matrix3d(
                f.m00(), f.m01(), f.m03(),
                f.m10(), f.m11(), f.m13(),
                f.m20() + f.m30(), f.m21() + f.m31(), f.m23() + f.m33());
        if (Math.abs(h.determinant()) < 1.0e-12) {
            h.identity();
        } else {
            h.invert();
        }
        for (int r = 0; r < 3; r++) {
            pc.putFloat(80 + 16 * r, (float) h.get(0, r)).putFloat(84 + 16 * r, (float) h.get(1, r))
                    .putFloat(88 + 16 * r, (float) h.get(2, r)).putFloat(92 + 16 * r, 0f);
        }
    }

    /**
     * Source clip of the last real frame (ndc.xy, Vulkan depth, 1) to clip of the generated frame.
     *
     * <p>Each camera maps base-relative coordinates to eye space (view) and then to clip (proj). With
     * D = V_A · T(base_B − base_A) · V_B⁻¹ the motion of the eye from A to B in A's eye space, the
     * generated eye is half of it: rotation by slerp, translation by half. The projection is
     * interpolated too (the FOV changes while sprinting). Depth uses the same GL→Vulkan remap
     * (z' = (z + w) / 2) as the renderer.
     */
    private static Matrix4d forwardMatrix() {
        Camera a = prev, b = cur;
        Matrix4d viewBInv = new Matrix4d(b.view).invert();
        Matrix4d d = new Matrix4d(a.view)
                .translate(b.x - a.x, b.y - a.y, b.z - a.z)
                .mul(viewBInv);

        Quaterniond q = new Quaterniond().setFromUnnormalized(d.get3x3(new Matrix3d()));
        Quaterniond qh = new Quaterniond().slerp(q, 0.5);
        Vector3d t = d.getTranslation(new Vector3d()).mul(0.5);
        Matrix4d half = new Matrix4d().translation(t).rotate(qh);

        Matrix4d projG = new Matrix4d(a.proj).lerp(b.proj, 0.5);
        // column-major: z' = 0.5 z + 0.5 w
        Matrix4d remap = new Matrix4d(1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0.5, 0, 0, 0, 0.5, 1);
        Matrix4d remapInv = new Matrix4d(remap).invert();

        return remap.mul(projG, new Matrix4d())
                .mul(new Matrix4d(half).invert())
                .mul(new Matrix4d(a.proj).invert())
                .mul(remapInv);
    }

    // ------------------------------------------------------------------ resources

    private static boolean ensureResources() {
        if (failed) return false;
        VkExtent2D ext = Vulkan.getSwapchainExtent();
        if (ready && ext.width() == width && ext.height() == height) return true;
        try {
            if (ready) destroyImages();
            width = ext.width();
            height = ext.height();
            createImages();
            if (pipeline == null) createPipelineAndSync();
            ready = true;
            prevValid = false;
            Initializer.LOGGER.info("[FrameGen] ready at {}x{}", width, height);
            return true;
        } catch (RuntimeException e) {
            failed = true;
            Initializer.LOGGER.error("[FrameGen] disabled: setup failed", e);
            return false;
        }
    }

    private static void createImages() {
        try (MemoryStack stack = stackPush()) {
            LongBuffer pImage = stack.callocLong(1);
            PointerBuffer pMem = stack.callocPointer(1);

            // RGBA8 for every colour copy: the swapchain is a 32-bit format, the copies are bitwise
            // and the shader never interprets the channel order, so BGRA and sRGB pass through.
            MemoryManager.createImage(width, height, 1, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_TILING_OPTIMAL,
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, pImage, pMem);
            worldImage = pImage.get(0); worldMem = pMem.get(0);
            worldView = Vulkan.createImageView(worldImage, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_ASPECT_COLOR_BIT, 1);

            MemoryManager.createImage(width, height, 1, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_TILING_OPTIMAL,
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, pImage, pMem);
            finalImage = pImage.get(0); finalMem = pMem.get(0);
            finalView = Vulkan.createImageView(finalImage, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_ASPECT_COLOR_BIT, 1);

            MemoryManager.createImage(width, height, 1, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_TILING_OPTIMAL,
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, pImage, pMem);
            hudImage = pImage.get(0); hudMem = pMem.get(0);
            hudView = Vulkan.createImageView(hudImage, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_ASPECT_COLOR_BIT, 1);

            int df = Vulkan.getDepthFormat();
            MemoryManager.createImage(width, height, 1, df, VK_IMAGE_TILING_OPTIMAL,
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, pImage, pMem);
            depthImage = pImage.get(0); depthMem = pMem.get(0);
            depthView = Vulkan.createImageView(depthImage, df, VK_IMAGE_ASPECT_DEPTH_BIT, 1);

            MemoryManager.createImage(width, height, 1, df, VK_IMAGE_TILING_OPTIMAL,
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, pImage, pMem);
            hudDepthImage = pImage.get(0); hudDepthMem = pMem.get(0);
            hudDepthView = Vulkan.createImageView(hudDepthImage, df, VK_IMAGE_ASPECT_DEPTH_BIT, 1);

            MemoryManager.createImage(width, height, 1, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_TILING_OPTIMAL,
                    VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, pImage, pMem);
            outImage = pImage.get(0); outMem = pMem.get(0);
            outView = Vulkan.createImageView(outImage, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_ASPECT_COLOR_BIT, 1);
        }
        worldInit = depthInit = hudInit = hudDepthInit = finalInit = false;
    }

    private static void destroyImages() {
        VkDevice device = Vulkan.getDevice();
        vkDeviceWaitIdle(device);
        for (long v : new long[] { worldView, depthView, hudView, hudDepthView, finalView, outView }) {
            vkDestroyImageView(device, v, null);
        }
        MemoryManager.freeImage(worldImage, worldMem);
        MemoryManager.freeImage(depthImage, depthMem);
        MemoryManager.freeImage(hudImage, hudMem);
        MemoryManager.freeImage(hudDepthImage, hudDepthMem);
        MemoryManager.freeImage(finalImage, finalMem);
        MemoryManager.freeImage(outImage, outMem);
        ready = false;
    }

    private static void createPipelineAndSync() {
        VkDevice device = Vulkan.getDevice();
        pipeline = new ComputePipeline("core/framegen.comp",
                new ComputePipeline.DescriptorBinding[] {
                        new ComputePipeline.DescriptorBinding(0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(3, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(4, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(5, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                }, 128, SLOTS);
        for (int i = 0; i < SLOTS; i++) sets[i] = pipeline.allocateDescriptorSet();

        linearSampler = sampler(VK_FILTER_LINEAR);
        nearestSampler = sampler(VK_FILTER_NEAREST);

        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo alloc = VkCommandBufferAllocateInfo.callocStack(stack);
            alloc.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO);
            alloc.commandPool(Vulkan.getCommandPool());
            alloc.level(VK_COMMAND_BUFFER_LEVEL_PRIMARY);
            alloc.commandBufferCount(SLOTS);
            PointerBuffer pBuffers = stack.callocPointer(SLOTS);
            if (vkAllocateCommandBuffers(device, alloc, pBuffers) != VK_SUCCESS) {
                throw new RuntimeException("Failed to allocate frame generation command buffers");
            }

            VkSemaphoreCreateInfo semInfo = VkSemaphoreCreateInfo.callocStack(stack);
            semInfo.sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.callocStack(stack);
            fenceInfo.sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            fenceInfo.flags(VK_FENCE_CREATE_SIGNALED_BIT);
            LongBuffer p = stack.mallocLong(1);
            for (int i = 0; i < SLOTS; i++) {
                cmds[i] = new VkCommandBuffer(pBuffers.get(i), device);
                vkCreateSemaphore(device, semInfo, null, p); acquireSem[i] = p.get(0);
                vkCreateSemaphore(device, semInfo, null, p); doneSem[i] = p.get(0);
                vkCreateFence(device, fenceInfo, null, p); fences[i] = p.get(0);
            }
        }
    }

    private static long sampler(int filter) {
        try (MemoryStack stack = stackPush()) {
            VkSamplerCreateInfo info = VkSamplerCreateInfo.callocStack(stack);
            info.sType(VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO);
            info.magFilter(filter);
            info.minFilter(filter);
            info.mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST);
            info.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            info.addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            info.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            info.maxLod(0.0f);
            LongBuffer p = stack.mallocLong(1);
            if (vkCreateSampler(Vulkan.getDevice(), info, null, p) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create frame generation sampler");
            }
            return p.get(0);
        }
    }

    private static void writeDescriptors(MemoryStack stack, long set) {
        long[] views = { worldView, depthView, hudView, hudDepthView, finalView };
        long[] samplers = { linearSampler, nearestSampler, linearSampler, nearestSampler, nearestSampler };
        VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.callocStack(6, stack);
        for (int i = 0; i < 5; i++) {
            VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.callocStack(1, stack);
            info.imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL).imageView(views[i]).sampler(samplers[i]);
            w.get(i).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(i)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(info);
        }
        VkDescriptorImageInfo.Buffer out = VkDescriptorImageInfo.callocStack(1, stack);
        out.imageLayout(VK_IMAGE_LAYOUT_GENERAL).imageView(outView);
        w.get(5).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(5)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).pImageInfo(out);
        vkUpdateDescriptorSets(Vulkan.getDevice(), w, null);
    }

    // ------------------------------------------------------------------ helpers

    private static int depthAspect() {
        int f = Vulkan.getDepthFormat();
        boolean stencil = f == VK_FORMAT_D24_UNORM_S8_UINT || f == VK_FORMAT_D32_SFLOAT_S8_UINT
                || f == VK_FORMAT_D16_UNORM_S8_UINT;
        return stencil ? VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT : VK_IMAGE_ASPECT_DEPTH_BIT;
    }

    private static void barrier(VkImageMemoryBarrier b, long image, int aspect, int oldLayout, int newLayout,
                                int srcAccess, int dstAccess) {
        b.sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER);
        b.oldLayout(oldLayout);
        b.newLayout(newLayout);
        b.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        b.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        b.image(image);
        b.subresourceRange().aspectMask(aspect).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
        b.srcAccessMask(srcAccess);
        b.dstAccessMask(dstAccess);
    }

    private static void copy(MemoryStack stack, VkCommandBuffer cb, long src, long dst, int aspect) {
        VkImageCopy.Buffer region = VkImageCopy.callocStack(1, stack);
        region.srcSubresource().aspectMask(aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.dstSubresource().aspectMask(aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.extent().set(width, height, 1);
        vkCmdCopyImage(cb, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
    }
}
