package net.vulkanmod.mixin.render;

import net.minecraft.client.render.VertexFormat;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Drawer;
import net.vulkanmod.vulkan.Pipeline;
import net.vulkanmod.vulkan.PipelineManager;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.texture.GLTextureCache;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

@Mixin(net.minecraft.client.render.VertexBuffer.class)
public class VertexBufferMixin {

    @Shadow private int size;
    @Shadow private VertexFormat format;

    // Persistent VBO: uploaded once in onData(), reused every frame in onDraw().
    // Eliminates per-frame vertex copy which is the #1 bottleneck in dense block areas.
    @Unique private net.vulkanmod.vulkan.memory.VertexBuffer persistentVB;
    @Unique private int persistentVertexCount;

    // Slot inside the shared chunk arena. When non-null the mesh lives in the arena and this
    // chunk can join the batched (indirect multi-draw) terrain pass; persistentVB is then unused.
    @Unique private net.vulkanmod.vulkan.memory.ChunkArena.Slot arenaSlot;
    @Unique private net.vulkanmod.vulkan.memory.ChunkArena arena;

    // Reusable off-heap upload buffer — avoids ByteBuffer.allocateDirect per chunk upload
    @Unique private ByteBuffer uploadBuf;
    @Unique private int uploadBufCapacity;

    // Fallback capture for pre-Vulkan init data calls
    @Unique private ByteBuffer capturedVertexData;
    @Unique private int capturedVertexCount;

    @Inject(method = "data", at = @At("HEAD"))
    private void onData(ByteBuffer buffer, CallbackInfo ci) {
        if (buffer == null || buffer.remaining() <= 0) return;

        int dataSize = buffer.remaining();
        int vertexSize = this.format != null ? this.format.getVertexSize() : 0;
        if (vertexSize <= 0) return;

        int vertexCount = dataSize / vertexSize;
        int pos = buffer.position();

        // Before Vulkan is ready, just capture raw data (no persistent VBO possible)
        if (!Initializer.vulkanReady) {
            capturedVertexCount = vertexCount;
            if (capturedVertexData == null || capturedVertexData.capacity() < dataSize) {
                capturedVertexData = ByteBuffer.allocateDirect(dataSize).order(ByteOrder.nativeOrder());
            }
            capturedVertexData.clear();
            capturedVertexData.put(buffer);
            capturedVertexData.flip();
            buffer.position(pos);
            return;
        }

        // Direct upload. Face-direction culling used to live here: quads were classified by
        // facing on a worker thread, reordered into per-direction runs, and whole directions
        // were skipped based on where the camera sat relative to the section.
        //
        // It is gone because the visibility test it relied on is only sound for flat faces
        // exactly aligned to an axis, and Minecraft's chunk meshes are full of geometry that is
        // not: stairs, slabs, fences, rails, plants, and every model with a bevelled edge. The
        // fixes for that kept shrinking what could safely be culled while the false negatives
        // kept coming back, and the remaining benefit -- vertex fetch and vertex shading on
        // back-facing quads, which the GPU discards at rasterisation anyway -- never justified
        // dropping geometry the player could see.
        //
        // Removing it also puts terrain back on the synchronous path, so a rebuilt chunk shows
        // up in the same frame instead of waiting a worker round trip, and the per-chunk heap
        // copies that round trip needed are gone with it.
        int oldPos2 = buffer.position();
        buffer.position(pos);
        ByteBuffer copy = getUploadBuffer(dataSize);
        int savedLimit = buffer.limit();
        buffer.limit(pos + dataSize);
        copy.put(buffer);
        copy.flip();
        buffer.limit(savedLimit);
        buffer.position(oldPos2);

        uploadToPersistentVB(copy, dataSize);
        persistentVertexCount = vertexCount;

        buffer.position(pos);
    }

    @Unique
    private ByteBuffer getUploadBuffer(int needed) {
        if (uploadBuf == null || uploadBufCapacity < needed) {
            if (uploadBuf != null) MemoryUtil.memFree(uploadBuf);
            uploadBufCapacity = Math.max(needed, uploadBufCapacity * 2);
            uploadBuf = MemoryUtil.memAlloc(uploadBufCapacity);
        }
        uploadBuf.clear();
        return uploadBuf;
    }

