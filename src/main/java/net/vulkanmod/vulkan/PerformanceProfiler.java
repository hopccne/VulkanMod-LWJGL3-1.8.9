package net.vulkanmod.vulkan;

import net.vulkanmod.Initializer;

/**
 * Comprehensive per-frame profiler for the entire Vulkan render pipeline.
 * Reports every 5 seconds to the game log with full breakdown.
 */
public class PerformanceProfiler {

    // ── Frame-level timing (ns, accumulated over report interval) ──
    public static long frameCount = 0;

    // initiateRenderPass breakdown
    public static long fenceWaitNs = 0;
    public static long acquireImageNs = 0;
    public static long resetDescriptorsNs = 0;
    public static long cmdBufferSetupNs = 0;
    public static long initiateRenderPassTotalNs = 0;

    // endRenderPass
    public static long endRenderPassNs = 0;

    // submitDraw / drawFrame
    public static long drawFrameSubmitNs = 0;
    public static long drawFramePresentNs = 0;
    public static long drawFrameTotalNs = 0;

    // ── Per-draw timing (ns, accumulated over report interval) ──
    public static long drawCallCount = 0;
    public static long drawPersistentCount = 0;

    // TessellatorMixin / VertexBufferMixin outer timing
    public static long tessellatorDrawTotalNs = 0;
    public static long vbMixinDrawTotalNs = 0;

    // calculateMVP
    public static long calculateMVPNs = 0;
    public static int mvpCacheHits = 0;
    public static int mvpCacheMisses = 0;
    public static long glGetFloatvNs = 0;
    public static long matrixMultiplyNs = 0;

    // Texture sync
    public static long textureSyncNs = 0;
    public static long lightmapSyncNs = 0;
    public static int textureSyncCacheHits = 0;
    public static int textureSyncGlReads = 0;

    // Pipeline lookup
    public static long pipelineLookupNs = 0;

    // Drawer.bindPipeline
    public static long bindPipelineNs = 0;
    public static int pipelineBindSkips = 0;
    public static int pipelineBindCalls = 0;

    // Drawer.uploadBindAndDraw breakdown
    public static long uploadBindAndDrawTotalNs = 0;
    public static long uboUpdateNs = 0;
    public static long uboUploadNs = 0;
    public static int uboUploadCount = 0;
    public static long dsGetOrCreateNs = 0;
    public static int dsCacheHits = 0;
    public static int dsCacheMisses = 0;
    public static long vkCmdBindDSNs = 0;
    public static long vkCmdBindVBNs = 0;
    public static long vkCmdBindIBNs = 0;
    public static long vkCmdDrawNs = 0;
    public static int vbBindSkips = 0;
    public static int vbBindCalls = 0;
    public static int ibBindSkips = 0;
    public static int ibBindCalls = 0;

    // Vertex data copy
    public static long vertexCopyNs = 0;
    public static long vertexCopyBytes = 0;

    // Push constants
    public static long pushConstantNs = 0;
    public static int pushConstantCount = 0;

    // Memory
    public static int vbResizeCount = 0;
    public static int ubResizeCount = 0;
    public static int dsPoolResizeCount = 0;

    // ── Reporting ──
    private static long lastReportTime = System.nanoTime();
    private static final long REPORT_INTERVAL_NS = 5_000_000_000L; // 5 seconds

    public static void endFrame() {
        frameCount++;
        long now = System.nanoTime();
        if (now - lastReportTime >= REPORT_INTERVAL_NS) {
            report(now - lastReportTime);
            reset();
            lastReportTime = now;
        }
    }

