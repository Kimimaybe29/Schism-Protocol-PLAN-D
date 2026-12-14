package io.github.kimimaybe29.schismd;

import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Per-connection terrain only. No renderer, GPU buffers or access to the server's world. */
final class Terrain implements BlockGetter {
    private final PalettedContainerFactory factory;
    private final Map<Long, LevelChunkSection[]> chunks = new HashMap<>();
    private int bottom, sections;

    Terrain(RegistryAccess access) { factory = PalettedContainerFactory.create(access); }

    void reset(CommonPlayerSpawnInfo info) {
        chunks.clear();
        var dimension = info.dimensionType().value();
        bottom = dimension.minY();
        sections = dimension.height() / 16;
    }

    void load(ClientboundLevelChunkWithLightPacket packet) {
        if (sections == 0) throw new IllegalStateException("missing spawn information");
        FriendlyByteBuf data = packet.chunkData().getReadBuffer();
        var column = new LevelChunkSection[sections];
        try {
            for (int i = 0; i < sections; i++) {
                column[i] = new LevelChunkSection(factory);
                column[i].read(data);
            }
        } finally {
            data.release();
        }
        chunks.put(ChunkPos.pack(packet.x(), packet.z()), column);
    }

    void forget(ChunkPos chunk) { chunks.remove(chunk.pack()); }
    int size() { return chunks.size(); }
    boolean hasChunk(int x, int z) { return chunks.containsKey(ChunkPos.pack(x, z)); }

    void update(BlockPos pos, BlockState state) {
        var column = chunks.get(ChunkPos.pack(pos));
        int section = (pos.getY() - bottom) >> 4;
        if (column != null && section >= 0 && section < sections) {
            column[section].setBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state);
        }
    }

    @Override public int getMinY() { return bottom; }
    @Override public int getHeight() { return sections * 16; }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
    @Override public BlockState getBlockState(BlockPos pos) {
        var column = chunks.get(ChunkPos.pack(pos));
        int section = (pos.getY() - bottom) >> 4;
        if (column == null || section < 0 || section >= sections) return Blocks.AIR.defaultBlockState();
        return column[section].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
    }
    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }

    // Missing terrain is not air. Wait for the correct worker chunk before advancing.
    List<VoxelShape> shapes(AABB swept) {
        var result = new ArrayList<VoxelShape>();
        for (int x = Mth.floor(swept.minX); x <= Mth.floor(swept.maxX); x++) {
            for (int z = Mth.floor(swept.minZ); z <= Mth.floor(swept.maxZ); z++) {
                var column = chunks.get(ChunkPos.pack(x >> 4, z >> 4));
                if (column == null) return null;
                for (int y = Mth.floor(swept.minY) - 1; y <= Mth.floor(swept.maxY); y++) {
                    int section = (y - bottom) >> 4;
                    if (section < 0 || section >= sections) continue;
                    BlockState state = column[section].getBlockState(x & 15, y & 15, z & 15);
                    if (state.isAir()) continue;
                    var shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, new BlockPos(x, y, z));
                    if (!shape.isEmpty()) result.add(shape.move(x, y, z));
                }
            }
        }
        return result;
    }
}
