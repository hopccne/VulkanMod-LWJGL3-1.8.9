package net.vulkanmod.mixin.render;

import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormatElement;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Drawer;
import net.vulkanmod.vulkan.Pipeline;
import net.vulkanmod.vulkan.PipelineManager;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.async.AsyncChunkMesher;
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
import java.util.List;
import java.util.concurrent.Future;

@Mixin(net.minecraft.client.render.VertexBuffer.class)
public class VertexBufferMixin {

    @Shadow private int size;
    @Shadow private VertexFormat format;

    // Persistent VBO: uploaded once in onData(), reused every frame in onDraw().
    // Eliminates per-frame vertex copy which is the #1 bottleneck in dense block areas.
    @Unique private net.vulkanmod.vulkan.memory.VertexBuffer persistentVB;
    @Unique private int persistentVertexCount;

    // CPU face culling data (getMask pattern)
    // Directions: 0=DOWN(-Y), 1=UP(+Y), 2=NORTH(-Z), 3=SOUTH(+Z), 4=WEST(-X), 5=EAST(+X), 6=UNDEFINED
    @Unique private int[] dirQuadCounts;
    @Unique private int[] dirStartQuad;
    @Unique private boolean hasFaceCulling = false;

    // Temp buffer for reordering — reused across onData calls to avoid GC pressure
    @Unique private byte[] reorderTemp;

    // Reusable off-heap upload buffer — avoids ByteBuffer.allocateDirect per chunk upload
    @Unique private ByteBuffer uploadBuf;
    @Unique private int uploadBufCapacity;

    // Fallback capture for pre-Vulkan init data calls
    @Unique private ByteBuffer capturedVertexData;
    @Unique private int capturedVertexCount;

    // Reusable arrays for face classification — avoids per-chunk alloc/GC
    @Unique private int[] quadDirsTemp;
    @Unique private int[] dirCountsTemp = new int[7];
    @Unique private int[] dirStartTemp = new int[7];
    @Unique private int[] dirCurrentTemp = new int[7];

    // Async mesh processing — offloads face classification to worker threads
    @Unique private Future<AsyncChunkMesher.MeshResult> asyncMeshFuture;

