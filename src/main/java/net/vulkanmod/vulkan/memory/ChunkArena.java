package net.vulkanmod.vulkan.memory;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Drawer;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A single device-local vertex buffer shared by every chunk mesh of one vertex stride.
 *
 * <p>The point is not memory efficiency, it is that an indirect multi-draw cannot rebind
 * anything between its commands: one {@code vkCmdBindVertexBuffers} has to cover every chunk in
 * the batch, and each command then selects its own mesh through {@code vertexOffset}. That is
 * only possible if the meshes live in one buffer.
 *
 * <p>Allocation is in whole vertices so {@code vertexOffset} stays exact. The free list is
 * first-fit with coalescing, which is plenty for this workload: chunk meshes are freed and
 * reallocated at similar sizes, so the list stays short.
 */
public class ChunkArena {

    /** One arena per vertex stride -- meshes of different formats cannot share a binding. */
    private static final Map<Integer, ChunkArena> ARENAS = new HashMap<>();

    private static final int INITIAL_VERTICES = 1 << 20; // ~1M vertices
    /** Frames a freed slot is quarantined before reuse, so in-flight draws finish reading it. */
    private static final int RETIRE_FRAMES = 3;

    public static ChunkArena forStride(int stride) {
        ChunkArena arena = ARENAS.get(stride);
        if (arena == null) {
            arena = new ChunkArena(stride);
            ARENAS.put(stride, arena);
        }
        return arena;
    }

    public static void cleanUpAll() {
        for (ChunkArena arena : ARENAS.values()) {
            if (arena.buffer != null) MemoryManager.addToFreeable(arena.buffer);
        }
        ARENAS.clear();
    }

    /** Advances the quarantine clock; call once per frame. */
    public static void tickAll() {
        for (ChunkArena arena : ARENAS.values()) arena.tick();
    }

    public static class Slot {
        public final ChunkArena arena;
        /** Index of the first vertex, i.e. the value to pass as vertexOffset. */
        public int baseVertex;
        public int vertexCapacity;
        /** Vertices actually written; may be less than the capacity after a smaller rebuild. */
        public int vertexCount;

        Slot(ChunkArena arena, int baseVertex, int vertexCapacity) {
            this.arena = arena;
            this.baseVertex = baseVertex;
            this.vertexCapacity = vertexCapacity;
        }
    }

    private static class Range {
        int start;  // in vertices
        int length; // in vertices
        Range(int start, int length) { this.start = start; this.length = length; }
    }

    private final int stride;
    private VertexBuffer buffer;
    private int capacityVertices;
    private final List<Range> freeList = new ArrayList<>();
    private final List<Slot> retiring = new ArrayList<>();
    private final List<Integer> retiringAt = new ArrayList<>();
    private int frameCounter = 0;
    private int liveSlots = 0;

    private ChunkArena(int stride) {
        this.stride = stride;
        this.capacityVertices = INITIAL_VERTICES;
        this.buffer = new VertexBuffer(capacityVertices * stride, MemoryTypes.GPU_MEM);
        this.freeList.add(new Range(0, capacityVertices));
        Initializer.LOGGER.info("[ChunkArena] created for stride {} ({} MB)",
                stride, (long) capacityVertices * stride / (1024 * 1024));
    }

    public VertexBuffer getBuffer() { return buffer; }

    public int getStride() { return stride; }

    /**
     * Allocates room for {@code vertexCount} vertices, reusing {@code existing} when it is still
     * large enough. Returns null if the arena could not grow, in which case the caller must fall
     * back to a private buffer.
     */
    public Slot allocate(Slot existing, int vertexCount) {
        if (existing != null && existing.arena == this && existing.vertexCapacity >= vertexCount) {
            existing.vertexCount = vertexCount;
            return existing;
        }

        if (existing != null) free(existing);

        // Headroom, so the next rebuild of the same chunk hits the reuse path above.
        int request = vertexCount + (vertexCount >> 1);

        int idx = findFit(request);
        if (idx < 0) {
            if (!grow(request)) return null;
            idx = findFit(request);
            if (idx < 0) return null;
        }

        Range r = freeList.get(idx);
        Slot slot = new Slot(this, r.start, request);
        slot.vertexCount = vertexCount;

        if (r.length == request) {
            freeList.remove(idx);
        } else {
            r.start += request;
            r.length -= request;
        }
        liveSlots++;
        return slot;
    }

