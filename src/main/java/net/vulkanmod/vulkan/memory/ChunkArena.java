package net.vulkanmod.vulkan.memory;

import net.vulkanmod.Initializer;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Device-local storage for chunk meshes, split into fixed-size regions.
 *
 * <p>An indirect multi-draw cannot rebind anything between its commands, so every chunk in one
 * batch has to live in the same buffer and pick its mesh through {@code vertexOffset}. That is
 * why meshes are pooled rather than each owning a buffer.
 *
 * <p>Storage grows by adding regions, never by reallocating. The previous design was one buffer
 * that grew 1.5x with a full GPU copy of the old contents; at render distance 12 that meant six
 * growths during world load and, on the last of them, copying 212 MB in the middle of a frame --
 * which showed up as a multi-second stall. Regions cap the cost of growing at "allocate one more
 * buffer" and cap the waste at one partly-filled region, instead of up to a third of the total.
 *
 * <p>The batcher flushes when the region changes, so a layer spanning N regions costs N indirect
 * draws rather than one. With regions this size that is a handful, against the several hundred
 * individual draws the batching replaced.
 */
public class ChunkArena {

    /** One arena per vertex stride -- meshes of different formats cannot share a binding. */
    private static final Map<Integer, ChunkArena> ARENAS = new HashMap<>();

    /** Bytes per region. Big enough that a layer rarely spans many, small enough to not overshoot. */
    private static final int REGION_BYTES = 32 * 1024 * 1024;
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
            for (Region region : arena.regions) {
                MemoryManager.addToFreeable(region.buffer);
            }
            arena.regions.clear();
        }
        ARENAS.clear();
    }

    /** Advances the quarantine clock; call once per frame. */
    public static void tickAll() {
        for (ChunkArena arena : ARENAS.values()) arena.tick();
    }

    private static class Range {
        int start;  // in vertices, within the region
        int length;
        Range(int start, int length) { this.start = start; this.length = length; }
    }

    private static class Region {
        final VertexBuffer buffer;
        final int capacityVertices;
        final List<Range> freeList = new ArrayList<>();

        Region(int stride, int capacityVertices) {
            this.capacityVertices = capacityVertices;
            this.buffer = new VertexBuffer(capacityVertices * stride, MemoryTypes.GPU_MEM);
            this.freeList.add(new Range(0, capacityVertices));
        }
    }

    public static class Slot {
        final Region region;
        /** Index of the first vertex within the region: the value to pass as vertexOffset. */
        public final int baseVertex;
        public final int vertexCapacity;
        /** Vertices actually written; may be less than the capacity after a smaller rebuild. */
        public int vertexCount;

        Slot(Region region, int baseVertex, int vertexCapacity) {
            this.region = region;
            this.baseVertex = baseVertex;
            this.vertexCapacity = vertexCapacity;
        }

        /** The buffer to bind for this slot. Two slots share a batch only if these match. */
        public VertexBuffer getBuffer() { return region.buffer; }
    }

    private final int stride;
    private final int regionVertices;
    private final List<Region> regions = new ArrayList<>();
    private final List<Slot> retiring = new ArrayList<>();
    private final List<Integer> retiringAt = new ArrayList<>();
    private int frameCounter = 0;
    private int liveSlots = 0;
    private long usedVertices = 0;

    private ChunkArena(int stride) {
        this.stride = stride;
        this.regionVertices = Math.max(1, REGION_BYTES / stride);
        Initializer.LOGGER.info("[ChunkArena] stride {}: {} MB regions", stride, REGION_BYTES / (1024 * 1024));
    }

    public int getStride() { return stride; }

    /**
     * Allocates room for {@code vertexCount} vertices, reusing {@code existing} when it still
     * fits and is not wastefully oversized. Returns null if no region could take it.
     */
    public Slot allocate(Slot existing, int vertexCount) {
        if (vertexCount <= 0) return existing;

        if (existing != null
                && existing.vertexCapacity >= vertexCount
                // Hand the slot back when the mesh shrank enough to be worth reclaiming, so a
                // chunk that was once dense does not keep its whole allocation forever.
                && vertexCount * 2 >= existing.vertexCapacity) {
            usedVertices += vertexCount - existing.vertexCount;
            existing.vertexCount = vertexCount;
            return existing;
        }

        if (existing != null) free(existing);

        // Modest headroom so a slightly larger rebuild still hits the reuse path above.
        int request = vertexCount + (vertexCount >> 3);
        if (request > regionVertices) {
            Initializer.LOGGER.warn("[ChunkArena] mesh of {} vertices exceeds the {} vertex region size",
                    request, regionVertices);
            return null;
        }

        Slot slot = tryAllocate(request, vertexCount);
        if (slot != null) return slot;

        // Every region is full: add one. No copying, no reallocation of what already exists.
        try {
            regions.add(new Region(stride, regionVertices));
        } catch (Exception e) {
            Initializer.LOGGER.error("[ChunkArena] could not add a region for stride {}", stride, e);
            return null;
        }
        Initializer.LOGGER.info("[ChunkArena] stride {}: {} regions ({} MB), {} live slots, {} MB of mesh data",
                stride, regions.size(), (long) regions.size() * REGION_BYTES / (1024 * 1024),
                liveSlots, usedVertices * stride / (1024 * 1024));

        return tryAllocate(request, vertexCount);
    }

    private Slot tryAllocate(int request, int vertexCount) {
        for (int r = 0; r < regions.size(); r++) {
            Region region = regions.get(r);
            List<Range> freeList = region.freeList;

            for (int i = 0; i < freeList.size(); i++) {
                Range range = freeList.get(i);
                if (range.length < request) continue;

                Slot slot = new Slot(region, range.start, request);
                slot.vertexCount = vertexCount;

                if (range.length == request) {
                    freeList.remove(i);
                } else {
                    range.start += request;
                    range.length -= request;
                }

                liveSlots++;
                usedVertices += vertexCount;
                return slot;
            }
        }
        return null;
    }

    /** Queues a slot for reuse once the GPU can no longer be reading it. */
    public void free(Slot slot) {
        if (slot == null) return;
        retiring.add(slot);
        retiringAt.add(frameCounter + RETIRE_FRAMES);
        liveSlots--;
        usedVertices -= slot.vertexCount;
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
        List<Range> freeList = slot.region.freeList;
        int start = slot.baseVertex;
        int length = slot.vertexCapacity;

        // Insert sorted, then coalesce with the neighbours so the region does not fragment.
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

    public void upload(Slot slot, ByteBuffer data) {
        slot.region.buffer.uploadAt((long) slot.baseVertex * stride, data);
    }
}