    private static void report(long intervalNs) {
        if (frameCount == 0) return;

        double intervalSec = intervalNs / 1_000_000_000.0;
        double fps = frameCount / intervalSec;
        long fc = frameCount;
        long dc = drawCallCount;

        // Per-frame averages in microseconds
        double avgFrame_us = (initiateRenderPassTotalNs + endRenderPassNs + drawFrameTotalNs) / 1000.0 / fc;

        StringBuilder sb = new StringBuilder(2048);
        sb.append("\n╔══════════════════════════════════════════════════════════════════╗\n");
        sb.append(String.format("║  VULKANMOD PROFILER — %.1fs interval, %d frames, %.1f FPS         \n", intervalSec, fc, fps));
        sb.append("╠══════════════════════════════════════════════════════════════════╣\n");

        // Frame lifecycle
        sb.append("║ FRAME LIFECYCLE (avg per frame, µs):\n");
        sb.append(String.format("║   initiateRenderPass: %8.1f µs\n", initiateRenderPassTotalNs / 1000.0 / fc));
        sb.append(String.format("║     ├─ fenceWait:     %8.1f µs\n", fenceWaitNs / 1000.0 / fc));
        sb.append(String.format("║     ├─ acquireImage:  %8.1f µs\n", acquireImageNs / 1000.0 / fc));
        sb.append(String.format("║     ├─ resetDescPool: %8.1f µs\n", resetDescriptorsNs / 1000.0 / fc));
        sb.append(String.format("║     └─ cmdBufSetup:   %8.1f µs\n", cmdBufferSetupNs / 1000.0 / fc));
        sb.append(String.format("║   endRenderPass:      %8.1f µs\n", endRenderPassNs / 1000.0 / fc));
        sb.append(String.format("║   drawFrame (submit): %8.1f µs\n", drawFrameTotalNs / 1000.0 / fc));
        sb.append(String.format("║     ├─ queueSubmit:   %8.1f µs\n", drawFrameSubmitNs / 1000.0 / fc));
        sb.append(String.format("║     └─ present:       %8.1f µs\n", drawFramePresentNs / 1000.0 / fc));
        sb.append(String.format("║   TOTAL frame overhead:%7.1f µs\n", avgFrame_us));

        // Draw calls
        double drawsPerFrame = dc > 0 ? (double) dc / fc : 0;
        sb.append("╠──────────────────────────────────────────────────────────────────╣\n");
        sb.append(String.format("║ DRAW CALLS: %d total (%.1f/frame), %d persistent\n", dc, drawsPerFrame, drawPersistentCount));
        sb.append(String.format("║   tessellator draws: %.1f µs avg/frame\n", tessellatorDrawTotalNs / 1000.0 / fc));
        sb.append(String.format("║   VB mixin draws:    %.1f µs avg/frame\n", vbMixinDrawTotalNs / 1000.0 / fc));

        if (dc > 0) {
            // Per-draw breakdown
            sb.append("╠──────────────────────────────────────────────────────────────────╣\n");
            sb.append("║ PER-DRAW BREAKDOWN (avg per draw call, µs):\n");
            sb.append(String.format("║   calculateMVP:      %8.3f µs  (hits:%d misses:%d = %.0f%% skip)\n",
                    calculateMVPNs / 1000.0 / dc, mvpCacheHits, mvpCacheMisses,
                    (mvpCacheHits + mvpCacheMisses) > 0 ? 100.0 * mvpCacheHits / (mvpCacheHits + mvpCacheMisses) : 0));
            sb.append(String.format("║     ├─ glGetFloatv:  %8.3f µs\n", glGetFloatvNs / 1000.0 / dc));
            sb.append(String.format("║     └─ matMul+remap: %8.3f µs\n", matrixMultiplyNs / 1000.0 / dc));
            sb.append(String.format("║   textureSync:       %8.3f µs  (cacheHit:%d glRead:%d)\n",
                    textureSyncNs / 1000.0 / dc, textureSyncCacheHits, textureSyncGlReads));
            sb.append(String.format("║   lightmapSync:      %8.3f µs\n", lightmapSyncNs / 1000.0 / dc));
            sb.append(String.format("║   pipelineLookup:    %8.3f µs\n", pipelineLookupNs / 1000.0 / dc));
            sb.append(String.format("║   bindPipeline:      %8.3f µs  (bind:%d skip:%d)\n",
                    bindPipelineNs / 1000.0 / dc, pipelineBindCalls, pipelineBindSkips));
            sb.append(String.format("║   vertexCopy:        %8.3f µs  (%.1f KB/frame)\n",
                    vertexCopyNs / 1000.0 / dc, vertexCopyBytes / 1024.0 / fc));
            sb.append(String.format("║   uploadBindAndDraw: %8.3f µs  TOTAL\n", uploadBindAndDrawTotalNs / 1000.0 / dc));
            sb.append(String.format("║     ├─ uboUpdate:    %8.3f µs  (%d uploads)\n", uboUpdateNs / 1000.0 / dc, uboUploadCount));
            sb.append(String.format("║     ├─ uboUpload:    %8.3f µs\n", uboUploadNs / 1000.0 / dc));
            sb.append(String.format("║     ├─ dsGetOrCreate:%8.3f µs  (hit:%d miss:%d = %.0f%% reuse)\n",
                    dsGetOrCreateNs / 1000.0 / dc, dsCacheHits, dsCacheMisses,
                    (dsCacheHits + dsCacheMisses) > 0 ? 100.0 * dsCacheHits / (dsCacheHits + dsCacheMisses) : 0));
            sb.append(String.format("║     ├─ cmdBindDS:    %8.3f µs\n", vkCmdBindDSNs / 1000.0 / dc));
            sb.append(String.format("║     ├─ cmdBindVB:    %8.3f µs  (bind:%d skip:%d)\n",
                    vkCmdBindVBNs / 1000.0 / dc, vbBindCalls, vbBindSkips));
            sb.append(String.format("║     ├─ cmdBindIB:    %8.3f µs  (bind:%d skip:%d)\n",
                    vkCmdBindIBNs / 1000.0 / dc, ibBindCalls, ibBindSkips));
            sb.append(String.format("║     └─ cmdDraw:      %8.3f µs\n", vkCmdDrawNs / 1000.0 / dc));
            sb.append(String.format("║   pushConstants:     %8.3f µs  (%d calls)\n", pushConstantNs / 1000.0 / dc, pushConstantCount));
        }

        // Memory events
        if (vbResizeCount > 0 || ubResizeCount > 0 || dsPoolResizeCount > 0) {
            sb.append("╠──────────────────────────────────────────────────────────────────╣\n");
            sb.append(String.format("║ RESIZES: VB=%d  UB=%d  DSPool=%d\n", vbResizeCount, ubResizeCount, dsPoolResizeCount));
        }

        // Time budget summary
        if (dc > 0) {
            sb.append("╠──────────────────────────────────────────────────────────────────╣\n");
            sb.append("║ TIME BUDGET PER FRAME (µs):\n");
            double mvpTotal = calculateMVPNs / 1000.0 / fc;
            double texTotal = (textureSyncNs + lightmapSyncNs) / 1000.0 / fc;
            double pipeLookup = pipelineLookupNs / 1000.0 / fc;
            double pipeBind = bindPipelineNs / 1000.0 / fc;
            double vtxCopy = vertexCopyNs / 1000.0 / fc;
            double ubdTotal = uploadBindAndDrawTotalNs / 1000.0 / fc;
            double frameOverhead = avgFrame_us;
            double pushC = pushConstantNs / 1000.0 / fc;
            double allDrawWork = mvpTotal + texTotal + pipeLookup + pipeBind + vtxCopy + ubdTotal + pushC;
            sb.append(String.format("║   calculateMVP:      %8.1f µs  (%4.1f%%)\n", mvpTotal, 100 * mvpTotal / (allDrawWork + frameOverhead)));
            sb.append(String.format("║   textureSync:       %8.1f µs  (%4.1f%%)\n", texTotal, 100 * texTotal / (allDrawWork + frameOverhead)));
            sb.append(String.format("║   pipelineLookup:    %8.1f µs  (%4.1f%%)\n", pipeLookup, 100 * pipeLookup / (allDrawWork + frameOverhead)));
            sb.append(String.format("║   bindPipeline:      %8.1f µs  (%4.1f%%)\n", pipeBind, 100 * pipeBind / (allDrawWork + frameOverhead)));
            sb.append(String.format("║   vertexCopy:        %8.1f µs  (%4.1f%%)\n", vtxCopy, 100 * vtxCopy / (allDrawWork + frameOverhead)));
            sb.append(String.format("║   uploadBindDraw:    %8.1f µs  (%4.1f%%)\n", ubdTotal, 100 * ubdTotal / (allDrawWork + frameOverhead)));
            sb.append(String.format("║   pushConstants:     %8.1f µs  (%4.1f%%)\n", pushC, 100 * pushC / (allDrawWork + frameOverhead)));
            sb.append(String.format("║   frameOverhead:     %8.1f µs  (%4.1f%%)\n", frameOverhead, 100 * frameOverhead / (allDrawWork + frameOverhead)));
            sb.append(String.format("║   ─────────────────────────────\n"));
            sb.append(String.format("║   TOTAL CPU/frame:   %8.1f µs  (budget@60fps: 16666µs)\n", allDrawWork + frameOverhead));
        }

        sb.append("╚══════════════════════════════════════════════════════════════════╝");

        Initializer.LOGGER.info(sb.toString());
    }