    private int findFit(int vertices) {
        for (int i = 0, n = freeList.size(); i < n; i++) {
            if (freeList.get(i).length >= vertices) return i;
        }
        return -1;
    }

    /** Queues a slot for reuse once the GPU can no longer be reading it. */
    public void free(Slot slot) {
        if (slot == null || slot.arena != this) return;
        retiring.add(slot);
        retiringAt.add(frameCounter + RETIRE_FRAMES);
        liveSlots--;
    }

    private void tick() {
        frameCounter++;
        for (int i = retiring.size() - 1; i >= 0; i--) {
            if (retiringAt.get(i) <= frameCounter) {
                release(retiring.remove(i));
                retiringAt.remove(i);
            }
        }
    }

    private void release(Slot slot) {
        int start = slot.baseVertex;
        int length = slot.vertexCapacity;

        // Insert sorted, then coalesce with the neighbours so the list does not fragment.
        int i = 0;
        while (i < freeList.size() && freeList.get(i).start < start) i++;
        freeList.add(i, new Range(start, length));

        if (i + 1 < freeList.size()) {
            Range cur = freeList.get(i), next = freeList.get(i + 1);
            if (cur.start + cur.length == next.start) {
                cur.length += next.length;
                freeList.remove(i + 1);
            }
        }
        if (i > 0) {
            Range prev = freeList.get(i - 1), cur = freeList.get(i);
            if (prev.start + prev.length == cur.start) {
                prev.length += cur.length;
                freeList.remove(i);
            }
        }
    }

    /**
     * Doubles the arena, copying the existing contents so every live slot keeps its baseVertex.
     * Invalidating instead would make the whole world vanish until it rebuilt.
     */
    private boolean grow(int neededVertices) {
        long target = (long) capacityVertices * 2;
        while (target - capacityVertices < neededVertices) target *= 2;

        // vertexOffset is a signed 32-bit value, and the byte size has to stay addressable.
        if (target > Integer.MAX_VALUE || target * stride > Integer.MAX_VALUE) {
            Initializer.LOGGER.warn("[ChunkArena] stride {} cannot grow past {} vertices", stride, capacityVertices);
            return false;
        }

        int newCapacity = (int) target;
        VertexBuffer newBuffer;
        try {
            newBuffer = new VertexBuffer(newCapacity * stride, MemoryTypes.GPU_MEM);
        } catch (Exception e) {
            Initializer.LOGGER.warn("[ChunkArena] growth to {} vertices failed", newCapacity, e);
            return false;
        }

        newBuffer.copyFrom(buffer, (long) capacityVertices * stride);
        MemoryManager.addToFreeable(buffer);

        // The tail beyond the old capacity is entirely free; merge it in.
        Range tail = new Range(capacityVertices, newCapacity - capacityVertices);
        if (!freeList.isEmpty()) {
            Range last = freeList.get(freeList.size() - 1);
            if (last.start + last.length == tail.start) {
                last.length += tail.length;
            } else {
                freeList.add(tail);
            }
        } else {
            freeList.add(tail);
        }

        this.buffer = newBuffer;
        this.capacityVertices = newCapacity;
        Initializer.LOGGER.info("[ChunkArena] stride {} grown to {} MB ({} live slots)",
                stride, (long) newCapacity * stride / (1024 * 1024), liveSlots);
        return true;
    }

    public void upload(Slot slot, ByteBuffer data) {
        buffer.uploadAt((long) slot.baseVertex * stride, data);
    }
}
