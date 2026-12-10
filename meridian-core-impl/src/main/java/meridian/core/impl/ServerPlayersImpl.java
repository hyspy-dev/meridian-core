package meridian.core.impl;

import io.netty.channel.ChannelHandlerContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import meridian.api.packet.Packet;
import meridian.api.packet.PacketHandler;
import meridian.api.session.ProxySession;
import meridian.core.api.ServerPlayers;
import meridian.protocol.packets.interface_.AddToServerPlayerList;
import meridian.protocol.packets.interface_.RemoveFromServerPlayerList;
import meridian.protocol.packets.interface_.ServerPlayerListPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The server's player list, as it sends it - read at EARLY, before core's Anonymize stars the names.
 * The list is the connection's: when the stream that carried it closes, everyone on it is gone.
 */
final class ServerPlayersImpl implements ServerPlayers {
    private static final Logger log = LoggerFactory.getLogger("meridian-core");

    private final Supplier<Optional<UUID>> self;
    private final Supplier<String> ownName;
    private final Map<UUID, Online> online = new LinkedHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    /** The stream the list came on; {@code null} before any. */
    private ProxySession carrier;

    ServerPlayersImpl(Supplier<Optional<UUID>> self, Supplier<String> ownName) {
        this.self = self;
        this.ownName = ownName;
    }

    @Override
    public synchronized List<Online> online() {
        return List.copyOf(online.values());
    }

    @Override
    public AutoCloseable subscribe(Listener listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    PacketHandler handler() {
        return new PacketHandler() {
            @Override
            public Action handleS2C(ChannelHandlerContext ctx, Packet packet, ProxySession session) {
                if (packet instanceof AddToServerPlayerList add && add.players != null) {
                    added(session, add.players);
                } else if (packet instanceof RemoveFromServerPlayerList remove && remove.players != null) {
                    removed(remove.players);
                }
                return Action.FORWARD;
            }

            @Override
            public void onStreamInactive(ChannelHandlerContext ctx, ProxySession session) {
                closed(session);
            }
        };
    }

    private void added(ProxySession session, ServerPlayerListPlayer[] players) {
        List<Online> joined = new ArrayList<>();
        UUID own = self.get().orElse(null);
        String name = ownName.get();
        // A headless client knows who it is from the start - also where the game's own word on it
        // (its Connect) has not been read: on 0.5.9 the list comes before that.
        meridian.api.session.HeadlessClient headless = session == null ? null : session.headless();
        if (own == null && headless != null) {
            own = headless.uuid();
        }
        if ((name == null || name.isBlank()) && headless != null) {
            name = headless.username();
        }
        synchronized (this) {
            carrier = session;
            for (ServerPlayerListPlayer p : players) {
                if (p == null || p.uuid == null) {
                    continue;
                }
                boolean mine = own != null ? p.uuid.equals(own) : name != null && name.equalsIgnoreCase(p.username);
                Online o = new Online(p.uuid, p.username == null ? "" : p.username, mine);
                Online was = online.put(p.uuid, o);
                if (was == null) {
                    joined.add(o);
                }
            }
        }
        for (Online o : joined) {
            fire(l -> l.joined(o));
        }
    }

    private void removed(UUID[] players) {
        List<Online> left = new ArrayList<>();
        synchronized (this) {
            for (UUID id : players) {
                Online o = id == null ? null : online.remove(id);
                if (o != null) {
                    left.add(o);
                }
            }
        }
        for (Online o : left) {
            fire(l -> l.left(o));
        }
    }

    private void closed(ProxySession session) {
        synchronized (this) {
            if (session != carrier) {
                return;
            }
            carrier = null;
            online.clear();
        }
    }

    private void fire(java.util.function.Consumer<Listener> event) {
        for (Listener l : listeners) {
            try {
                event.accept(l);
            } catch (RuntimeException e) {
                log.warn("meridian-core: a server-players listener failed", e);
            }
        }
    }
}