    private static void reset() {
        frameCount = 0;
        fenceWaitNs = 0; acquireImageNs = 0; resetDescriptorsNs = 0; cmdBufferSetupNs = 0; initiateRenderPassTotalNs = 0;
        endRenderPassNs = 0;
        drawFrameSubmitNs = 0; drawFramePresentNs = 0; drawFrameTotalNs = 0;
        drawCallCount = 0; drawPersistentCount = 0;
        tessellatorDrawTotalNs = 0; vbMixinDrawTotalNs = 0;
        calculateMVPNs = 0; mvpCacheHits = 0; mvpCacheMisses = 0; glGetFloatvNs = 0; matrixMultiplyNs = 0;
        textureSyncNs = 0; lightmapSyncNs = 0; textureSyncCacheHits = 0; textureSyncGlReads = 0;
        pipelineLookupNs = 0;
        bindPipelineNs = 0; pipelineBindSkips = 0; pipelineBindCalls = 0;
        uploadBindAndDrawTotalNs = 0; uboUpdateNs = 0; uboUploadNs = 0; uboUploadCount = 0;
        dsGetOrCreateNs = 0; dsCacheHits = 0; dsCacheMisses = 0;
        vkCmdBindDSNs = 0; vkCmdBindVBNs = 0; vkCmdBindIBNs = 0; vkCmdDrawNs = 0;
        vbBindSkips = 0; vbBindCalls = 0; ibBindSkips = 0; ibBindCalls = 0;
        vertexCopyNs = 0; vertexCopyBytes = 0;
        pushConstantNs = 0; pushConstantCount = 0;
        vbResizeCount = 0; ubResizeCount = 0; dsPoolResizeCount = 0;
    }
}