    @Inject(method = "data", at = @At("HEAD"))
    private void onData(ByteBuffer buffer, CallbackInfo ci) {
        if (buffer == null || buffer.remaining() <= 0) return;

        int dataSize = buffer.remaining();
        int vertexSize = this.format != null ? this.format.getVertexSize() : 0;
        if (vertexSize <= 0) return;

        int vertexCount = dataSize / vertexSize;
        int pos = buffer.position();
        hasFaceCulling = false;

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

        // Try face direction classification for CPU culling
        int normalOffset = findNormalOffset(this.format);
        int quadCount = vertexCount / 4;
        int quadBytes = 4 * vertexSize;

        if (normalOffset >= 0 && quadCount > 0) {
            // ASYNC PATH: Submit face classification to worker thread
            asyncMeshFuture = AsyncChunkMesher.getInstance().submitMeshTask(
                    buffer, vertexCount, vertexSize, normalOffset);

            // Mark as pending — will be resolved in onDraw() or next onData()
            persistentVertexCount = 0;
            hasFaceCulling = false;
        } else {
            // No normals — upload raw data to persistent VBO using reusable buffer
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
        }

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
        // Free old persistent VB if exists and too small
        if (persistentVB != null && persistentVB.getUsedBytes() > 0) {
            // Mark old for deferred free (GPU may still be reading it)
            net.vulkanmod.vulkan.memory.MemoryManager.addToFreeable(persistentVB);
            persistentVB = null;
        }

        if (persistentVB == null) {
            persistentVB = new net.vulkanmod.vulkan.memory.VertexBuffer(dataSize, net.vulkanmod.vulkan.memory.MemoryTypes.GPU_MEM);
        }
        persistentVB.reset();
        persistentVB.uploadWholeBuffer(data);
    }

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private void onDraw(int mode, CallbackInfo ci) {
        if (!Initializer.vulkanReady) return;
        ci.cancel();

        // Resolve async mesh result if pending
        if (asyncMeshFuture != null && asyncMeshFuture.isDone()) {
            try {
                AsyncChunkMesher.MeshResult result = asyncMeshFuture.get();
                asyncMeshFuture = null;

                // Upload result to persistent VBO on main thread (requires Vulkan context)
                ByteBuffer wrapped = getUploadBuffer(result.vertexData.length);
                wrapped.put(result.vertexData);
                wrapped.flip();
                uploadToPersistentVB(wrapped, result.vertexData.length);
                persistentVertexCount = result.vertexCount;

                if (result.hasFaceCulling) {
                    dirQuadCounts = result.dirQuadCounts;
                    dirStartQuad = result.dirStartQuad;
                    hasFaceCulling = true;
                } else {
                    hasFaceCulling = false;
                }
            } catch (Exception e) {
                asyncMeshFuture = null;
                // Fallback: chunk will use whatever data was last uploaded
            }
        }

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

        if (persistentVB == null || persistentVertexCount <= 0) return;

        Drawer drawer = Drawer.getInstance();
        if (!drawer.isRenderPassActive()) return;

        if (mode != 7 && mode != 6 && mode != 5 && mode != 4) return;

        Pipeline pipeline = PipelineManager.getInstance().getPipelineForFormat(this.format);
        if (pipeline == null) return;

        // Must use GL sync here: MC 1.8.9's renderLayer() positions chunks via
        // direct GL11.glTranslated() which bypasses GlStateManager hooks, so the
        // software matrix stack doesn't have per-chunk translation. Reading GL
        // modelview per chunk draw (~100-500/frame) is acceptable — the bottleneck
        // was tessellator draws (thousands/frame) which still use the fast path.
        VRenderSystem.calculateMVPWithGLSync();

        int samplerCount = pipeline.getSamplers().size();
        if (samplerCount > 0) {
            GLTextureCache.syncBoundTexture();
            if (samplerCount > 1) {
                GLTextureCache.syncLightmapTexture();
            }
        }

        Drawer.setBoundPipeline(pipeline);

        if (hasFaceCulling && mode == 7 && dirQuadCounts != null) {
            int faceMask = computeFaceMask();
            drawer.drawPersistentFaceCulled(persistentVB, mode, this.format,
                    persistentVertexCount, dirStartQuad, dirQuadCounts, faceMask);
        } else {
            // Persistent draw — no per-frame vertex copy
            drawer.drawPersistent(persistentVB, persistentVertexCount, mode, this.format);
        }

    }

    @Unique
    private int computeFaceMask() {
        // Extract camera position in chunk-local space from GL modelview.
        // calculateMVPWithGLSync() already read the chunk's GL modelview,
        // and saveCameraModelView() saved the camera-only inverse in setupTerrain.
        float[] cam = VRenderSystem.getChunkCameraOffset();
        float cx = cam[0], cy = cam[1], cz = cam[2];

        int mask = (1 << 6); // UNDEFINED always visible
        if (cy < 16) mask |= (1 << 0); // DOWN
        if (cy > 0)  mask |= (1 << 1); // UP
        if (cz < 16) mask |= (1 << 2); // NORTH
        if (cz > 0)  mask |= (1 << 3); // SOUTH
        if (cx < 16) mask |= (1 << 4); // WEST
        if (cx > 0)  mask |= (1 << 5); // EAST
        return mask;
    }

    @Unique
    private static int findNormalOffset(VertexFormat format) {
        if (format == null) return -1;
        List<VertexFormatElement> elements = format.getElements();
        int offset = 0;
        for (VertexFormatElement element : elements) {
            if (element.getType() == VertexFormatElement.Type.NORMAL) {
                return offset;
            }
            offset += element.getSize();
        }
        return -1;
    }

    @Unique
    private static int classifyNormal(byte nx, byte ny, byte nz) {
        int ax = nx < 0 ? -nx : nx;
        int ay = ny < 0 ? -ny : ny;
        int az = nz < 0 ? -nz : nz;
        if (ax == 0 && ay == 0 && az == 0) return 6;
        if (ay >= ax && ay >= az) return ny > 0 ? 1 : 0;
        if (ax >= ay && ax >= az) return nx > 0 ? 5 : 4;
        return nz > 0 ? 3 : 2;
    }
}
