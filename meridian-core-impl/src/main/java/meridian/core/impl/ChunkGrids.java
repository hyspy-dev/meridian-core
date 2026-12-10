package meridian.core.impl;

import meridian.api.packet.Packet;
import meridian.protocol.packets.world.ServerSetBlock;
import meridian.protocol.packets.world.ServerSetBlocks;
import meridian.protocol.packets.world.ServerSetFluid;
import meridian.protocol.packets.world.ServerSetFluids;
import meridian.protocol.packets.world.ServerSetHeight;
import meridian.protocol.packets.world.ServerSetHeights;
import meridian.protocol.packets.world.SetAbsentChunks;
import meridian.protocol.packets.world.SetBlockAnimationSpeeds;
import meridian.protocol.packets.world.SetBlockMusicEmitter;
import meridian.protocol.packets.world.SetChunk;
import meridian.protocol.packets.world.SetChunkEnvironments;
import meridian.protocol.packets.world.SetChunkHeightmap;
import meridian.protocol.packets.world.SetChunkTintmap;
import meridian.protocol.packets.world.SetColumn;
import meridian.protocol.packets.world.SetFluids;
import meridian.protocol.packets.world.UnloadChunk;
import meridian.protocol.packets.world.UnloadChunks;
import meridian.protocol.packets.world.UnloadSection;
import meridian.protocol.packets.world.UpdateBlockDamage;
import meridian.protocol.packets.world.UpdateBlockDamages;

/**
 * Chunk grids, new in 0.8.0: besides the world's own grid the server can attach a small bounded grid
 * of chunks to an entity ({@code AddBoundedChunkGrid} / {@code RemoveChunkGrid}), and every chunk,
 * block, fluid, height and unload packet now names the grid it belongs to. Coordinates in such a
 * packet are the grid's own, not the world's, so nothing that models the world may take them in -
 * a grid's chunk at (0, 0, 0) would overwrite the world's. The client gets them untouched.
 */
public final class ChunkGrids {

    /** The world's own grid ({@code ChunkGrid.MAIN_CHUNK_GRID_NETWORK_ID} on the server). */
    public static final int MAIN = 0;

    private ChunkGrids() {
    }

    /** Whether {@code packet} is a chunk-grid packet about a grid other than the world's. */
    public static boolean foreign(Packet packet) {
        return grid(packet) != MAIN;
    }

    /** The grid a chunk-grid packet is about; {@link #MAIN} for any other packet. */
    public static int grid(Packet packet) {
        return switch (packet) {
            case SetChunk p -> p.chunkGridNetworkId;
            case SetColumn p -> p.chunkGridNetworkId;
            case SetFluids p -> p.chunkGridNetworkId;
            case SetChunkHeightmap p -> p.chunkGridNetworkId;
            case SetChunkTintmap p -> p.chunkGridNetworkId;
            case SetChunkEnvironments p -> p.chunkGridNetworkId;
            case SetAbsentChunks p -> p.chunkGridNetworkId;
            case ServerSetBlock p -> p.chunkGridNetworkId;
            case ServerSetBlocks p -> p.chunkGridNetworkId;
            case ServerSetFluid p -> p.chunkGridNetworkId;
            case ServerSetFluids p -> p.chunkGridNetworkId;
            case ServerSetHeight p -> p.chunkGridNetworkId;
            case ServerSetHeights p -> p.chunkGridNetworkId;
            case UnloadChunk p -> p.chunkGridNetworkId;
            case UnloadChunks p -> p.chunkGridNetworkId;
            case UnloadSection p -> p.chunkGridNetworkId;
            case UpdateBlockDamage p -> p.chunkGridNetworkId;
            case UpdateBlockDamages p -> p.chunkGridNetworkId;
            case SetBlockAnimationSpeeds p -> p.chunkGridNetworkId;
            case SetBlockMusicEmitter p -> p.chunkGridNetworkId;
            case null, default -> MAIN;
        };
    }
}
