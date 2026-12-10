package meridian.core.impl.assets;

import io.netty.channel.ChannelHandlerContext;
import meridian.api.packet.Packet;
import meridian.api.packet.PacketHandler;
import meridian.api.session.ProxySession;
import meridian.protocol.packets.setup.AssetFinalize;
import meridian.protocol.packets.setup.AssetInitialize;
import meridian.protocol.packets.setup.AssetPart;
import meridian.protocol.packets.setup.RequestCommonAssetsRebuild;
import meridian.protocol.packets.setup.WorldLoadFinished;

/**
 * Keeps every file the server streams to the client in the {@link AssetStore}, as it goes by.
 * Observe-only, and {@code EARLY}: what the server sent is kept whatever a later handler decides
 * to do with it.
 *
 * <p>A file is {@code AssetInitialize} (name, hash, size), its {@code AssetPart}s, then
 * {@code AssetFinalize}, one file at a time. The index is written when the server's batch ends - its
 * rebuild request, or the world's load being done - rather than per file.
 */
public final class AssetCaptureHandler implements PacketHandler {

    private final AssetStore store;
    private AssetStore.Capture current;

    public AssetCaptureHandler(AssetStore store) {
        this.store = store;
    }

    @Override
    public Action handleS2C(ChannelHandlerContext ctx, Packet packet, ProxySession session) {
        if (packet instanceof AssetInitialize init) {
            if (current != null) {
                current.abandon();          // the last one never finished
            }
            current = init.asset == null ? null : store.capture(init.asset.name, init.asset.hash, init.size);
        } else if (packet instanceof AssetPart part) {
            if (current != null && part.part != null) {
                current.part(part.part);
            }
        } else if (packet instanceof AssetFinalize) {
            if (current != null) {
                current.end();
                current = null;
            }
        } else if (packet instanceof RequestCommonAssetsRebuild || packet instanceof WorldLoadFinished) {
            store.flush();
        }
        return Action.FORWARD;
    }
}
