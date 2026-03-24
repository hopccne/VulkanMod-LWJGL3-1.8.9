package net.vulkanmod.vulkan;

import net.minecraft.client.render.VertexFormat;
import net.vulkanmod.vulkan.FrustumCuller;
import net.vulkanmod.vulkan.compute.OcclusionCullingCompute;
import net.vulkanmod.vulkan.memory.*;
import net.vulkanmod.vulkan.render.EntityInstanceRenderer;
import net.vulkanmod.vulkan.shader.PushConstant;
import net.vulkanmod.vulkan.util.VUtil;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import net.vulkanmod.vulkan.shader.UBO;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import static net.vulkanmod.vulkan.Vulkan.*;
import static org.lwjgl.glfw.GLFW.glfwGetFramebufferSize;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;

public class Drawer {
    private static Drawer INSTANCE;

    private static VkDevice device;
    private static List<VkCommandBuffer> commandBuffers;

    // Use ArrayList + identity check instead of HashSet — avoids hash computation per draw.
    // Typical frame has 2-5 pipelines, so linear scan is faster than hashing.
    private static ArrayList<Pipeline> usedPipelines = new ArrayList<>(8);

    // Bound pipeline management (replaces RenderSystem.getShader() from 1.18.2)
    private static Pipeline currentBoundPipeline;
    
    // Per-layer caching: avoid redundant pipeline binds and UBO uploads
    private static Pipeline lastBoundPipelineHandle;
    private static long lastBoundPipelineId;
    private static boolean layerStateValid = false;
    // Reusable PipelineState — eliminates allocation per draw
    private static final Pipeline.PipelineState cachedPipelineState = new Pipeline.PipelineState(
            Pipeline.DEFAULT_BLEND_STATE, Pipeline.DEFAULT_DEPTH_STATE, Pipeline.DEFAULT_LOGICOP_STATE, Pipeline.DEFAULT_COLORMASK);

    // Redundant buffer bind elimination
    private static long lastBoundVB = 0;
    private static long lastBoundVBOffset = -1;
    private static long lastBoundIB = 0;

    // Pre-allocated native buffers for per-draw Vulkan commands — eliminates stackPush() per draw
    private static final IntBuffer drawDynOffsets = MemoryUtil.memAllocInt(8);
    private static final LongBuffer drawDS = MemoryUtil.memAllocLong(1);
    private static final LongBuffer drawVBId = MemoryUtil.memAllocLong(1);
    private static final LongBuffer drawVBOffset = MemoryUtil.memAllocLong(1);

    // Indirect draw buffer for batched chunk rendering
    private static final int INDIRECT_CMD_SIZE = 20; // VkDrawIndexedIndirectCommand = 5 * 4 bytes
    private static final int MAX_INDIRECT_CMDS = 512;
    private ByteBuffer indirectDrawBuffer;
    private int indirectCmdCount = 0;

    // --- Entity draw batch accumulation ---
    // Batches all cuboid faces within a single ModelPart into one draw call.
    // Reduces per-entity draws from ~72 (6 faces × 12 parts) to ~12 (1 per part).
    private static boolean batchActive = false;
    private static ByteBuffer batchBuf;
    private static int batchBufCap = 0;
    private static int batchVtxCount = 0;
    private static int batchVtxSize = 0;
    private static VertexFormat batchFormat;
    private static Pipeline batchPipeline;
    private static int batchDrawMode = 7;
    private static boolean batchPipelineReady = false;

    private VertexBuffer[] vertexBuffers;
    private AutoIndexBuffer quadsIndexBuffer;
    private AutoIndexBuffer triangleFanIndexBuffer;
    private AutoIndexBuffer triangleStripIndexBuffer;
    private AutoIndexBuffer trianglesIndexBuffer;
    private UniformBuffers uniformBuffers;

    private static int MAX_FRAMES_IN_FLIGHT;
    private ArrayList<Long> imageAvailableSemaphores;
    private ArrayList<Long> renderFinishedSemaphores;
    private ArrayList<Long> inFlightFences;

    private static int currentFrame = 0;
    private int imageIndex = 0;
    private final int commandBuffersCount = getSwapChainFramebuffers().size();
    private boolean[] activeCommandBuffers = new boolean[getSwapChainFramebuffers().size()];

    private static int currentIndex = 0;

    public static Pipeline.BlendState currentBlendState = Pipeline.DEFAULT_BLEND_STATE;
    public static Pipeline.DepthState currentDepthState = Pipeline.DEFAULT_DEPTH_STATE;
    public static Pipeline.LogicOpState currentLogicOpState = Pipeline.DEFAULT_LOGICOP_STATE;
    public static Pipeline.ColorMask currentColorMask = Pipeline.DEFAULT_COLORMASK;

    public static boolean shouldRecreate = false;
    public static boolean rebuild = false;
    public static boolean skipRendering = false;
    private boolean renderPassStarted = false;

