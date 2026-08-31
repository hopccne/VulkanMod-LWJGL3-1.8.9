package net.vulkanmod.vulkan;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.HashMap;
import java.util.Map;

/**
 * Skips entities that are completely hidden behind opaque blocks.
 *
 * <p>Minecraft frustum-culls entities but never occlusion-culls them, so a mob behind a wall is
 * still fully modelled, transformed and submitted. This walks the voxel grid from the camera to
 * a handful of points on the entity's bounding box; if every ray is blocked, the entity is not
 * drawn.
 *
 * <p>Deliberately single threaded and on the render thread: reading blocks from a worker would
 * race with chunk loading and world edits. It stays cheap through a per-entity cache with a
 * short lifetime plus a hard per-frame budget on how many entities may be re-tested, so the
 * cost is bounded no matter how many entities are in view. An entity that has not been tested
 * yet counts as visible, so the failure mode is "draws something it could have skipped".
 */
public class EntityOcclusionCuller {

    /** -Dvulkanmod.entitycull=false disables occlusion culling of entities. */
    public static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("vulkanmod.entitycull"));

    // Caching is deliberately asymmetric.
    //
    // A stale "visible" verdict costs one entity drawn that could have been skipped -- invisible
    // to the player. A stale "culled" verdict is a mob that has stepped out from behind a wall
    // and is missing from the screen, which is exactly what you notice. So visible verdicts are
    // cached generously and culled verdicts are re-checked almost immediately, and anything we
    // cannot re-check in time falls back to drawing.
    private static final int VISIBLE_LIFETIME_FRAMES = 10;
    private static final int CULLED_LIFETIME_FRAMES = 1;
    /** Beyond this a culled verdict is not trusted at all, budget or no budget. */
    private static final int CULLED_MAX_TRUST_FRAMES = 3;
    /** Camera movement (blocks, squared) that invalidates a culled verdict outright. */
    private static final double CAMERA_MOVE_INVALIDATE_SQ = 0.35 * 0.35;
    /** Entities re-tested per frame. Bounds the worst case in a crowded scene. */
    private static final int TESTS_PER_FRAME = 48;
    /** Bounding box is grown by this before testing, so grazing sight lines stay visible. */
    private static final double BOX_MARGIN = 0.25;
    /** Entities nearer than this are never culled -- rays get unreliable at point blank range. */
    private static final double MIN_CULL_DISTANCE_SQ = 4.0 * 4.0;
    /** Longest ray we are willing to walk, in voxels. */
    private static final int MAX_STEPS = 256;

    private static final class Entry {
        boolean visible = true;
        int frame = -1;
        double camX, camY, camZ;
    }

    private static final Map<Integer, Entry> cache = new HashMap<>();
    private static int frame = 0;
    private static int testsThisFrame = 0;

    public static int culledThisFrame = 0;
    public static int testedThisFrame = 0;

    public static void beginFrame() {
        frame++;
        testsThisFrame = 0;
        culledThisFrame = 0;
        testedThisFrame = 0;

        // Drop stale entries now and then so despawned entities do not accumulate.
        if ((frame & 0xFF) == 0) {
            cache.entrySet().removeIf(e -> frame - e.getValue().frame > 600);
        }
    }

    /** @return false only when the entity is known to be fully hidden. */
    public static boolean isVisible(Entity entity, double camX, double camY, double camZ) {
        if (!ENABLED || entity == null) return true;

        World world = entity.world;
        if (world == null) return true;

        // Entities that opt out of frustum culling do so because their rendering is not bounded
        // by their hitbox (beacon beams, the dragon, entities with attached geometry). Occlusion
        // culling them by that same hitbox would be wrong for the same reason.
        if (entity.ignoreCameraFrustum) return true;

        double ex = entity.x;
        double ey = entity.y + entity.height * 0.5;
        double ez = entity.z;

        double dx = ex - camX, dy = ey - camY, dz = ez - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq < MIN_CULL_DISTANCE_SQ) return true;

        Entry entry = cache.get(entity.getEntityId());
        int age = entry == null ? Integer.MAX_VALUE : frame - entry.frame;

        if (entry != null && entry.visible && age < VISIBLE_LIFETIME_FRAMES) {
            return true;
        }

        if (entry != null && !entry.visible) {
            // A culled verdict is only good while the camera has barely moved: stepping around a
            // corner reveals entities, and trusting the old answer would blank them out.
            double mdx = camX - entry.camX, mdy = camY - entry.camY, mdz = camZ - entry.camZ;
            boolean cameraStill = mdx * mdx + mdy * mdy + mdz * mdz < CAMERA_MOVE_INVALIDATE_SQ;
            if (cameraStill && age < CULLED_LIFETIME_FRAMES) {
                culledThisFrame++;
                return false;
            }
        }

        if (testsThisFrame >= TESTS_PER_FRAME) {
            // No budget left. Trust a very recent culled verdict, otherwise draw: an extra draw
            // is cheap, a missing mob is a bug.
            if (entry != null && !entry.visible && age < CULLED_MAX_TRUST_FRAMES) {
                culledThisFrame++;
                return false;
            }
            return true;
        }
        testsThisFrame++;
        testedThisFrame++;

        boolean visible = testVisibility(world, entity, camX, camY, camZ);

        if (entry == null) {
            entry = new Entry();
            cache.put(entity.getEntityId(), entry);
        }
        entry.visible = visible;
        entry.frame = frame;
        entry.camX = camX;
        entry.camY = camY;
        entry.camZ = camZ;

        if (!visible) culledThisFrame++;
        return visible;
    }

    private static boolean testVisibility(World world, Entity entity, double camX, double camY, double camZ) {
        double hw = entity.width * 0.5 + BOX_MARGIN;
        double h = entity.height;
        double ex = entity.x, ey = entity.y, ez = entity.z;

        // Centre first: it is the ray most likely to be clear, so most visible entities cost
        // exactly one walk.
        if (rayClear(world, camX, camY, camZ, ex, ey + h * 0.5, ez)) return true;

        // Then a grown box: all eight corners plus the mid-height ring. Culling only survives if
        // every one of them is blocked, so a mob peeking around a corner or through a one-block
        // gap still gets drawn. The margin also covers the entity moving before the next re-test.
        double x0 = ex - hw, x1 = ex + hw;
        double y0 = ey - BOX_MARGIN, y1 = ey + h + BOX_MARGIN, ym = ey + h * 0.5;
        double z0 = ez - hw, z1 = ez + hw;

        return rayClear(world, camX, camY, camZ, x0, y1, z0)
                || rayClear(world, camX, camY, camZ, x1, y1, z0)
                || rayClear(world, camX, camY, camZ, x0, y1, z1)
                || rayClear(world, camX, camY, camZ, x1, y1, z1)
                || rayClear(world, camX, camY, camZ, x0, y0, z0)
                || rayClear(world, camX, camY, camZ, x1, y0, z0)
                || rayClear(world, camX, camY, camZ, x0, y0, z1)
                || rayClear(world, camX, camY, camZ, x1, y0, z1)
                || rayClear(world, camX, camY, camZ, x0, ym, z0)
                || rayClear(world, camX, camY, camZ, x1, ym, z0)
                || rayClear(world, camX, camY, camZ, x0, ym, z1)
                || rayClear(world, camX, camY, camZ, x1, ym, z1);
    }

    /**
     * Amanatides & Woo voxel traversal. Returns true when no opaque full cube lies between the
     * two points.
     */
    private static boolean rayClear(World world, double x0, double y0, double z0,
                                    double x1, double y1, double z1) {
        int vx = fastFloor(x0), vy = fastFloor(y0), vz = fastFloor(z0);
        final int endX = fastFloor(x1), endY = fastFloor(y1), endZ = fastFloor(z1);

        double dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);

        double tDeltaX = stepX == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx);
        double tDeltaY = stepY == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dy);
        double tDeltaZ = stepZ == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);

        double tMaxX = stepX == 0 ? Double.MAX_VALUE
                : (stepX > 0 ? (vx + 1 - x0) / dx : (x0 - vx) / -dx);
        double tMaxY = stepY == 0 ? Double.MAX_VALUE
                : (stepY > 0 ? (vy + 1 - y0) / dy : (y0 - vy) / -dy);
        double tMaxZ = stepZ == 0 ? Double.MAX_VALUE
                : (stepZ > 0 ? (vz + 1 - z0) / dz : (z0 - vz) / -dz);

        BlockPos.Mutable pos = SCRATCH_POS;

        for (int i = 0; i < MAX_STEPS; i++) {
            if (vx == endX && vy == endY && vz == endZ) return true;

            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) { vx += stepX; tMaxX += tDeltaX; }
                else               { vz += stepZ; tMaxZ += tDeltaZ; }
            } else {
                if (tMaxY < tMaxZ) { vy += stepY; tMaxY += tDeltaY; }
                else               { vz += stepZ; tMaxZ += tDeltaZ; }
            }

            if (vy < 0 || vy > 255) return true; // left the world vertically: nothing to block

            // An unloaded chunk cannot be proven to block the ray, so treat it as clear.
            if (!world.isChunkLoaded(vx >> 4, vz >> 4)) return true;

            pos.setPosition(vx, vy, vz);
            Block block = world.getBlockState(pos).getBlock();
            if (block.isNormalBlock()) return false;
        }

        // Ran out of steps without reaching the target; do not claim it is hidden.
        return true;
    }

    // Single scratch position: this runs only on the render thread.
    private static final BlockPos.Mutable SCRATCH_POS = new BlockPos.Mutable();

    private static int fastFloor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    public static void reset() {
        cache.clear();
    }
}
