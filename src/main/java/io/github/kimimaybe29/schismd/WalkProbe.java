package io.github.kimimaybe29.schismd;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** A test-driver choosing directions through already received, unmodified terrain. */
final class WalkProbe {
    interface Loaded { boolean test(int x, int z); }
    record Steer(float yaw, boolean jump) { }

    static Steer choose(BlockGetter world, Loaded loaded, Vec3 pos, Vec3 peer, float preferred, boolean backward) {
        float bestYaw = preferred;
        double best = -1e9;
        boolean jump = false;
        int y0 = Mth.floor(pos.y + 0.001);
        float wanted = backward ? preferred + 180 : preferred;
        for (int n = 0; n < 16; n++) {
            float heading = Mth.wrapDegrees(wanted + n * 22.5f);
            Vec3 dir = Vec3.directionFromRotation(0, heading);
            float score = 0;
            int y = y0;
            boolean firstRise = false;
            for (int i = 1; i <= 16; i++) {
                double stride = i * .43;
                double nx = pos.x + dir.x * stride;
                double nz = pos.z + dir.z * stride;
                int x = Mth.floor(nx), z = Mth.floor(nz);
                if (!loaded.test(x >> 4, z >> 4)) break;
                if (peer != null) {
                    double dist = Math.hypot(nx - peer.x, nz - peer.z);
                    if (dist > 51 || dist < 0.7) break;
                }
                int h = floor(world, x, y, z);
                if (h == Integer.MIN_VALUE) break;
                // Reject narrow diagonals or brushing against trees at eye height.
                BlockPos mid = new BlockPos(x, h + 1, z);
                if (!passable(world, mid)) break;
                if (i <= 2 && h > y0) firstRise = true;
                score += h == y ? 1f : .8f;
                y = h;
            }
            double steady = 2.16 * Math.cos((heading - wanted) * Math.PI / 180);
            if (peer != null && pos.horizontal().distanceTo(peer.horizontal()) > 42) {
                double now = pos.horizontal().distanceTo(peer.horizontal());
                Vec3 ahead = pos.add(dir.scale(5));
                steady += Math.max(-3, Math.min(3, (now - ahead.horizontal().distanceTo(peer.horizontal())) * .5));
            }
            if (score + steady > best) {
                best = score + steady;
                bestYaw = backward ? Mth.wrapDegrees(heading - 180) : heading;
                jump = firstRise;
            }
        }
        return new Steer(bestYaw, jump);
    }

    private static int floor(BlockGetter world, int x, int y, int z) {
        for (int dy : new int[]{0, 1, -1, -2}) {
            int feet = y + dy;
            BlockPos p = new BlockPos(x, feet, z);
            var block = world.getBlockState(p.below());
            if (!block.isCollisionShapeFullBlock(world, p.below()) || !block.getFluidState().isEmpty()) continue;
            if (passable(world, p) && passable(world, p.above()) && passable(world, p.above(2))) return feet;
        }
        return Integer.MIN_VALUE;
    }

    private static boolean passable(BlockGetter world, BlockPos p) {
        var block = world.getBlockState(p);
        return block.getFluidState().isEmpty() && block.getCollisionShape(world, p).isEmpty()
            && !block.is(Blocks.POWDER_SNOW) && !block.is(Blocks.FIRE);
    }

    static boolean disposableNatural(BlockState state) {
        return state.is(Blocks.SNOW) || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.GRASS_BLOCK)
            || state.is(Blocks.DIRT) || state.is(Blocks.SAND) || state.is(Blocks.FERN)
            || state.is(Blocks.COARSE_DIRT) || state.is(Blocks.PODZOL);
    }

    static final class Track {
        private final Vec3 start;
        private Vec3 end;
        private final Set<Long> sections = new HashSet<>();
        double path, maxRadius;
        int samples;

        Track(Vec3 p) { start = end = p; accept(p); }
        void accept(Vec3 now) {
            path += end.horizontal().distanceTo(now.horizontal());
            end = now;
            maxRadius = Math.max(maxRadius, displacement());
            int x = Mth.floor(now.x) >> 4, z = Mth.floor(now.z) >> 4;
            sections.add((((long) x) << 32) ^ (z & 0xffffffffL));
            samples++;
        }
        double displacement() { return start.horizontal().distanceTo(end.horizontal()); }
        int chunks() { return sections.size(); }
        String summary() {
            return String.format(Locale.ROOT, "net=%.2f path=%.2f max=%.2f chunks=%d samples=%d",
                displacement(), path, maxRadius, chunks(), samples);
        }
    }
}