    public Drawer() {
        this(4000000, 400000);
    }

    public Drawer(int VBOSize, int UBOSize) {
        device = Vulkan.getDevice();
        MAX_FRAMES_IN_FLIGHT = getSwapChainImages().size();
        vertexBuffers = new VertexBuffer[MAX_FRAMES_IN_FLIGHT];
        for (int i = 0; i < MAX_FRAMES_IN_FLIGHT; ++i) {
            vertexBuffers[i] = new VertexBuffer(VBOSize, MemoryTypes.HOST_MEM);
        }

        uniformBuffers = new UniformBuffers(UBOSize);
        quadsIndexBuffer = new AutoIndexBuffer(100000, AutoIndexBuffer.DrawType.QUADS);
        triangleFanIndexBuffer = new AutoIndexBuffer(1000, AutoIndexBuffer.DrawType.TRIANGLE_FAN);
        triangleStripIndexBuffer = new AutoIndexBuffer(1000, AutoIndexBuffer.DrawType.TRIANGLE_STRIP);
        trianglesIndexBuffer = new AutoIndexBuffer(10000, AutoIndexBuffer.DrawType.TRIANGLES);

        indirectDrawBuffer = MemoryUtil.memAlloc(INDIRECT_CMD_SIZE * MAX_INDIRECT_CMDS);

        createSyncObjects();

        // boolean[] elements default to false in Java — no initialization needed

        this.allocateCommandBuffers();
    }

    public static void setBoundPipeline(Pipeline pipeline) {
        currentBoundPipeline = pipeline;
    }

    public static Pipeline getBoundPipeline() {
        return currentBoundPipeline;
    }

    public boolean isRenderPassActive() {
        return renderPassStarted && !skipRendering;
    }

    public static void invalidateDescriptorSetCache() {
        // No-op: dynamic UBO offsets handle per-draw UBO changes,
        // DS cache is per-frame and cleared at resetDescriptorPool time
    }

    public static void invalidateLayerCache() {
        layerStateValid = false;
        lastBoundPipelineHandle = null;
        lastBoundPipelineId = 0;
        lastBoundVB = 0;
        lastBoundVBOffset = -1;
        lastBoundIB = 0;
    }