    @Unique
    private void uploadToPersistentVB(ByteBuffer data, int dataSize) {
        // Preferred path: suballocate out of the arena shared by every chunk of this stride, so
        // one vertex bind covers the whole terrain batch.
        int vertexSize = this.format != null ? this.format.getVertexSize() : 0;
        if (vertexSize > 0 && Drawer.getInstance().isBatchingAvailable()) {
            arena = net.vulkanmod.vulkan.memory.ChunkArena.forStride(vertexSize);
            net.vulkanmod.vulkan.memory.ChunkArena.Slot slot =
                    arena.allocate(arenaSlot, dataSize / vertexSize);
            if (slot != null) {
                arenaSlot = slot;
                arena.upload(slot, data);
                if (persistentVB != null) {
                    net.vulkanmod.vulkan.memory.MemoryManager.addToFreeable(persistentVB);
                    persistentVB = null;
                }
                return;
            }
            // Arena could not grow -- fall through to a private buffer for this chunk.
        }

        if (arenaSlot != null) {
            if (arena != null) arena.free(arenaSlot);
            arenaSlot = null;
        }


        // Reuse the existing allocation whenever the new mesh still fits. Chunks are rebuilt
        // constantly while walking, and reallocating here meant a vmaCreateBuffer (plus a
        // deferred free, plus VMA fragmentation) for every single rebuild -- even when the
        // mesh grew by a handful of bytes.
        if (persistentVB != null && persistentVB.getSize() < dataSize) {
            // Genuinely too small: retire it (the GPU may still be reading it this frame) and
            // grow with headroom so the next few rebuilds land in the reuse path above.
            net.vulkanmod.vulkan.memory.MemoryManager.addToFreeable(persistentVB);
            persistentVB = null;
        }

        if (persistentVB == null) {
            int capacity = dataSize + (dataSize >> 1); // 1.5x headroom
            persistentVB = new net.vulkanmod.vulkan.memory.VertexBuffer(
                    capacity, net.vulkanmod.vulkan.memory.MemoryTypes.GPU_MEM);
        }
        persistentVB.reset();
        persistentVB.uploadWholeBuffer(data);
    }

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private void onDraw(int mode, CallbackInfo ci) {
        if (!Initializer.vulkanReady) return;
        ci.cancel();

        // If persistent VBO not yet created (data was captured before Vulkan init),
        // try to upload now
        if (persistentVB == null && capturedVertexData != null && capturedVertexCount > 0) {
            int vs = this.format.getVertexSize();
            capturedVertexData.position(0);
            capturedVertexData.limit(capturedVertexCount * vs);
            uploadToPersistentVB(capturedVertexData, capturedVertexCount * vs);
            persistentVertexCount = capturedVertexCount;
            capturedVertexData = null;
        }

        if ((persistentVB == null && arenaSlot == null) || persistentVertexCount <= 0) return;

        Drawer drawer = Drawer.getInstance();
        if (!drawer.isRenderPassActive()) return;

        if (mode != 7 && mode != 6 && mode != 5 && mode != 4) return;

        Pipeline pipeline = PipelineManager.getInstance().getPipelineForFormat(this.format);
        if (pipeline == null) return;

        // The GL modelview still has to be read here for every chunk.
        //
        // It looks redundant -- the chunk translation does go through GlStateManager
        // (AbstractChunkRenderManager.method_9770 calls translatef inside push/popMatrix, all
        // hooked), so in theory VRenderSystem's software stack already has it. Dropping the read
        // on that reasoning broke the view: the camera ended up inside the terrain. The read is
        // not only computing a matrix, it is *repairing* the software stack every chunk, which
        // drifts from real GL state. Keep it until the stack itself is trustworthy.
        //
        // What did change: the read now yields a 12-byte ChunkOffset push constant instead of a
        // per-chunk MVP, so every chunk in the layer shares one UBO slot and one descriptor set.
        boolean chunkOffsetPath = VRenderSystem.prepareChunkDraw();
        if (!chunkOffsetPath) {
            // Camera matrix not established yet (drawn outside a world render pass) -- fall back
            // to folding the translation into the MVP, with a zero offset so the shader agrees.
            VRenderSystem.clearChunkOffset();
            VRenderSystem.calculateMVPWithGLSync();
        }

        int samplerCount = pipeline.getSamplers().size();
        if (samplerCount > 0) {
            GLTextureCache.syncBoundTexture();
            if (samplerCount > 1) {
                GLTextureCache.syncLightmapTexture();
            }
        }

        Drawer.setBoundPipeline(pipeline);

        if (arenaSlot != null && mode == 7 && chunkOffsetPath && drawer.isBatchingAvailable()) {
            // Batched: no command is recorded here, the whole layer is emitted in one
            // vkCmdDrawIndexedIndirect when the batch is flushed.
            drawer.drawChunkBatched(arenaSlot, persistentVertexCount, this.format,
                    VRenderSystem.getChunkOffsetX(), VRenderSystem.getChunkOffsetY(),
                    VRenderSystem.getChunkOffsetZ());
        } else if (arenaSlot != null && mode == 7) {
            // In the arena but not batchable this frame (no camera matrix yet, or the frame's
            // indirect storage is full). Falling through to persistentVB would draw nothing,
            // since the arena path frees it.
            drawer.drawChunkFromArena(arenaSlot, persistentVertexCount);
        } else if (persistentVB != null) {
            drawer.drawPersistent(persistentVB, persistentVertexCount, mode, this.format);
        }

        // Leave the offset at zero so any non-terrain draw sharing this pipeline is unaffected.
        if (chunkOffsetPath) VRenderSystem.clearChunkOffset();
    }

    @Inject(method = "delete", at = @At("HEAD"))
    private void onDelete(CallbackInfo ci) {
        // Chunks are deleted constantly as the player moves. Without this the arena slot is
        // never returned and the arena grows until it can no longer be doubled.
        if (arenaSlot != null) {
            if (arena != null) arena.free(arenaSlot);
            arenaSlot = null;
        }
        if (persistentVB != null) {
            net.vulkanmod.vulkan.memory.MemoryManager.addToFreeable(persistentVB);
            persistentVB = null;
        }
        if (uploadBuf != null) {
            MemoryUtil.memFree(uploadBuf);
            uploadBuf = null;
            uploadBufCapacity = 0;
        }
        persistentVertexCount = 0;
    }




}
