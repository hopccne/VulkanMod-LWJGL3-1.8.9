package net.vulkanmod.vulkan.framegen;

import net.vulkanmod.Initializer;
import net.vulkanmod.config.VulkanModConfig;
import net.vulkanmod.vulkan.Drawer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.compute.ComputePipeline;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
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
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Frame generation: one extra frame between every two real ones.
 *
 * <p>The generated frame is the last real frame reprojected to the camera half way between that
 * frame and the next. Both cameras are exact: the next frame's camera is computed from real input
 * at the start of that frame, so nothing is predicted and no real frame is held back.
 *
 * <p><b>Geometry</b> (framegen.comp). The source of every output pixel lies on a fixed line,
 * n(d) = x' + d·k, parametrised by the source depth itself; it is found by secant steps (one depth
 * read each), with a certificate on tile minimum depths that no nearer surface was missed.
 *
 * <p><b>Captures.</b> A (world before the hand: colour and depth) and B (before the HUD: colour and
 * depth) are copies; at the end of the frame one compute pass (framegen_resolve.comp) reads the
 * finished image where it is and classifies every pixel for the generated frame (world, hand, opaque
 * HUD, inverted crosshair, multiplicative overlay), and computes the tile minimum depths.
 *
 * <p><b>Timing.</b> The extra frame is made as soon as the next frame's camera is known, so on the
 * GPU it runs right behind the last real frame. A presenter thread issues every present (real and
 * generated, in display order) and shows the generated one half a real period after the real frame
 * finished on the GPU (known from an empty submission's fence right behind it).
 *
 * <p><b>Latency.</b> The input is read again right after the CPU waited for the GPU at the start of a
 * frame, and the time from the input read to the frame finishing on the GPU is measured for real and
 * generated frames (also with frame generation off).
 */
public final class FrameGen {

    private FrameGen() {}

    /**
     * Guards the queues and the swapchain, which the presenter thread uses too. Held only around calls
     * that do not block (submits, presents, acquires with a zero timeout, waits for idle).
     */
    public static final ReentrantLock QUEUE_LOCK = new ReentrantLock();

    public static final int MAX_MULTIPLIER = 4;
    /** Three per generated frame of a real one: the GPU and the presenter may still hold the older ones. */
    private static final int SLOTS = 3 * (MAX_MULTIPLIER - 1);
    /** ainv rows (48), c (16), size (8), flags and iterations (8). */
    private static final int PUSH_SIZE = 80;
    /** forward matrix (64), size (8), tiles (8), pass (4), padded. */
    private static final int FORWARD_PUSH_SIZE = 96;
    private static final int ITERATIONS = 8;
    private static final int MAX_FRAMES = 8;
    private static final int MARKERS = 6;

    private static final int F_TINT = 1, F_SWAP_RB = 4;

    // GPU resources
    private static volatile boolean failed;
    private static boolean ready;
    private static int width, height;
    private static boolean direct;
    private static long worldImage, worldMem, worldView;
    private static long depthImage, depthMem, depthView;
    private static long overlayImage, overlayMem, overlayView;
    private static long outImage, outMem, outView;
    /** MGL-EPT: per 8x8 block (mT, MT, interface, torsion); per destination block the arrival bound and winner. */
    private static long boundImage, boundMem, boundView, arrMinImage, arrMinMem, arrMinView, arrIdImage, arrIdMem, arrIdView;
    private static boolean arrInit;
    /** Per 8x8 tile of the last real frame's depth: least squares plane and residual (MGL-Fast regime 0). */
    private static long planeImage, planeMem, planeView;
    private static int tilesX, tilesY;
    /** Capture images are in SHADER_READ_ONLY_OPTIMAL, overlay/tile/min in GENERAL, once written. */
    private static boolean capInit, minInit;
    private static long linearSampler, nearestSampler;
    private static ComputePipeline pipeline, prepPipeline, forwardPipeline;
    private static long forwardSet;
    private static final long[] sets = new long[SLOTS];
    private static final long[] prepSets = new long[MAX_FRAMES];
    private static final VkCommandBuffer[] cmds = new VkCommandBuffer[SLOTS];
    private static final long[] acquireSem = new long[SLOTS], doneSem = new long[SLOTS], fences = new long[SLOTS];
    private static final AtomicIntegerArray slotBusy = new AtomicIntegerArray(SLOTS);
    private static int slot = 0;
    private static boolean syncCreated;

    // Per frame state
    private static final Camera prev = new Camera(), cur = new Camera();
    private static boolean prevValid;
    private static boolean capturedWorld, capturedHud, capturedFinal;
    private static boolean pending;

    // GPU timings: per slot 2 for the generated frame, per frame index 2 per capture spot
    private static long queryPool;
    private static double tsPeriodNs;
    private static final boolean[][] stamped = new boolean[MAX_FRAMES][3];

    // Statistics
    private static int genCount, realCount, skippedBusy, skippedImage;
    private static long captureNs, captureN, copyNs;
    private static final AtomicLong genGpuNs = new AtomicLong(), genGpuN = new AtomicLong(),
            offsetNs = new AtomicLong(), offsetN = new AtomicLong(),
            realLatNs = new AtomicLong(), realLatN = new AtomicLong(),
            genLatNs = new AtomicLong(), genLatN = new AtomicLong();
    private static long secondStart = 0;
    private static int genPerSecond, realPerSecond;

    /** Camera of a real frame: projection, camera-only modelview and the base it is relative to. */
    private static final class Camera {
        final Matrix4d proj = new Matrix4d(), view = new Matrix4d();
        double x, y, z;
        boolean valid;
        long inputTime;
        /** When the camera was made (System.nanoTime), and the view pitch it was made with (degrees). */
        long time;
        float pitch;

        void set(Matrix4f p, Matrix4f v, double x, double y, double z) {
            proj.set(p);
            view.set(v);
            this.x = x; this.y = y; this.z = z;
            valid = true;
        }

        void copy(Camera o) {
            proj.set(o.proj); view.set(o.view);
            x = o.x; y = o.y; z = o.z; valid = o.valid; inputTime = o.inputTime; time = o.time; pitch = o.pitch;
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

    /** Frames shown per real frame: 2 = MGL-Fast, 3 or 4 = MGL-Fast Multi-Frame. */
    public static int multiplier() {
        return Math.max(2, Math.min(MAX_MULTIPLIER, VulkanModConfig.FRAME_GEN_MODE.number));
    }

    public static int generatedPerSecond() { return genPerSecond; }

    public static int realPerSecond() { return realPerSecond; }

    // ------------------------------------------------------------------ input

    private static volatile long lastInputPoll;
    private static long frameInputTime;

    /** Minecraft read the input (Display.update, right after the frame was submitted). */
    public static void inputPolled() {
        lastInputPoll = System.nanoTime();
    }

    /**
     * Start of a frame, right after the CPU waited for the GPU and before anything is recorded: reads
     * the input again, so that the frame's camera is made from the newest input. Same as Minecraft
     * reading it a little later at the same point between frames.
     */
    public static void lateInput() {
        if (!VulkanModConfig.LATE_INPUT.value) return;
        org.lwjgl.opengl.Display.pollInputLate();
        lastInputPoll = System.nanoTime();
    }

    // ------------------------------------------------------------------ frame hooks

    /** Start of a real frame, after its swapchain image is acquired and its frame fence waited. */
    public static void onFrameStart() {
        // The option changed: the swapchain (usage) and depth buffers need recreating. Compared with the
        // same predicate the swapchain was created with, or a failure would recreate every frame.
        if (wanted() != Vulkan.isFrameGenConfigured()) Drawer.shouldRecreate = true;
        readCaptureTimings();
        capturedWorld = false;
        capturedHud = false;
        capturedFinal = false;
        cur.valid = false;
        frameInputTime = 0;
        pending = active() && prevValid;
    }

    /**
     * The camera of the real frame being recorded, known before any of its geometry is drawn. The
     * generated frame between the last real frame and this one is made here; the presenter decides
     * when it is shown.
     */
    public static void onCamera(Matrix4f proj, Matrix4f view, double x, double y, double z) {
        if (frameInputTime == 0) frameInputTime = lastInputPoll;
        if (!active() || cur.valid || proj == null || view == null) return;
        cur.set(proj, view, x, y, z);
        cur.inputTime = frameInputTime;
        cur.time = System.nanoTime();
        Entity e0 = MinecraftClient.getInstance().getCameraEntity();
        cur.pitch = e0 != null ? e0.pitch : 0f;
        if (!pending || !prev.valid) return;
        pending = false;
        int m = multiplier();
        if (warpEnabled()) {
            // Frame warp: the frames in between are made as late as possible, each from the newest input
            // (tick(), called while this frame is recorded; at the latest before it is submitted).
            warpM = m;
            warpNext = 1;
            warpSeqA = realSubmitted;
            return;
        }
        try {
            for (int i = 1; i < m; i++) {
                double a = (double) i / m;
                long pose = prev.inputTime != 0 && cur.inputTime != 0
                        ? prev.inputTime + Math.round(a * (cur.inputTime - prev.inputTime)) : 0L;
                generate(prev, cur, a, pose, a);
            }
        } catch (RuntimeException e) {
            failed = true;
            Initializer.LOGGER.error("[FrameGen] disabled after an error", e);
        }
    }

    /** After the real frame was submitted and its present issued or handed to the presenter. */
    public static void onRealPresent() {
        long now = System.nanoTime();
        prevValid = active() && capturedWorld && capturedHud && capturedFinal && cur.valid;
        if (prevValid) prev.copy(cur);

        realCount++;
        if (now - secondStart >= 1_000_000_000L) {
            if (active()) logStats();
            else if (realLatN.get() > 0) Initializer.LOGGER.info("[FrameGen] off: real=" + realCount + " | " + latencyText());
            genPerSecond = genCount;
            realPerSecond = realCount;
            genCount = 0;
            realCount = 0;
            skippedBusy = 0;
            skippedImage = 0;
            secondStart = now;
        }
    }

    private static String latencyText() {
        long rn = realLatN.getAndSet(0), rs = realLatNs.getAndSet(0), gn = genLatN.getAndSet(0), gs = genLatNs.getAndSet(0);
        return String.format("latency input→frame done: real %.1f ms, generated %.1f ms, all shown %.1f ms (late input %s)",
                rn > 0 ? rs / 1e6 / rn : 0.0, gn > 0 ? gs / 1e6 / gn : 0.0,
                rn + gn > 0 ? (rs + gs) / 1e6 / (rn + gn) : 0.0, VulkanModConfig.LATE_INPUT.value ? "on" : "off");
    }

    private static void logStats() {
        long gN = genGpuN.getAndSet(0), gNs = genGpuNs.getAndSet(0);
        long oN = offsetN.getAndSet(0), oNs = offsetNs.getAndSet(0);
        Presenter pr = presenterThread;
        Initializer.LOGGER.info(String.format(
                "[FrameGen] real=%d generated=%d skipped(slot/image)=%d/%d | gpu: frame=%.1fms capture=%.2fms (copy A %.2f) generate=%.2fms"
                        + " | generated shown at %.0f%% of their slot (target 50%%) | images=%d %s",
                realCount, genCount, skippedBusy, skippedImage,
                pr != null ? pr.period / 1e6 : 0.0,
                captureN > 0 ? captureNs / 1e6 / captureN : 0.0,
                captureN > 0 ? copyNs / 1e6 / captureN : 0.0,
                gN > 0 ? gNs / 1e6 / gN : 0.0,
                oN > 0 && pr != null && pr.period > 0 ? 100.0 * oNs / oN / pr.period : 0.0,
                Vulkan.getSwapChainImages().size(), direct ? "direct" : "copy") + " | " + latencyText()
                + " | mode=" + multiplier() + "x | frame warp " + (warpEnabled() ? "on, real frames turned=" + latched : "off")
                + (pr != null ? " | " + pr.pacingText : ""));
        latched = 0;
        captureNs = 0;
        captureN = 0;
        copyNs = 0;
    }

    /** The swapchain is being recreated: nothing captured so far matches the new one. */
    public static void invalidate() {
        prevValid = false;
        pending = false;
        warpNext = warpM = 0;
    }

    // ------------------------------------------------------------------ captures (inside the real frame)

    /** Whether there is something to capture at this point (the caller ends the render pass for it). */
    public static boolean canCapture(boolean hud) {
        if (!active() || !ensureResources()) return false;
        if (hud) {
            // Point B needs no copy: the end of the frame is compared with A directly (see captureFinal).
            if (capturedWorld) capturedHud = true;
            return false;
        }
        return !capturedWorld;
    }

    /**
     * Records the copy of point A (the world, before the hand: colour and depth) into the real frame's
     * command buffer, the only copy a real frame makes. The render pass is not active: the caller ended
     * it and resumes it after.
     */
    public static void capture(VkCommandBuffer cb, int imageIndex, boolean hud) {
        if (hud) return;
        stamp(cb, 0, true);
        copyColorDepth(cb, imageIndex, worldImage, depthImage);
        stamp(cb, 0, false);
        capturedWorld = true;
    }

    private static void copyColorDepth(VkCommandBuffer cb, int imageIndex, long colorDst, long depthDst) {
        long color = Vulkan.getSwapChainImages().get(imageIndex);
        long depth = Vulkan.getDepthImage(imageIndex);
        int da = depthAspect();
        int dstOld = capInit ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED;

        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer pre = VkImageMemoryBarrier.callocStack(4, stack);
            barrier(pre.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            barrier(pre.get(1), depth, da, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            barrier(pre.get(2), colorDst, VK_IMAGE_ASPECT_COLOR_BIT, dstOld,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier(pre.get(3), depthDst, da, dstOld,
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
        // Each capture image is written once per frame before anything reads it; after the first frame all
        // four have been written (A before B), so from then on they are in SHADER_READ_ONLY.
        capInit = true;
    }

    /**
     * After the render pass ended: classifies every pixel of the finished image for the generated frame
     * and computes the tile minimum depths, reading the swapchain image where it is (no copy). Without a
     * point B (the HUD hidden with F1) the end of the frame stands in for it.
     */
    public static void captureFinal(VkCommandBuffer cb, int imageIndex) {
        // The frame in between was not made while this frame was recorded: last chance, before this one
        // is submitted (it must reach the presenter first).
        while (warpNext < warpM) makeWarp();
        if (!capturedWorld || !active()) return;
        int f = Drawer.getCurrentFrame();
        if (f >= MAX_FRAMES) return;
        stamp(cb, 2, true);
        // The finished image is compared with A, the world before the hand: whatever differs (hand, GUI,
        // full screen overlays) is attached to the screen, and A is the reprojection's source, so no
        // second copy (B) is needed and the hand never smears into the world.
        capturedHud = true;
        long color = Vulkan.getSwapChainImages().get(imageIndex);
        long colorView = Vulkan.getSwapChainImageViews().get(imageIndex);
        try (MemoryStack stack = stackPush()) {
            long[] outs = { overlayImage, boundImage, planeImage };
            VkImageMemoryBarrier.Buffer pre = VkImageMemoryBarrier.callocStack(1 + outs.length, stack);
            barrier(pre.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            int old = minInit ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_UNDEFINED;
            for (int i = 0; i < outs.length; i++) {
                barrier(pre.get(1 + i), outs[i], VK_IMAGE_ASPECT_COLOR_BIT, old, VK_IMAGE_LAYOUT_GENERAL,
                        VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            }
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, pre);
            minInit = true;

            // MGL-EPT preparation: the 5 point stencil per 8x8 block (plane, bounds, interface flag) and the
            // overlay classes of the interface blocks only.
            writePrepDescriptors(stack, f, colorView);
            ByteBuffer pc = stack.calloc(16);
            vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, prepPipeline.getPipeline());
            vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, prepPipeline.getPipelineLayout(),
                    0, stack.longs(prepSets[f]), null);
            pc.putInt(0, width).putInt(4, height).putInt(8, isBgra() ? 1 : 0);
            vkCmdPushConstants(cb, prepPipeline.getPipelineLayout(), VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            vkCmdDispatch(cb, tilesX, tilesY, 1);

            if (!latch(stack, cb, f, color, colorView)) {
                VkImageMemoryBarrier.Buffer post = VkImageMemoryBarrier.callocStack(1, stack);
                barrier(post.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_SHADER_READ_BIT, 0);
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                        0, null, null, post);
            }
        }
        stamp(cb, 2, false);
        capturedFinal = true;
    }

    private static boolean isBgra() {
        int f = Vulkan.getSwapChainImageFormat();
        return f == VK_FORMAT_B8G8R8A8_UNORM || f == VK_FORMAT_B8G8R8A8_SRGB;
    }

    private static void computeWriteToRead(MemoryStack stack, VkCommandBuffer cb) {
        VkMemoryBarrier.Buffer wr = VkMemoryBarrier.callocStack(1, stack);
        wr.sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER);
        wr.srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
        wr.dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
        vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, wr, null, null);
    }


    // ------------------------------------------------------------------ frame warp (newest input)

    /** Before the frame in between is due, the time its reprojection needs (input read to on screen). */
    private static final long WARP_LEAD_NS = 3_000_000L;
    /** Below this a frame is not turned (degrees). */
    private static final double WARP_MIN_DEG = 0.01;
    /** Position is extrapolated at most this far past the last real camera. */
    private static final long EXTRAPOLATE_MAX_NS = 50_000_000L;

    /** Frames in between owed for the real frame being recorded: warpNext .. warpM − 1 (phase m/M). */
    private static int warpNext, warpM;
    /** The real frame it follows (number of its marker), and the last real frame known finished. */
    private static long warpSeqA, realSubmitted;
    private static volatile long realDoneSeq, realDoneTime;
    private static final Camera target = new Camera();
    private static final long[] latchSets = new long[MAX_FRAMES];

    public static boolean warpEnabled() {
        return VulkanModConfig.FRAME_WARP.value;
    }

    /**
     * Called often on the client thread while a real frame is recorded (draw calls). When the frame in
     * between is almost due, reads the input and makes it then, so that it shows the newest camera.
     */
    public static void tick() {
        if (warpNext >= warpM || realDoneSeq < warpSeqA) return;
        Presenter pr = presenterThread;
        long period = pr != null ? pr.period : 16_666_666L;
        if (System.nanoTime() < realDoneTime + period * warpNext / warpM - WARP_LEAD_NS) return;
        makeWarp();
    }

    /** The next frame in between: the last real frame reprojected to the camera of the newest input. */
    private static void makeWarp() {
        double phase = (double) warpNext / warpM;
        if (++warpNext >= warpM) warpNext = warpM = 0;
        if (!active() || !prev.valid || !cur.valid) return;
        org.lwjgl.opengl.Display.pollInputLate();
        long now = System.nanoTime();
        newestCamera(now);
        try {
            generate(prev, target, 1.0, now, phase);
        } catch (RuntimeException e) {
            failed = true;
            Initializer.LOGGER.error("[FrameGen] disabled after an error", e);
        }
    }

    /**
     * {@link #target} = the camera of the real frame being recorded, turned by the mouse movement read
     * since (the same arithmetic Minecraft applies at the start of the next frame) and moved by its
     * velocity for the time elapsed. Returns the turn in degrees (yaw, pitch).
     */
    private static double[] newestCamera(long now) {
        target.copy(cur);
        double[] d = lookDelta();
        if (d[0] != 0 || d[1] != 0) {
            double p = cur.pitch;
            double pNew = Math.max(-90.0, Math.min(90.0, p + d[1]));
            // view = Rx(pitch)·Ry(yaw + 180)·…: turn about the world's vertical, then set the new pitch.
            Matrix4d turn = new Matrix4d().rotateX(Math.toRadians(pNew)).rotateY(Math.toRadians(d[0]))
                    .rotateX(Math.toRadians(-p));
            target.view.set(turn.mul(cur.view, new Matrix4d()));
            d[1] = pNew - p;
        }
        if (prev.valid && cur.time > prev.time) {
            double k = (double) Math.min(now - cur.time, EXTRAPOLATE_MAX_NS) / (cur.time - prev.time);
            target.x = cur.x + (cur.x - prev.x) * k;
            target.y = cur.y + (cur.y - prev.y) * k;
            target.z = cur.z + (cur.z - prev.z) * k;
        }
        target.inputTime = now;
        return d;
    }

    /** Mouse movement not yet applied by Minecraft, as (yaw, pitch) degrees (GameRenderer's arithmetic). */
    private static double[] lookDelta() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || !mc.focused || mc.options.smoothCameraEnabled || mc.options.perspective != 0
                || !org.lwjgl.input.Mouse.isGrabbed()) return new double[2];
        float f = mc.options.sensitivity * 0.6f + 0.2f;
        float f1 = f * f * f * 8.0f;
        int invert = mc.options.invertYMouse ? -1 : 1;
        double yaw = org.lwjgl.input.Mouse.peekDX() * f1 * 0.15;
        double pitch = -org.lwjgl.input.Mouse.peekDY() * f1 * invert * 0.15;
        return new double[] { yaw, pitch };
    }

    /**
     * Late latch: right before the real frame's commands end, turns the finished frame to the newest
     * input, in place. Returns false when nothing was recorded (the caller restores the present layout).
     */
    private static boolean latch(MemoryStack stack, VkCommandBuffer cb, int f, long color, long colorView) {
        if (!warpEnabled() || !cur.valid || pipeline == null) return false;
        org.lwjgl.opengl.Display.pollInputLate();
        long now = System.nanoTime();
        double[] d = newestCamera(now);
        double moved = Math.abs(target.x - cur.x) + Math.abs(target.y - cur.y) + Math.abs(target.z - cur.z);
        if (Math.abs(d[0]) < WARP_MIN_DEG && Math.abs(d[1]) < WARP_MIN_DEG && moved < 1.0e-3) return false;
        frameInputTime = now;

        computeWriteToRead(stack, cb);           // the block descriptors of the preparation
        recordForward(stack, cb, forwardMatrix(cur, target, 1.0));
        writeDescriptors(stack, latchSets[f], direct ? colorView : outView);
        VkImageMemoryBarrier.Buffer pre = VkImageMemoryBarrier.callocStack(1, stack);
        if (direct) {
            barrier(pre.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_IMAGE_LAYOUT_GENERAL, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
        } else {
            barrier(pre.get(0), outImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_GENERAL, VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
        }
        vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, pre);

        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.getPipeline());
        vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.getPipelineLayout(),
                0, stack.longs(latchSets[f]), null);
        ByteBuffer pc = stack.calloc(PUSH_SIZE);
        if (!putLineConstants(forwardMatrix(cur, target, 1.0), pc)) {
            pc.putFloat(0, 1f).putFloat(20, 1f).putFloat(40, 1f);
        }
        pc.putInt(64, width).putInt(68, height);
        pc.putInt(72, shaderFlags() & ~F_TINT).putInt(76, ITERATIONS);
        vkCmdPushConstants(cb, pipeline.getPipelineLayout(), VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
        vkCmdDispatch(cb, (width + 7) / 8, (height + 7) / 8, 1);

        if (direct) {
            VkImageMemoryBarrier.Buffer post = VkImageMemoryBarrier.callocStack(1, stack);
            barrier(post.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL,
                    VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_SHADER_WRITE_BIT, 0);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    0, null, null, post);
        } else {
            VkImageMemoryBarrier.Buffer mid = VkImageMemoryBarrier.callocStack(2, stack);
            barrier(mid.get(0), outImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            barrier(mid.get(1), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, mid);
            copy(stack, cb, outImage, color, VK_IMAGE_ASPECT_COLOR_BIT);
            VkImageMemoryBarrier.Buffer post = VkImageMemoryBarrier.callocStack(1, stack);
            barrier(post.get(0), color, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_TRANSFER_WRITE_BIT, 0);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    0, null, null, post);
        }
        latched++;
        return true;
    }

    private static int latched;

    // ------------------------------------------------------------------ the generated frame

    /** Reprojects the last real frame (camera from) to camera to (alpha of the way) and queues it. */
    private static void generate(Camera from, Camera to, double alpha, long pose, double phase) {
        if (!ready || failed) return;
        VkDevice device = Vulkan.getDevice();
        int s = slot;

        // The slot's previous frame not shown yet means the GPU or the display is behind: skip, never wait.
        if (slotBusy.get(s) != 0 || vkGetFenceStatus(device, fences[s]) != VK_SUCCESS) {
            skippedBusy++;
            return;
        }

        try (MemoryStack stack = stackPush()) {
            IntBuffer pIndex = stack.mallocInt(1);
            int res;
            QUEUE_LOCK.lock();
            try {
                res = vkAcquireNextImageKHR(device, Vulkan.getSwapChain(), 0L, acquireSem[s], VK_NULL_HANDLE, pIndex);
            } finally {
                QUEUE_LOCK.unlock();
            }
            if (res == VK_ERROR_OUT_OF_DATE_KHR) {
                Drawer.shouldRecreate = true;
                return;
            }
            if (res != VK_SUCCESS && res != VK_SUBOPTIMAL_KHR) {
                skippedImage++;          // no free image right now (NOT_READY / TIMEOUT)
                return;
            }
            int image = pIndex.get(0);
            long swapImage = Vulkan.getSwapChainImages().get(image);
            long swapView = Vulkan.getSwapChainImageViews().get(image);

            writeDescriptors(stack, sets[s], direct ? swapView : outView);

            VkCommandBuffer cmd = cmds[s];
            vkResetCommandBuffer(cmd, 0);
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.callocStack(stack);
            begin.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO);
            begin.flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            vkBeginCommandBuffer(cmd, begin);

            if (queryPool != 0) {
                vkCmdResetQueryPool(cmd, queryPool, 2 * s, 2);
                vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, 2 * s);
            }

            // The captures were written by an earlier submission on this queue. The target goes to GENERAL
            // from the stage the acquire semaphore is waited at.
            VkMemoryBarrier.Buffer mem = VkMemoryBarrier.callocStack(1, stack);
            mem.sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER);
            mem.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            mem.dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            VkImageMemoryBarrier.Buffer toGeneral = VkImageMemoryBarrier.callocStack(1, stack);
            barrier(toGeneral.get(0), direct ? swapImage : outImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_GENERAL, direct ? 0 : VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, mem, null, toGeneral);

            // MGL-EPT dual transport: the real frame's blocks projected forward to this camera.
            recordForward(stack, cmd, forwardMatrix(from, to, alpha));

            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.getPipeline());
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.getPipelineLayout(),
                    0, stack.longs(sets[s]), null);
            ByteBuffer pc = stack.calloc(PUSH_SIZE);
            if (!putLineConstants(forwardMatrix(from, to, alpha), pc)) {
                // Degenerate camera: show the last real frame unchanged (identity, no parallax).
                pc.putFloat(0, 1f).putFloat(20, 1f).putFloat(40, 1f);
            }
            pc.putInt(64, width).putInt(68, height);
            pc.putInt(72, shaderFlags()).putInt(76, ITERATIONS);
            vkCmdPushConstants(cmd, pipeline.getPipelineLayout(), VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1);

            if (direct) {
                VkImageMemoryBarrier.Buffer toPresent = VkImageMemoryBarrier.callocStack(1, stack);
                barrier(toPresent.get(0), swapImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL,
                        VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_SHADER_WRITE_BIT, 0);
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                        0, null, null, toPresent);
            } else {
                VkImageMemoryBarrier.Buffer toCopy = VkImageMemoryBarrier.callocStack(1, stack);
                barrier(toCopy.get(0), outImage, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL,
                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        0, null, null, toCopy);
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
            }

            if (queryPool != 0) {
                vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, 2 * s + 1);
            }
            vkEndCommandBuffer(cmd);

            VkSubmitInfo submit = VkSubmitInfo.callocStack(stack);
            submit.sType(VK_STRUCTURE_TYPE_SUBMIT_INFO);
            submit.waitSemaphoreCount(1);
            submit.pWaitSemaphores(stack.longs(acquireSem[s]));
            submit.pWaitDstStageMask(stack.ints(direct ? VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT : VK_PIPELINE_STAGE_TRANSFER_BIT));
            submit.pCommandBuffers(stack.pointers(cmd));
            submit.pSignalSemaphores(stack.longs(doneSem[s]));
            vkResetFences(device, stack.longs(fences[s]));
            int submitRes;
            QUEUE_LOCK.lock();
            try {
                submitRes = vkQueueSubmit(Vulkan.getGraphicsQueue(), submit, fences[s]);
            } finally {
                QUEUE_LOCK.unlock();
            }
            if (submitRes != VK_SUCCESS) {
                throw new RuntimeException("Failed to submit the generated frame");
            }

            slotBusy.set(s, 1);
            Presentation gp = new Presentation(true, s, -1, image, Vulkan.getSwapChain(), doneSem[s], 0L, true, pose);
            gp.phase = phase;
            enqueue(gp);
        }
        slot = (s + 1) % SLOTS;
        genCount++;
    }

    private static int shaderFlags() {
        int flags = VulkanModConfig.FRAME_GEN_TINT.value ? F_TINT : 0;
        // The captures are bitwise copies of the swapchain read as RGBA: stored bitwise again they are right;
        // stored through a view of a BGRA swapchain they must be swapped back.
        if (direct && isBgra()) flags |= F_SWAP_RB;
        return flags;
    }

    /**
     * The constants of the 1D search (see the shader): rows of A^-1 and c = A^-1·b. A holds the forward map
     * M's rows x, y, w over the columns n_x, n_y, 1; b is M's depth column.
     */
    private static boolean putLineConstants(Matrix4d f, ByteBuffer pc) {
        // JOML: f.mCR is column C, row R.
        Matrix3d a = new Matrix3d(
                f.m00(), f.m01(), f.m03(),
                f.m10(), f.m11(), f.m13(),
                f.m30(), f.m31(), f.m33());
        if (Math.abs(a.determinant()) < 1.0e-12) return false;
        a.invert();
        Vector3d c = a.transform(new Vector3d(f.m20(), f.m21(), f.m23()));
        for (int r = 0; r < 3; r++) {
            pc.putFloat(16 * r, (float) a.get(0, r)).putFloat(16 * r + 4, (float) a.get(1, r))
                    .putFloat(16 * r + 8, (float) a.get(2, r)).putFloat(16 * r + 12, 0f);
        }
        pc.putFloat(48, (float) c.x).putFloat(52, (float) c.y).putFloat(56, (float) c.z).putFloat(60, 0f);
        return true;
    }

    /**
     * Source clip of the last real frame (ndc.xy, Vulkan depth, 1) to clip of the generated frame.
     *
     * <p>Each camera maps base-relative coordinates to eye space (view) and then to clip (proj). With
     * D = V_A · T(base_B − base_A) · V_B⁻¹ the motion of the eye from A to B in A's eye space, the
     * generated eye is the fraction alpha of it: rotation by slerp, translation scaled. The projection
     * is interpolated too (the FOV changes while sprinting). Depth uses the same GL→Vulkan remap
     * (z' = (z + w) / 2) as the renderer.
     */
    private static Matrix4d forwardMatrix(Camera a, Camera b, double alpha) {
        Matrix4d viewBInv = new Matrix4d(b.view).invert();
        Matrix4d d = new Matrix4d(a.view)
                .translate(b.x - a.x, b.y - a.y, b.z - a.z)
                .mul(viewBInv);

        Quaterniond q = new Quaterniond().setFromUnnormalized(d.get3x3(new Matrix3d()));
        Quaterniond qh = new Quaterniond().slerp(q, alpha);
        Vector3d t = d.getTranslation(new Vector3d()).mul(alpha);
        Matrix4d half = new Matrix4d().translation(t).rotate(qh);

        Matrix4d projG = new Matrix4d(a.proj).lerp(b.proj, alpha);
        // column-major: z' = 0.5 z + 0.5 w
        Matrix4d remap = new Matrix4d(1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0.5, 0, 0, 0, 0.5, 1);
        Matrix4d remapInv = new Matrix4d(remap).invert();

        return remap.mul(projG, new Matrix4d())
                .mul(new Matrix4d(half).invert())
                .mul(new Matrix4d(a.proj).invert())
                .mul(remapInv);
    }

    // ------------------------------------------------------------------ presenter thread

    /**
     * A present in display order: a real frame (with the marker fence that tells when it finished) or a
     * generated one. present = false: a real frame presented by the renderer itself (frame generation
     * off); the entry only times it. frameSlot: the real frame's frame-in-flight index (its semaphore).
     */
    private static final class Presentation {
        final boolean generated, present;
        final int slot, frameSlot, image;
        final long swapchain, semaphore, marker, poseTime;
        /** Real frames with a marker: their number, published by the presenter once they finished. */
        long seq;
        /** Generated frames: where between two real frames they are shown (m/M). */
        double phase;

        Presentation(boolean generated, int slot, int frameSlot, int image, long swapchain, long semaphore, long marker,
                     boolean present, long poseTime) {
            this.generated = generated; this.slot = slot; this.frameSlot = frameSlot; this.image = image;
            this.swapchain = swapchain; this.semaphore = semaphore; this.marker = marker; this.present = present;
            this.poseTime = poseTime;
        }
    }

    private static volatile Presenter presenterThread;
    private static final AtomicInteger queued = new AtomicInteger(), queuedPresents = new AtomicInteger();
    private static final ArrayBlockingQueue<Long> freeMarkers = new ArrayBlockingQueue<>(MARKERS);
    /** Per frame-in-flight index: a present waiting on its render-finished semaphore was not issued yet. */
    private static final AtomicIntegerArray presentPending = new AtomicIntegerArray(MAX_FRAMES);
    private static boolean markersCreated;

    private static void enqueue(Presentation p) {
        queued.incrementAndGet();
        if (p.present) queuedPresents.incrementAndGet();
        presenter().queue.add(p);
    }

    /**
     * Hands a real frame's present to the presenter thread, so that presents reach the queue in display
     * order. Called right after the frame was submitted. Returns false when the caller should present.
     */
    public static boolean deferRealPresent(int image, long swapchain, long semaphore, int frameSlot) {
        boolean fg = active() && pipeline != null;
        if (!fg) drainPresenter();
        ensureMarkers();
        Long marker = freeMarkers.poll();
        if (marker != null) {
            // Signals when everything submitted so far, the real frame included, has finished.
            QUEUE_LOCK.lock();
            try {
                if (nvkQueueSubmit(Vulkan.getGraphicsQueue(), 0, NULL, marker) != VK_SUCCESS) {
                    freeMarkers.add(marker);
                    marker = null;
                }
            } finally {
                QUEUE_LOCK.unlock();
            }
        }
        if (!fg && marker == null) return false;
        if (fg && frameSlot < MAX_FRAMES) presentPending.set(frameSlot, 1);
        Presentation p = new Presentation(false, -1, frameSlot, image, swapchain, semaphore, marker != null ? marker : 0L, fg, frameInputTime);
        if (marker != null) p.seq = ++realSubmitted;
        enqueue(p);
        return fg;
    }

    /**
     * Before a frame signals its render-finished semaphore again: the present that waits on the previous
     * signal must have been issued (a binary semaphore cannot be signalled twice).
     */
    public static void awaitSemaphoreFree(int frameSlot) {
        if (frameSlot >= MAX_FRAMES) return;
        long end = System.nanoTime() + 2_000_000_000L;
        while (presentPending.get(frameSlot) != 0 && System.nanoTime() < end) LockSupport.parkNanos(50_000L);
    }

    /** Waits until every queued present has been issued (before the swapchain is recreated). */
    public static void drainPresenter() {
        if (presenterThread == null) return;
        long end = System.nanoTime() + 2_000_000_000L;
        while (queuedPresents.get() > 0 && System.nanoTime() < end) LockSupport.parkNanos(100_000L);
    }

    private static void ensureMarkers() {
        if (markersCreated) return;
        markersCreated = true;
        try (MemoryStack stack = stackPush()) {
            VkFenceCreateInfo info = VkFenceCreateInfo.callocStack(stack);
            info.sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            LongBuffer p = stack.mallocLong(1);
            for (int i = 0; i < MARKERS; i++) {
                if (vkCreateFence(Vulkan.getDevice(), info, null, p) == VK_SUCCESS) freeMarkers.add(p.get(0));
            }
        }
    }

    private static Presenter presenter() {
        if (presenterThread == null) {
            presenterThread = new Presenter();
            presenterThread.start();
        }
        return presenterThread;
    }

    private static final class Presenter extends Thread {
        final LinkedBlockingQueue<Presentation> queue = new LinkedBlockingQueue<>();
        /** Median interval between real frames finishing on the GPU. */
        volatile long period = 16_666_666L;
        private long lastRealDone;
        private final long[] intervals = new long[9];
        private int intervalCount;
        /** The next real frame finished while generated frames were still waiting: they go out at once. */
        private boolean collapsing;
        /** When the last frame meant to be seen reached the screen (or its present was issued). */
        private long lastShown;
        /** Intervals between frames meant to be seen, this second; summarised into {@link #pacingText}. */
        private final long[] shown = new long[1024];
        private int shownN, collapsedN;
        private long secondStart;
        volatile String pacingText = "";

        /** Whether the next real frame in the queue has already finished on the GPU. */
        private boolean nextRealDone(VkDevice device) {
            for (Presentation q : queue) {
                if (!q.generated) return q.marker != 0 && vkGetFenceStatus(device, q.marker) == VK_SUCCESS;
            }
            return false;
        }

        private void shownAt(long t) {
            if (lastShown != 0 && shownN < shown.length) shown[shownN++] = t - lastShown;
            lastShown = t;
            if (secondStart == 0) secondStart = t;
            if (t - secondStart >= 1_000_000_000L) {
                if (shownN > 0) {
                    long[] s = Arrays.copyOf(shown, shownN);
                    Arrays.sort(s);
                    double mean = 0;
                    for (long v : s) mean += v;
                    mean /= shownN;
                    double var = 0;
                    for (long v : s) var += (v - mean) * (v - mean);
                    pacingText = String.format("on screen: interval p50 %.1f ms, p90 %.1f, max %.1f, variation %.0f%%, collapsed %d",
                            s[shownN / 2] / 1e6, s[Math.min(shownN - 1, shownN * 9 / 10)] / 1e6, s[shownN - 1] / 1e6,
                            100 * Math.sqrt(var / shownN) / Math.max(mean, 1), collapsedN);
                }
                shownN = 0;
                collapsedN = 0;
                secondStart = t;
            }
        }

        Presenter() {
            super("FrameGen presenter");
            setDaemon(true);
        }

        @Override
        public void run() {
            VkDevice device = Vulkan.getDevice();
            while (true) {
                Presentation p;
                try {
                    p = queue.take();
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    if (p.generated) presentGenerated(device, p);
                    else presentReal(device, p);
                } catch (Throwable t) {
                    failed = true;
                    Initializer.LOGGER.error("[FrameGen] presenter failed", t);
                } finally {
                    if (p.generated) slotBusy.set(p.slot, 0);
                    if (!p.generated && p.present && p.frameSlot >= 0 && p.frameSlot < MAX_FRAMES) presentPending.set(p.frameSlot, 0);
                    if (p.present) queuedPresents.decrementAndGet();
                    queued.decrementAndGet();
                }
            }
        }

        private void presentReal(VkDevice device, Presentation p) {
            if (p.present) {
                if (collapsing) {
                    // Generated frames were overtaken: keep at least half a slot after the last one seen.
                    long hold = lastShown + period / multiplier() / 2 - System.nanoTime();
                    if (hold > 0) LockSupport.parkNanos(hold);
                }
                present(p);
                if (p.frameSlot >= 0 && p.frameSlot < MAX_FRAMES) presentPending.set(p.frameSlot, 0);
            }
            long issued = System.nanoTime();
            collapsing = false;
            if (p.marker == 0) return;
            waitFence(device, p.marker);
            long done = System.nanoTime();
            if (p.present) shownAt(Math.max(issued, done));
            if (p.poseTime != 0 && done > p.poseTime) {
                realLatNs.addAndGet(done - p.poseTime);
                realLatN.incrementAndGet();
            }
            if (lastRealDone != 0) {
                intervals[intervalCount++ % intervals.length] = Math.max(2_000_000L, Math.min(100_000_000L, done - lastRealDone));
                int n = Math.min(intervalCount, intervals.length);
                long[] sorted = Arrays.copyOf(intervals, n);
                Arrays.sort(sorted);
                period = sorted[n / 2];
            }
            lastRealDone = done;
            realDoneTime = done;
            if (p.seq != 0) realDoneSeq = p.seq;
            vkResetFences(device, p.marker);
            freeMarkers.add(p.marker);
        }

        private void presentGenerated(VkDevice device, Presentation p) {
            waitFence(device, fences[p.slot]);
            readGenTiming(p.slot);
            // At its phase between the real frame it follows and the next one (half way with one generated
            // frame, thirds or quarters with more): equal intervals on screen. Late: shown at once.
            long period = this.period;
            long now = System.nanoTime();
            double phase = p.phase > 0 ? p.phase : 0.5;
            if (!collapsing && lastRealDone != 0 && now - lastRealDone < period) {
                long due = lastRealDone + Math.round(period * phase);
                long wait;
                while ((wait = due - System.nanoTime()) > 0) {
                    // The next real frame is ready before this one's turn: it is newer, so it must not wait
                    // behind it. This one and the rest go out at once (mailbox drops them).
                    if (nextRealDone(device)) {
                        collapsing = true;
                        break;
                    }
                    LockSupport.parkNanos(Math.min(wait, 500_000L));
                }
                now = System.nanoTime();
            }
            if (collapsing) {
                collapsedN++;
                present(p);
                return;
            }
            shownAt(now);
            if (lastRealDone != 0) {
                // Relative to where it should be: 50% means on time for any multiplier.
                offsetNs.addAndGet(Math.round((now - lastRealDone) * 0.5 / phase));
                offsetN.incrementAndGet();
            }
            if (p.poseTime != 0 && now > p.poseTime) {
                genLatNs.addAndGet(now - p.poseTime);
                genLatN.incrementAndGet();
            }
            present(p);
        }

        private static void waitFence(VkDevice device, long fence) {
            long start = System.nanoTime();
            while (vkWaitForFences(device, fence, true, 100_000_000L) == VK_TIMEOUT) {
                if (System.nanoTime() - start > 5_000_000_000L) {
                    Initializer.LOGGER.warn("[FrameGen] a fence did not signal in 5 s");
                    return;
                }
            }
        }

        /** Always issued, even for a swapchain about to be replaced: its semaphore wait must happen. */
        private static void present(Presentation p) {
            QUEUE_LOCK.lock();
            try (MemoryStack stack = stackPush()) {
                VkPresentInfoKHR present = VkPresentInfoKHR.callocStack(stack);
                present.sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR);
                present.pWaitSemaphores(stack.longs(p.semaphore));
                present.swapchainCount(1);
                present.pSwapchains(stack.longs(p.swapchain));
                present.pImageIndices(stack.ints(p.image));
                int res = vkQueuePresentKHR(Vulkan.getPresentQueue(), present);
                if (res == VK_ERROR_OUT_OF_DATE_KHR || res == VK_SUBOPTIMAL_KHR) Drawer.shouldRecreate = true;
            } finally {
                QUEUE_LOCK.unlock();
            }
        }
    }

    // ------------------------------------------------------------------ GPU timings

    private static void stamp(VkCommandBuffer cb, int spot, boolean begin) {
        int f = Drawer.getCurrentFrame();
        if (queryPool == 0 || f >= MAX_FRAMES) return;
        int q = 2 * SLOTS + (f * 3 + spot) * 2;
        if (begin) {
            vkCmdResetQueryPool(cb, queryPool, q, 2);
            vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, q);
        } else {
            vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, q + 1);
            stamped[f][spot] = true;
        }
    }

    private static void readCaptureTimings() {
        int f = Drawer.getCurrentFrame();
        if (queryPool == 0 || f >= MAX_FRAMES) return;
        long total = 0;
        boolean any = false;
        for (int spot = 0; spot < 3; spot++) {
            if (!stamped[f][spot]) continue;
            stamped[f][spot] = false;
            long d = queryDelta(2 * SLOTS + (f * 3 + spot) * 2);
            if (d >= 0) {
                total += d;
                any = true;
                if (spot == 0) copyNs += d;
            }
        }
        if (any) {
            captureNs += total;
            captureN++;
        }
    }

    private static void readGenTiming(int s) {
        if (queryPool == 0) return;
        long d = queryDelta(2 * s);
        if (d >= 0) {
            genGpuNs.addAndGet(d);
            genGpuN.incrementAndGet();
        }
    }

    private static long queryDelta(int q) {
        try (MemoryStack stack = stackPush()) {
            LongBuffer r = stack.mallocLong(4);
            int res = vkGetQueryPoolResults(Vulkan.getDevice(), queryPool, q, 2, r, 16,
                    VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
            if ((res != VK_SUCCESS && res != VK_NOT_READY) || r.get(1) == 0 || r.get(3) == 0) return -1;
            return (long) ((r.get(2) - r.get(0)) * tsPeriodNs);
        }
    }

    // ------------------------------------------------------------------ resources

    private static boolean ensureResources() {
        if (failed) return false;
        VkExtent2D ext = Vulkan.getSwapchainExtent();
        boolean wantDirect = Vulkan.isSwapchainStorage() && Vulkan.supportsStorageWithoutFormat();
        if (ready && ext.width() == width && ext.height() == height && wantDirect == direct) return true;
        try {
            if (ready) destroyImages();
            width = ext.width();
            height = ext.height();
            createImages();
            if (pipeline != null && wantDirect != direct) {
                waitIdle();
                pipeline.cleanUp();
                pipeline = null;
            }
            direct = wantDirect;
            if (pipeline == null) createPipelineAndSync();
            writeForwardDescriptors();
            ready = true;
            prevValid = false;
            Initializer.LOGGER.info("[FrameGen] ready at {}x{}, {} swapchain images, {}", width, height,
                    Vulkan.getSwapChainImages().size(), direct ? "writing into the swapchain directly" : "through an intermediate image");
            return true;
        } catch (RuntimeException e) {
            failed = true;
            Initializer.LOGGER.error("[FrameGen] disabled: setup failed", e);
            return false;
        }
    }

    private static long[] newImage(int w, int h, int format, int usage, int aspect) {
        try (MemoryStack stack = stackPush()) {
            LongBuffer pImage = stack.callocLong(1);
            PointerBuffer pMem = stack.callocPointer(1);
            MemoryManager.createImage(w, h, 1, format, VK_IMAGE_TILING_OPTIMAL, usage,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, pImage, pMem);
            long image = pImage.get(0);
            return new long[] { image, pMem.get(0), Vulkan.createImageView(image, format, aspect, 1) };
        }
    }

    private static void createImages() {
        // RGBA8 for every colour copy: the swapchain is a 32-bit format and the copies are bitwise.
        int sampled = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        int df = Vulkan.getDepthFormat();
        long[] r;
        r = newImage(width, height, VK_FORMAT_R8G8B8A8_UNORM, sampled, VK_IMAGE_ASPECT_COLOR_BIT);
        worldImage = r[0]; worldMem = r[1]; worldView = r[2];
        r = newImage(width, height, df, sampled, VK_IMAGE_ASPECT_DEPTH_BIT);
        depthImage = r[0]; depthMem = r[1]; depthView = r[2];
        r = newImage(width, height, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        overlayImage = r[0]; overlayMem = r[1]; overlayView = r[2];
        r = newImage(width, height, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        outImage = r[0]; outMem = r[1]; outView = r[2];
        tilesX = (width + 7) / 8;       // = the preparation's workgroups (8x8 blocks)
        tilesY = (height + 7) / 8;
        r = newImage(tilesX, tilesY, VK_FORMAT_R32G32B32A32_SFLOAT, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        boundImage = r[0]; boundMem = r[1]; boundView = r[2];
        r = newImage(tilesX, tilesY, VK_FORMAT_R32_UINT, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        arrMinImage = r[0]; arrMinMem = r[1]; arrMinView = r[2];
        r = newImage(tilesX, tilesY, VK_FORMAT_R32_UINT, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        arrIdImage = r[0]; arrIdMem = r[1]; arrIdView = r[2];
        arrInit = false;
        r = newImage(tilesX, tilesY, VK_FORMAT_R32G32B32A32_SFLOAT, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        planeImage = r[0]; planeMem = r[1]; planeView = r[2];
        capInit = false;
        minInit = false;
    }

    private static void waitIdle() {
        QUEUE_LOCK.lock();
        try {
            vkDeviceWaitIdle(Vulkan.getDevice());
        } finally {
            QUEUE_LOCK.unlock();
        }
    }

    private static void destroyImages() {
        VkDevice device = Vulkan.getDevice();
        waitIdle();
        for (long v : new long[] { worldView, depthView, overlayView, outView, boundView, arrMinView, arrIdView, planeView }) {
            vkDestroyImageView(device, v, null);
        }
        long[][] im = { { worldImage, worldMem }, { depthImage, depthMem }, 
                { overlayImage, overlayMem }, { outImage, outMem }, { boundImage, boundMem }, { arrMinImage, arrMinMem }, { arrIdImage, arrIdMem },
                { planeImage, planeMem } };
        for (long[] x : im) MemoryManager.freeImage(x[0], x[1]);
        ready = false;
    }

    private static void createPipelineAndSync() {
        VkDevice device = Vulkan.getDevice();
        pipeline = new ComputePipeline("core/framegen.comp", direct ? "#define DIRECT_OUT\n" : "",
                new ComputePipeline.DescriptorBinding[] {
                        new ComputePipeline.DescriptorBinding(0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(3, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(5, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
                        new ComputePipeline.DescriptorBinding(6, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(7, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(8, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
                        new ComputePipeline.DescriptorBinding(9, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                }, PUSH_SIZE, SLOTS + MAX_FRAMES);
        for (int i = 0; i < SLOTS; i++) sets[i] = pipeline.allocateDescriptorSet();
        for (int i = 0; i < MAX_FRAMES; i++) latchSets[i] = pipeline.allocateDescriptorSet();

        if (syncCreated) return;
        syncCreated = true;

        forwardPipeline = new ComputePipeline("core/framegen_forward.comp",
                new ComputePipeline.DescriptorBinding[] {
                        new ComputePipeline.DescriptorBinding(0, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
                        new ComputePipeline.DescriptorBinding(1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
                        new ComputePipeline.DescriptorBinding(2, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                }, FORWARD_PUSH_SIZE, 1);
        forwardSet = forwardPipeline.allocateDescriptorSet();
        prepPipeline = new ComputePipeline("core/framegen_prep.comp",
                new ComputePipeline.DescriptorBinding[] {
                        new ComputePipeline.DescriptorBinding(0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
                        new ComputePipeline.DescriptorBinding(3, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
                        new ComputePipeline.DescriptorBinding(4, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
                        new ComputePipeline.DescriptorBinding(5, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                }, 16, MAX_FRAMES);
        for (int i = 0; i < MAX_FRAMES; i++) prepSets[i] = prepPipeline.allocateDescriptorSet();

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

            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.mallocStack(stack);
            vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), props);
            VkPhysicalDeviceLimits limits = props.limits();
            if (limits.timestampComputeAndGraphics() && limits.timestampPeriod() > 0) {
                VkQueryPoolCreateInfo q = VkQueryPoolCreateInfo.callocStack(stack);
                q.sType(VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO);
                q.queryType(VK_QUERY_TYPE_TIMESTAMP);
                q.queryCount(2 * SLOTS + MAX_FRAMES * 3 * 2);
                if (vkCreateQueryPool(device, q, null, p) == VK_SUCCESS) {
                    queryPool = p.get(0);
                    tsPeriodNs = limits.timestampPeriod();
                }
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

    private static void writeDescriptors(MemoryStack stack, long set, long target) {
        // 2 (the world's colour source) = A, like 0; 6 the block planes, 7 the block bounds.
        long[] views = { worldView, depthView, worldView, overlayView, planeView, boundView };
        int[] bindings = { 0, 1, 2, 3, 6, 7 };
        int[] layouts = { VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL };
        long[] samplers = { linearSampler, nearestSampler, linearSampler, nearestSampler, nearestSampler, nearestSampler };
        long[] storage = { target, arrMinView, arrIdView };
        int[] storageBindings = { 5, 8, 9 };
        VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.callocStack(views.length + storage.length, stack);
        for (int i = 0; i < views.length; i++) {
            VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.callocStack(1, stack);
            info.imageLayout(layouts[i]).imageView(views[i]).sampler(samplers[i]);
            w.get(i).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(bindings[i])
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(info);
        }
        for (int i = 0; i < storage.length; i++) {
            VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.callocStack(1, stack);
            info.imageLayout(VK_IMAGE_LAYOUT_GENERAL).imageView(storage[i]);
            w.get(views.length + i).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(storageBindings[i])
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).pImageInfo(info);
        }
        vkUpdateDescriptorSets(Vulkan.getDevice(), w, null);
    }

    /** Per frame index: the finished image changes every frame. */
    private static void writePrepDescriptors(MemoryStack stack, int f, long finView) {
        long[] views = { finView, worldView, depthView };
        long[] outViews = { overlayView, planeView, boundView };
        VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.callocStack(6, stack);
        for (int i = 0; i < 3; i++) {
            VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.callocStack(1, stack);
            info.imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL).imageView(views[i]).sampler(nearestSampler);
            w.get(i).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(prepSets[f]).dstBinding(i)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(info);
        }
        for (int i = 0; i < 3; i++) {
            VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.callocStack(1, stack);
            info.imageLayout(VK_IMAGE_LAYOUT_GENERAL).imageView(outViews[i]);
            w.get(3 + i).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(prepSets[f]).dstBinding(3 + i)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).pImageInfo(info);
        }
        vkUpdateDescriptorSets(Vulkan.getDevice(), w, null);
    }

    /** The transport's images: fixed until the images are recreated (written then, with the device idle). */
    private static void writeForwardDescriptors() {
        try (MemoryStack stack = stackPush()) {
            long[] views = { boundView, arrMinView, arrIdView };
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.callocStack(3, stack);
            for (int i = 0; i < 3; i++) {
                VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.callocStack(1, stack);
                info.imageLayout(VK_IMAGE_LAYOUT_GENERAL).imageView(views[i]);
                w.get(i).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(forwardSet).dstBinding(i)
                        .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).pImageInfo(info);
            }
            vkUpdateDescriptorSets(Vulkan.getDevice(), w, null);
        }
    }

    /**
     * MGL-EPT dual transport (Theorem 2.2): clears the arrival images and projects every block of the real
     * frame forward with m (pass 0: arrival bound, pass 1: winner), ready for the generated frame's pass.
     */
    private static void recordForward(MemoryStack stack, VkCommandBuffer cb, Matrix4d m) {
        VkImageMemoryBarrier.Buffer toClear = VkImageMemoryBarrier.callocStack(2, stack);
        int old = arrInit ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_UNDEFINED;
        barrier(toClear.get(0), arrMinImage, VK_IMAGE_ASPECT_COLOR_BIT, old, VK_IMAGE_LAYOUT_GENERAL,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        barrier(toClear.get(1), arrIdImage, VK_IMAGE_ASPECT_COLOR_BIT, old, VK_IMAGE_LAYOUT_GENERAL,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, toClear);
        arrInit = true;
        VkClearColorValue all = VkClearColorValue.callocStack(stack);
        all.uint32(0, -1).uint32(1, -1).uint32(2, -1).uint32(3, -1);
        VkImageSubresourceRange.Buffer range = VkImageSubresourceRange.callocStack(1, stack);
        range.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
        vkCmdClearColorImage(cb, arrMinImage, VK_IMAGE_LAYOUT_GENERAL, all, range);
        vkCmdClearColorImage(cb, arrIdImage, VK_IMAGE_LAYOUT_GENERAL, all, range);
        memoryBarrier(stack, cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);

        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, forwardPipeline.getPipeline());
        vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, forwardPipeline.getPipelineLayout(),
                0, stack.longs(forwardSet), null);
        ByteBuffer pc = stack.calloc(FORWARD_PUSH_SIZE);
        new Matrix4f(m).get(0, pc);
        pc.putInt(64, width).putInt(68, height).putInt(72, tilesX).putInt(76, tilesY);
        int groups = (tilesX * tilesY + 63) / 64;
        for (int pass = 0; pass < 2; pass++) {
            pc.putInt(80, pass);
            vkCmdPushConstants(cb, forwardPipeline.getPipelineLayout(), VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            vkCmdDispatch(cb, groups, 1, 1);
            memoryBarrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }
    }

    private static void memoryBarrier(MemoryStack stack, VkCommandBuffer cb, int srcStage, int srcAccess, int dstAccess) {
        VkMemoryBarrier.Buffer mb = VkMemoryBarrier.callocStack(1, stack);
        mb.sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER);
        mb.srcAccessMask(srcAccess);
        mb.dstAccessMask(dstAccess);
        vkCmdPipelineBarrier(cb, srcStage, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, mb, null, null);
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