    /**
     * Draw from a persistent Vulkan VertexBuffer (no per-frame vertex copy).
     * Like VulkanMod-dev's buildDrawBatchesDirect: buffer already in GPU memory.
     */
    public void drawPersistent(VertexBuffer persistentVB, int vertexCount, int drawMode, VertexFormat vertexFormat) {
        assertCommandBufferState();
        if (vertexCount <= 0) return;

        AutoIndexBuffer autoIndexBuffer;
        if (drawMode == 7) {
            autoIndexBuffer = this.quadsIndexBuffer;
        } else if (drawMode == 6) {
            autoIndexBuffer = this.triangleFanIndexBuffer;
        } else if (drawMode == 5) {
            autoIndexBuffer = this.triangleStripIndexBuffer;
        } else if (drawMode == 4) {
            autoIndexBuffer = this.trianglesIndexBuffer;
        } else {
            throw new RuntimeException("unknown drawType");
        }

        autoIndexBuffer.checkCapacity(vertexCount);

        Pipeline boundPipeline = currentBoundPipeline;
        if (boundPipeline == null) throw new RuntimeException("No pipeline bound");

        // Per-layer caching: reuse static PipelineState to avoid allocation
        cachedPipelineState.update(currentBlendState, VRenderSystem.getDepthState(), currentLogicOpState, VRenderSystem.getColorMask());
        long pipelineHandle = boundPipeline.getHandle(cachedPipelineState);
        if (pipelineHandle != lastBoundPipelineId || boundPipeline != lastBoundPipelineHandle) {
            VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);
            vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineHandle);
            trackPipeline(boundPipeline);
            lastBoundPipelineHandle = boundPipeline;
            lastBoundPipelineId = pipelineHandle;
        }

        int indexCount;
        if (drawMode == 7) indexCount = vertexCount * 3 / 2;
        else if (drawMode == 6 || drawMode == 5) indexCount = (vertexCount - 2) * 3;
        else if (drawMode == 4) indexCount = vertexCount;
        else throw new RuntimeException("unknown drawMode: " + drawMode);

        uploadBindAndDraw(boundPipeline, persistentVB, autoIndexBuffer.getIndexBuffer(), indexCount);
        currentIndex++;
    }

    public void draw(ByteBuffer buffer, int drawMode, VertexFormat vertexFormat, int vertexCount) {
        assertCommandBufferState();

        if (!(vertexCount > 0)) return;

        AutoIndexBuffer autoIndexBuffer;
        if (drawMode == 7) {
            autoIndexBuffer = this.quadsIndexBuffer;
        } else if (drawMode == 6) {
            autoIndexBuffer = this.triangleFanIndexBuffer;
        } else if (drawMode == 5) {
            autoIndexBuffer = this.triangleStripIndexBuffer;
        } else if (drawMode == 4) {
            autoIndexBuffer = this.trianglesIndexBuffer;
        } else {
            throw new RuntimeException("unknown drawType");
        }

        autoIndexBuffer.checkCapacity(vertexCount);

        drawAutoIndexed(buffer, this.vertexBuffers[currentFrame], autoIndexBuffer.getIndexBuffer(), drawMode, vertexFormat, vertexCount);
        currentIndex++;
    }

    public void draw(VertexBuffer vertexBuffer, IndexBuffer indexBuffer, int indexCount, int drawMode) {
        assertCommandBufferState();

        if (!(indexCount > 0)) return;

        draw(vertexBuffer, indexBuffer, indexCount);
        currentIndex++;
    }

    public void submitDraw() {
        if (skipRendering) return;
        if (!renderPassStarted) return;
        renderPassStarted = false;
        drawFrame();
    }

    public void initiateRenderPass() {
        try (MemoryStack stack = stackPush()) {
            IntBuffer width = stack.ints(0);
            IntBuffer height = stack.ints(0);

            glfwGetFramebufferSize(window, width, height);
            if (width.get(0) == 0 && height.get(0) == 0) {
                skipRendering = true;
            } else {
                skipRendering = false;
            }
        }

        if (skipRendering) return;

        vkWaitForFences(device, inFlightFences.get(currentFrame), true, VUtil.UINT64_MAX);

        // Acquire swap chain image BEFORE recording commands
        try (MemoryStack stack = stackPush()) {
            IntBuffer pImageIndex = stack.mallocInt(1);
            int vkResult = vkAcquireNextImageKHR(device, Vulkan.getSwapChain(), VUtil.UINT64_MAX,
                    imageAvailableSemaphores.get(currentFrame), VK_NULL_HANDLE, pImageIndex);

            if (vkResult == VK_ERROR_OUT_OF_DATE_KHR || vkResult == VK_SUBOPTIMAL_KHR || shouldRecreate) {
                shouldRecreate = false;
                recreateSwapChain();
                skipRendering = true;
                return;
            } else if (vkResult != VK_SUCCESS) {
                throw new RuntimeException("Cannot get image: " + vkResult);
            }
            imageIndex = pImageIndex.get(0);
        }

        MemoryManager.freeBuffers();

        resetDescriptors();

        vkResetCommandBuffer(commandBuffers.get(imageIndex), 0);

        try (MemoryStack stack = stackPush()) {
            VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.callocStack(stack);
            beginInfo.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO);

            VkRenderPassBeginInfo renderPassInfo = VkRenderPassBeginInfo.callocStack(stack);
            renderPassInfo.sType(VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO);
            renderPassInfo.renderPass(getRenderPass());

            VkRect2D renderArea = VkRect2D.callocStack(stack);
            renderArea.offset(VkOffset2D.callocStack(stack).set(0, 0));
            renderArea.extent(getSwapchainExtent());
            renderPassInfo.renderArea(renderArea);

            VkClearValue.Buffer clearValues = VkClearValue.callocStack(2, stack);
            clearValues.get(0).color().float32(stack.floats(0.0f, 0.0f, 0.0f, 1.0f));
            clearValues.get(1).depthStencil().set(1.0f, 0);
            renderPassInfo.pClearValues(clearValues);

            VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);

            int err = vkBeginCommandBuffer(commandBuffer, beginInfo);
            if (err != VK_SUCCESS) {
                throw new RuntimeException("Failed to begin recording command buffer:" + err);
            }

            // GPU occlusion culling: dispatch compute shader BEFORE render pass
            // Compute shaders cannot run inside a render pass in Vulkan
            OcclusionCullingCompute occlusionCulling = OcclusionCullingCompute.getInstance();
            if (occlusionCulling.isInitialized() && occlusionCulling.getSectionCount() > 0) {
                float[] vpMatrix = VRenderSystem.getVPMatrixArray();
                if (vpMatrix != null) {
                    occlusionCulling.dispatch(commandBuffer, vpMatrix,
                            (float) FrustumCuller.getCameraX(),
                            (float) FrustumCuller.getCameraY(),
                            (float) FrustumCuller.getCameraZ());
                }
            }

            renderPassInfo.framebuffer(getSwapChainFramebuffers().get(imageIndex));

            vkCmdBeginRenderPass(commandBuffer, renderPassInfo, VK_SUBPASS_CONTENTS_INLINE);

            VkViewport.Buffer pViewport = Vulkan.viewport(stack);
            vkCmdSetViewport(commandBuffer, 0, pViewport);

            VkRect2D.Buffer pScissor = Vulkan.scissor(stack);
            vkCmdSetScissor(commandBuffer, 0, pScissor);

            vkCmdSetDepthBias(commandBuffer, 0.0F, 0.0F, 0.0F);

            activeCommandBuffers[imageIndex] = true;
            renderPassStarted = true;
        }
    }

    public void endRenderPass() {
        if (skipRendering) return;
        if (!renderPassStarted) return;

        // Flush entity instanced rendering before ending the pass
        EntityInstanceRenderer.getInstance().flushFrame(this);

        // Invalidate per-layer cache at end of render pass
        invalidateLayerCache();

        VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);

        vkCmdEndRenderPass(commandBuffer);

        int result = vkEndCommandBuffer(commandBuffer);
        if (result != VK_SUCCESS) {
            throw new RuntimeException("Failed to record command buffer:" + result);
        }

        activeCommandBuffers[imageIndex] = false;
        currentIndex = 0;

        this.vertexBuffers[currentFrame].reset();
        this.uniformBuffers.reset();
        Vulkan.getStagingBuffer(currentFrame).reset();
    }

    private void allocateCommandBuffers() {
        commandBuffers = new ArrayList<>(commandBuffersCount);

        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.callocStack(stack);
            allocInfo.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO);
            allocInfo.commandPool(getCommandPool());
            allocInfo.level(VK_COMMAND_BUFFER_LEVEL_PRIMARY);
            allocInfo.commandBufferCount(commandBuffersCount);

            PointerBuffer pCommandBuffers = stack.mallocPointer(commandBuffersCount);

            if (vkAllocateCommandBuffers(device, allocInfo, pCommandBuffers) != VK_SUCCESS) {
                throw new RuntimeException("Failed to allocate command buffers");
            }

            for (int i = 0; i < commandBuffersCount; i++) {
                commandBuffers.add(new VkCommandBuffer(pCommandBuffers.get(i), device));
            }
        }
    }

    private static void trackPipeline(Pipeline p) {
        // Identity scan — typically 2-5 entries, much faster than HashSet
        for (int i = 0, n = usedPipelines.size(); i < n; i++) {
            if (usedPipelines.get(i) == p) return;
        }
        usedPipelines.add(p);
    }

    private void resetDescriptors() {
        for (int i = 0, n = usedPipelines.size(); i < n; i++) {
            usedPipelines.get(i).resetDescriptorPool(imageIndex);
        }
        usedPipelines.clear();
    }

    private void assertCommandBufferState() {
        if (!activeCommandBuffers[imageIndex]) throw new RuntimeException("CommandBuffer not active.");
    }

    private void createSyncObjects() {
        final int frameNum = getSwapChainImages().size();

        imageAvailableSemaphores = new ArrayList<>(frameNum);
        renderFinishedSemaphores = new ArrayList<>(frameNum);
        inFlightFences = new ArrayList<>(frameNum);

        try (MemoryStack stack = stackPush()) {
            VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.callocStack(stack);
            semaphoreInfo.sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);

            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.callocStack(stack);
            fenceInfo.sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            fenceInfo.flags(VK_FENCE_CREATE_SIGNALED_BIT);

            LongBuffer pImageAvailableSemaphore = stack.mallocLong(1);
            LongBuffer pRenderFinishedSemaphore = stack.mallocLong(1);
            LongBuffer pFence = stack.mallocLong(1);

            for (int i = 0; i < frameNum; i++) {
                if (vkCreateSemaphore(device, semaphoreInfo, null, pImageAvailableSemaphore) != VK_SUCCESS
                        || vkCreateSemaphore(device, semaphoreInfo, null, pRenderFinishedSemaphore) != VK_SUCCESS
                        || vkCreateFence(device, fenceInfo, null, pFence) != VK_SUCCESS) {
                    throw new RuntimeException("Failed to create synchronization objects for the frame " + i);
                }

                imageAvailableSemaphores.add(pImageAvailableSemaphore.get(0));
                renderFinishedSemaphores.add(pRenderFinishedSemaphore.get(0));
                inFlightFences.add(pFence.get(0));
            }
        }
    }

    public static Drawer getInstance() {
        if (INSTANCE == null) {
            INSTANCE = new Drawer();
        }
        return INSTANCE;
    }

    public static int getCurrentFrame() { return currentFrame; }

    private void drawFrame() {
        try (MemoryStack stack = stackPush()) {

            VkSubmitInfo submitInfo = VkSubmitInfo.callocStack(stack);
            submitInfo.sType(VK_STRUCTURE_TYPE_SUBMIT_INFO);
            submitInfo.waitSemaphoreCount(1);
            submitInfo.pWaitSemaphores(stack.longs(imageAvailableSemaphores.get(currentFrame)));
            submitInfo.pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT));
            submitInfo.pSignalSemaphores(stack.longs(renderFinishedSemaphores.get(currentFrame)));
            submitInfo.pCommandBuffers(stack.pointers(commandBuffers.get(imageIndex)));

            vkResetFences(device, stack.longs(inFlightFences.get(currentFrame)));

            int vkResult;
            if ((vkResult = vkQueueSubmit(getGraphicsQueue(), submitInfo, inFlightFences.get(currentFrame))) != VK_SUCCESS) {
                vkResetFences(device, stack.longs(inFlightFences.get(currentFrame)));
                throw new RuntimeException("Failed to submit draw command buffer: " + vkResult);
            }

            VkPresentInfoKHR presentInfo = VkPresentInfoKHR.callocStack(stack);
            presentInfo.sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR);
            presentInfo.pWaitSemaphores(stack.longs(renderFinishedSemaphores.get(currentFrame)));
            presentInfo.swapchainCount(1);
            presentInfo.pSwapchains(stack.longs(getSwapChain()));
            presentInfo.pImageIndices(stack.ints(imageIndex));

            int presentResult = vkQueuePresentKHR(getPresentQueue(), presentInfo);

            if (presentResult == VK_ERROR_OUT_OF_DATE_KHR || presentResult == VK_SUBOPTIMAL_KHR || shouldRecreate) {
                shouldRecreate = false;
                recreateSwapChain();
                return;
            } else if (presentResult != VK_SUCCESS) {
                throw new RuntimeException("Failed to present swap chain image");
            }

            currentFrame = (currentFrame + 1) % MAX_FRAMES_IN_FLIGHT;
        }
    }

    private void recreateSwapChain() {
        // Wait only for in-flight frames instead of vkDeviceWaitIdle (which kills ALL GPU work)
        for (int i = 0; i < inFlightFences.size(); i++) {
            vkWaitForFences(device, inFlightFences.get(i), true, VUtil.UINT64_MAX);
        }
        Synchronization.waitFences();

        net.vulkanmod.vulkan.texture.GLTextureCache.handleResize();

        for (int i = 0; i < getSwapChainImages().size(); ++i) {
            vkDestroyFence(device, inFlightFences.get(i), null);
            vkDestroySemaphore(device, imageAvailableSemaphores.get(i), null);
            vkDestroySemaphore(device, renderFinishedSemaphores.get(i), null);
        }

        commandBuffers.forEach(commandBuffer -> vkResetCommandBuffer(commandBuffer, 0));

        createSyncObjects();

        Vulkan.recreateSwapChain();
        currentFrame = 0;
    }

    public void rebuildInstance() {
        vkDeviceWaitIdle(device);
        Vulkan.recreateSwapChain();
        INSTANCE = new Drawer();
    }

    public AutoIndexBuffer getQuadsIndexBuffer() {
        return quadsIndexBuffer;
    }

    public AutoIndexBuffer getTriangleFanIndexBuffer() {
        return triangleFanIndexBuffer;
    }

    private void draw(VertexBuffer vertexBuffer, IndexBuffer indexBuffer, int indexCount) {
        Pipeline boundPipeline = currentBoundPipeline;
        if (boundPipeline == null) throw new RuntimeException("No pipeline bound");
        trackPipeline(boundPipeline);
        bindPipeline(boundPipeline);

        uploadBindAndDraw(boundPipeline, vertexBuffer, indexBuffer, indexCount);
    }

    private void drawAutoIndexed(ByteBuffer buffer, VertexBuffer vertexBuffer, IndexBuffer indexBuffer, int drawMode, VertexFormat vertexFormat, int vertexCount) {
        vertexBuffer.copyToVertexBuffer(vertexFormat.getVertexSize(), vertexCount, buffer);

        Pipeline boundPipeline = currentBoundPipeline;
        if (boundPipeline == null) throw new RuntimeException("No pipeline bound");
        trackPipeline(boundPipeline);
        bindPipeline(boundPipeline);

        int indexCount;
        if (drawMode == 7) indexCount = vertexCount * 3 / 2;
        else if (drawMode == 6 || drawMode == 5) indexCount = (vertexCount - 2) * 3;
        else if (drawMode == 4) indexCount = vertexCount;
        else throw new RuntimeException("unknown drawMode: " + drawMode);

        uploadBindAndDraw(boundPipeline, vertexBuffer, indexBuffer, indexCount);
    }

    /**
     * Draw from a persistent VBO with CPU-side face direction culling (getMask).
     * NO per-frame vertex copy — data lives in the persistent VBO from chunk compile time.
     * Only visible face directions are drawn, skipping backfacing groups entirely.
     */
    public void drawPersistentFaceCulled(VertexBuffer persistentVB, int drawMode, VertexFormat vertexFormat,
                                         int totalVertexCount, int[] dirStartQuad, int[] dirQuadCount, int faceMask) {
        assertCommandBufferState();
        if (totalVertexCount <= 0) return;
        if (drawMode != 7) {
            drawPersistent(persistentVB, totalVertexCount, drawMode, vertexFormat);
            return;
        }

        quadsIndexBuffer.checkCapacity(totalVertexCount);

        Pipeline boundPipeline = currentBoundPipeline;
        if (boundPipeline == null) throw new RuntimeException("No pipeline bound");
        trackPipeline(boundPipeline);
        bindPipeline(boundPipeline);

        VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);

        // Upload UBOs + bind descriptor set (once for all direction groups)
        List<UBO> ubos = boundPipeline.getUBOs();
        int uboCount = ubos.size();
        for (int i = 0; i < uboCount; i++) {
            int dynamicOffset = uniformBuffers.getUsedBytes();
            drawDynOffsets.put(i, dynamicOffset);
            UBO ubo = ubos.get(i);
            ubo.update();
            uniformBuffers.uploadUBO(ubo.getBuffer(), dynamicOffset, imageIndex);
        }
        long descriptorSet = boundPipeline.getOrCreateDescriptorSet(imageIndex, uniformBuffers);
        drawDS.put(0, descriptorSet);
        IntBuffer pDynOffsets = null;
        if (uboCount > 0) {
            drawDynOffsets.limit(uboCount);
            pDynOffsets = drawDynOffsets;
        }
        vkCmdBindDescriptorSets(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS,
                boundPipeline.getLayout(), 0, drawDS, pDynOffsets);
        if (uboCount > 0) {
            drawDynOffsets.limit(drawDynOffsets.capacity());
        }

        // Bind persistent VBO directly (no per-frame copy!)
        long vbId = persistentVB.getId();
        long vbOffset = 0; // persistent VBO starts at 0
        if (vbId != lastBoundVB || vbOffset != lastBoundVBOffset) {
            drawVBId.put(0, vbId);
            drawVBOffset.put(0, vbOffset);
            vkCmdBindVertexBuffers(commandBuffer, 0, drawVBId, drawVBOffset);
            lastBoundVB = vbId;
            lastBoundVBOffset = vbOffset;
        }

        // Bind index buffer
        IndexBuffer ib = quadsIndexBuffer.getIndexBuffer();
        long ibId = ib.getId();
        if (ibId != lastBoundIB) {
            vkCmdBindIndexBuffer(commandBuffer, ibId, ib.getOffset(), VK_INDEX_TYPE_UINT16);
            lastBoundIB = ibId;
        }

        // Draw visible direction groups — merge contiguous groups into single draw calls
        // to minimize vkCmdDrawIndexed calls (from up to 7 down to 1-3 typically)
        int mergedStartQuad = -1;
        int mergedQuadCount = 0;
        for (int d = 0; d < 7; d++) {
            boolean visible = (faceMask & (1 << d)) != 0 && dirQuadCount[d] > 0;
            if (visible) {
                if (mergedStartQuad < 0) {
                    // Start new merged range
                    mergedStartQuad = dirStartQuad[d];
                    mergedQuadCount = dirQuadCount[d];
                } else if (dirStartQuad[d] == mergedStartQuad + mergedQuadCount) {
                    // Contiguous — extend merged range
                    mergedQuadCount += dirQuadCount[d];
                } else {
                    // Gap — flush previous merged range
                    vkCmdDrawIndexed(commandBuffer, mergedQuadCount * 6, 1, 0, mergedStartQuad * 4, 0);
                    mergedStartQuad = dirStartQuad[d];
                    mergedQuadCount = dirQuadCount[d];
                }
            }
        }
        // Flush last merged range
        if (mergedQuadCount > 0) {
            vkCmdDrawIndexed(commandBuffer, mergedQuadCount * 6, 1, 0, mergedStartQuad * 4, 0);
        }

        currentIndex++;
    }

    public void uploadAndBindUBOs(Pipeline pipeline) {
        VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);

        // Upload UBOs and collect dynamic offsets
        List<UBO> ubos = pipeline.getUBOs();
        int uboCount = ubos.size();
        for (int i = 0; i < uboCount; i++) {
            int dynamicOffset = uniformBuffers.getUsedBytes();
            drawDynOffsets.put(i, dynamicOffset);
            UBO ubo = ubos.get(i);
            ubo.update();
            uniformBuffers.uploadUBO(ubo.getBuffer(), dynamicOffset, imageIndex);
        }

        long descriptorSet = pipeline.getOrCreateDescriptorSet(imageIndex, uniformBuffers);

        drawDS.put(0, descriptorSet);
        IntBuffer pDynOffsets = null;
        if (uboCount > 0) {
            drawDynOffsets.limit(uboCount);
            pDynOffsets = drawDynOffsets;
        }
        vkCmdBindDescriptorSets(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS,
                pipeline.getLayout(), 0, drawDS, pDynOffsets);
        if (uboCount > 0) {
            drawDynOffsets.limit(drawDynOffsets.capacity());
        }
    }

    // Combined UBO upload + vertex/index bind + draw — zero per-draw allocation.
    // Uses pre-allocated native buffers + dynamic UBO offsets + redundant bind elimination.
    private void uploadBindAndDraw(Pipeline pipeline, VertexBuffer vertexBuffer, IndexBuffer indexBuffer, int indexCount) {
        VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);

        // Upload UBOs and collect dynamic offsets
        List<UBO> ubos = pipeline.getUBOs();
        int uboCount = ubos.size();
        for (int i = 0; i < uboCount; i++) {
            int dynamicOffset = uniformBuffers.getUsedBytes();
            drawDynOffsets.put(i, dynamicOffset);
            UBO ubo = ubos.get(i);
            ubo.update();
            uniformBuffers.uploadUBO(ubo.getBuffer(), dynamicOffset, imageIndex);
        }

        // Get or create descriptor set (cached per texture identity — 98% hit rate)
        long descriptorSet = pipeline.getOrCreateDescriptorSet(imageIndex, uniformBuffers);

        // Bind descriptor set with dynamic offsets
        drawDS.put(0, descriptorSet);
        IntBuffer pDynOffsets = null;
        if (uboCount > 0) {
            drawDynOffsets.limit(uboCount);
            pDynOffsets = drawDynOffsets;
        }
        vkCmdBindDescriptorSets(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS,
                pipeline.getLayout(), 0, drawDS, pDynOffsets);
        if (uboCount > 0) {
            drawDynOffsets.limit(drawDynOffsets.capacity());
        }

        // Skip redundant vertex buffer binds
        long vbId = vertexBuffer.getId();
        long vbOffset = vertexBuffer.getOffset();
        if (vbId != lastBoundVB || vbOffset != lastBoundVBOffset) {
            drawVBId.put(0, vbId);
            drawVBOffset.put(0, vbOffset);
            vkCmdBindVertexBuffers(commandBuffer, 0, drawVBId, drawVBOffset);
            lastBoundVB = vbId;
            lastBoundVBOffset = vbOffset;
        }

        // Skip redundant index buffer binds (all QUADS share one IB — 99.9% skip)
        long ibId = indexBuffer.getId();
        if (ibId != lastBoundIB) {
            vkCmdBindIndexBuffer(commandBuffer, ibId, indexBuffer.getOffset(), VK_INDEX_TYPE_UINT16);
            lastBoundIB = ibId;
        }

        vkCmdDrawIndexed(commandBuffer, indexCount, 1, 0, 0, 0);
    }

    public void drawIndexed(VertexBuffer vertexBuffer, IndexBuffer indexBuffer, int indexCount) {
        try (MemoryStack stack = stackPush()) {
            VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);

            LongBuffer vertexBuffers = stack.longs(vertexBuffer.getId());
            LongBuffer offsets = stack.longs(vertexBuffer.getOffset());
            vkCmdBindVertexBuffers(commandBuffer, 0, vertexBuffers, offsets);

            vkCmdBindIndexBuffer(commandBuffer, indexBuffer.getId(), indexBuffer.getOffset(), VK_INDEX_TYPE_UINT16);
            vkCmdDrawIndexed(commandBuffer, indexCount, 1, 0, 0, 0);
        }
    }

    public void bindPipeline(Pipeline pipeline) {
        cachedPipelineState.update(currentBlendState, VRenderSystem.getDepthState(), currentLogicOpState, VRenderSystem.getColorMask());
        long handle = pipeline.getHandle(cachedPipelineState);

        // Skip bind if same pipeline+state already bound
        if (handle == lastBoundPipelineId && pipeline == lastBoundPipelineHandle) {
            return;
        }

        VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);
        vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
        lastBoundPipelineHandle = pipeline;
        lastBoundPipelineId = handle;
        trackPipeline(pipeline);
    }

    public void pushConstants(Pipeline pipeline) {
        VkCommandBuffer commandBuffer = commandBuffers.get(imageIndex);

        PushConstant pushConstant = pipeline.getPushConstant();
        pushConstant.update();
        vkCmdPushConstants(commandBuffer, pipeline.getLayout(), VK_SHADER_STAGE_VERTEX_BIT, 0, pushConstant.getBuffer());
    }

    public static void setDepthBias(float units, float factor) {
        VkCommandBuffer commandBuffer = commandBuffers.get(INSTANCE.imageIndex);
        vkCmdSetDepthBias(commandBuffer, units, 0.0f, factor);
    }

    public static void clearAttachments(int v) {
        if (skipRendering) return;

        VkCommandBuffer commandBuffer = commandBuffers.get(INSTANCE.imageIndex);

        try (MemoryStack stack = stackPush()) {
            VkClearValue colorValue = VkClearValue.callocStack(stack);
            colorValue.color().float32(VRenderSystem.clearColor);

            VkClearValue depthValue = VkClearValue.callocStack(stack);
            depthValue.depthStencil().depth(VRenderSystem.clearDepth);

            int attachmentsCount;
            VkClearAttachment.Buffer pAttachments;
            if (v == 0x100) {
                attachmentsCount = 1;
                pAttachments = VkClearAttachment.callocStack(attachmentsCount, stack);
                VkClearAttachment clearDepth = pAttachments.get(0);
                clearDepth.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
                clearDepth.clearValue(depthValue);
            } else if (v == 0x4000) {
                attachmentsCount = 1;
                pAttachments = VkClearAttachment.callocStack(attachmentsCount, stack);
                VkClearAttachment clearColor = pAttachments.get(0);
                clearColor.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                clearColor.colorAttachment(0);
                clearColor.clearValue(colorValue);
            } else if (v == 0x4100) {
                attachmentsCount = 2;
                pAttachments = VkClearAttachment.callocStack(attachmentsCount, stack);
                VkClearAttachment clearColor = pAttachments.get(0);
                clearColor.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                clearColor.clearValue(colorValue);
                VkClearAttachment clearDepth = pAttachments.get(1);
                clearDepth.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
                clearDepth.clearValue(depthValue);
            } else {
                throw new RuntimeException("unexpected value");
            }

            VkRect2D renderArea = VkRect2D.callocStack(stack);
            renderArea.offset(VkOffset2D.callocStack(stack).set(0, 0));
            renderArea.extent(getSwapchainExtent());

            VkClearRect.Buffer pRect = VkClearRect.callocStack(1, stack);
            pRect.get(0).rect(renderArea);
            pRect.get(0).layerCount(1);

            vkCmdClearAttachments(commandBuffer, pAttachments, pRect);
        }
    }

    public static void setViewport(int x, int y, int width, int height) {
        try (MemoryStack stack = stackPush()) {
            VkViewport.Buffer viewport = VkViewport.callocStack(1, stack);
            viewport.x(x);
            viewport.y(height + y);
            viewport.width(width);
            viewport.height(-height);
            viewport.minDepth(0.0f);
            viewport.maxDepth(1.0f);

            vkCmdSetViewport(commandBuffers.get(INSTANCE.imageIndex), 0, viewport);
        }
    }

    public static void pushDebugSection(String s) {}
    public static void popDebugSection() {}
    public static void popPushDebugSection(String s) {
        popDebugSection();
        pushDebugSection(s);
    }

    // --- Entity draw batch accumulation ---
    // All cuboid faces within a ModelPart share the same MVP, pipeline, and textures.
    // Instead of 6 separate draw calls per cuboid, we accumulate vertex data and
    // submit one draw call per ModelPart.

    public static void beginBatch() {
        batchActive = true;
        batchVtxCount = 0;
        batchPipelineReady = false;
    }

    public static boolean isBatching() {
        return batchActive;
    }

    public static boolean isBatchPipelineReady() {
        return batchPipelineReady;
    }

    public static int getBatchVtxCount() {
        return batchVtxCount;
    }

    public static void setupBatchPipeline(Pipeline pipeline, VertexFormat format, int drawMode) {
        batchPipeline = pipeline;
        batchFormat = format;
        batchDrawMode = drawMode;
        batchVtxSize = format.getVertexSize();
        batchPipelineReady = true;
    }

    public static void accumulateBatch(ByteBuffer data, int vtxCount) {
        int dataSize = vtxCount * batchVtxSize;
        int curSize = batchVtxCount * batchVtxSize;
        int needed = curSize + dataSize;

        if (batchBuf == null || needed > batchBufCap) {
            int newCap = Math.max(needed, Math.max(batchBufCap * 2, 32768));
            if (batchBuf != null) {
                // memRealloc can extend in-place — avoids copy when possible
                batchBuf.limit(batchBuf.capacity());
                batchBuf.position(0);
                batchBuf = MemoryUtil.memRealloc(batchBuf, newCap);
            } else {
                batchBuf = MemoryUtil.memAlloc(newCap);
            }
            batchBufCap = newCap;
        }

        batchBuf.position(curSize);
        batchBuf.put(data);
        batchVtxCount += vtxCount;
    }

    // Flush accumulated batch as one draw call.
    // Called at end of drawCuboids() in ModelPartMixin.
    public void flushBatch() {
        batchActive = false;
        if (!batchPipelineReady || batchVtxCount <= 0) return;
        if (!isRenderPassActive()) return;

        setBoundPipeline(batchPipeline);

        batchBuf.position(0);
        batchBuf.limit(batchVtxCount * batchVtxSize);

        draw(batchBuf, batchDrawMode, batchFormat, batchVtxCount);
        currentIndex++;
    }
}
