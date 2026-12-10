package meridian.core.impl;

import io.netty.channel.ChannelHandlerContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import meridian.api.packet.Packet;
import meridian.api.packet.PacketHandler;
import meridian.api.session.ProxySession;
import meridian.core.impl.assets.AssetStore;
import meridian.core.impl.assets.CustomPacks;
import meridian.core.impl.assets.GameAssetsImpl;
import meridian.protocol.Asset;
import meridian.protocol.packets.setup.AssetFinalize;
import meridian.protocol.packets.setup.AssetInitialize;
import meridian.protocol.packets.setup.AssetPart;
import meridian.protocol.packets.setup.RequestAssets;
import meridian.protocol.packets.setup.RequestCommonAssetsRebuild;
import meridian.protocol.packets.setup.WorldSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The client's files for one connection, as one exchange: what the server has, what the proxy kept
 * of it, what modules hand over, and the player's own packs - layer over layer.
 *
 * <p>The game's own exchange, which this joins: the server announces every client file it has, by
 * name and sha256, in {@code WorldSettings.requiredAssets} - the game's own tens of thousands among
 * them, read from its {@code CommonAssetsIndex.hashes}; the client asks ({@code RequestAssets}) for
 * the hashes it does not hold; the server sends those, asks for an index rebuild, and only then
 * declares the block types, which bind to their textures once, from that index. A mod replaces one
 * of the game's files by giving it a new hash under the same name - a server's own registry keeps
 * the last pack's file per name - and the client takes the new one.
 *
 * <p>So, layer over layer, lowest first:
 * <ol>
 *   <li>the server's list as it came (the game's files and its own);</li>
 *   <li>files modules hand over at connect ({@link ClientAssetsImpl#provideAtConnect});</li>
 *   <li>the player's own packs ({@code assets_custom/}).</li>
 * </ol>
 * A file of a name already listed takes that name's place with its own hash; a new name is added.
 * The client then asks for what it lacks, and of that the proxy hands over itself everything it
 * holds - a module's file, a pack's, or one it kept from this server before ({@code assets/}) - and
 * asks the server only for the rest, which is kept as it streams by. The server throws on a hash it
 * does not know, so it is never asked for one of ours.
 *
 * <p>The proxy's files go to the client before the server is asked, from disk, one part at a time as
 * the connection takes them; the request goes on to the server after the last one. The server's own
 * batch and its rebuild then follow, and index ours along with its own.
 *
 * <p>A file modules hand over goes to the client whether asked for or not, as it always has: the
 * client may hold a file under one name and take it for a new one.
 */
final class AssetExchange {
    private static final Logger log = LoggerFactory.getLogger("meridian-core");

    enum Layer { MODULE, CUSTOM }

    /** A file the proxy hands over itself: its hash and name, and where its bytes are. */
    record Offer(String hash, String name, Layer layer, CustomPacks.PackFile file, byte[] bytes) {
    }

    /** What the last connect did, for {@code core <conn> assets}. */
    record Stats(int announced, int replaced, int added, int asked, int fromStore, int fromPacks,
                 int fromModules, int fromServer, boolean headless) {
    }

    private final ClientAssetsImpl modules;
    private final GameAssetsImpl game;
    private final AssetStore store;
    private final CustomPacks custom;
    private final Executor executor;

    /** hash → what the proxy hands over itself, this connection. */
    private volatile Map<String, Offer> offered = Map.of();
    private final AtomicBoolean requestTaken = new AtomicBoolean();
    private volatile int announced;
    private volatile int replaced;
    private volatile int added;
    private volatile Stats last;

    AssetExchange(ClientAssetsImpl modules, GameAssetsImpl game, AssetStore store, CustomPacks custom,
                  Executor executor) {
        this.modules = modules;
        this.game = game;
        this.store = store;
        this.custom = custom == null ? CustomPacks.none() : custom;
        this.executor = executor;
    }

    AssetStore store() {
        return store;
    }

    CustomPacks custom() {
        return custom;
    }

    Stats last() {
        return last;
    }

    /** The store, the packs and the last load, for {@code core <conn> assets}. */
    Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (store != null) {
            long[] totals = store.totals();
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("dir", store.root().toString());
            s.put("files", totals[0]);
            s.put("bytes", totals[1]);
            out.put("store", s);
        }
        Map<String, Object> p = new LinkedHashMap<>();
        if (custom.dir() != null) {
            p.put("dir", custom.dir().toString());
        }
        p.put("files", custom.files().size());
        List<Map<String, Object>> packs = new ArrayList<>();
        for (CustomPacks.Pack pack : custom.packs()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", pack.name());
            one.put("files", pack.files());
            one.put("definitions", pack.definitions());
            packs.add(one);
        }
        p.put("packs", packs);
        out.put("custom", p);
        Stats s = last;
        if (s != null) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("announced", s.announced());
            l.put("replaced", s.replaced());
            l.put("added", s.added());
            l.put("asked", s.asked());
            l.put("fromStore", s.fromStore());
            l.put("fromPacks", s.fromPacks());
            l.put("fromModules", s.fromModules());
            l.put("fromServer", s.fromServer());
            l.put("headless", s.headless());
            out.put("load", l);
        }
        return out;
    }

    /** Whether the proxy hands this hash over itself - a module's or a pack's file. */
    boolean ours(String hash) {
        return hash != null && offered.containsKey(hash.toLowerCase());
    }

    // ------------------------------------------------------------------
    // The announcement
    // ------------------------------------------------------------------

    /**
     * Lays the proxy's files over the server's list; {@code null} when nothing changes. Records the
     * list as the server sent it, for {@link GameAssetsImpl} and the store.
     */
    Asset[] compose(Asset[] fromServer) {
        requestTaken.set(false);
        Map<String, String> server = new LinkedHashMap<>();
        if (fromServer != null) {
            for (Asset a : fromServer) {
                if (a != null && a.name != null && a.hash != null && !a.name.isEmpty()) {
                    server.put(a.name, a.hash.toLowerCase());
                }
            }
        }
        game.announced(fromServer);
        if (store != null) {
            game.gameHashes().thenAccept(has -> store.announced(server, has.orElse(h -> false)))
                    .exceptionally(e -> {
                        log.warn("meridian-core: the server's file list was not kept: {}", e.toString());
                        return null;
                    });
        }
        Map<String, Offer> mine = new LinkedHashMap<>();       // by name, the top layer's
        for (Map.Entry<String, byte[]> e : modules.connectFiles().entrySet()) {
            mine.put(e.getKey(), new Offer(ClientAssetsImpl.sha256Hex(e.getValue()), e.getKey(),
                    Layer.MODULE, null, e.getValue()));
        }
        for (CustomPacks.PackFile f : custom.files().values()) {
            mine.put(f.name(), new Offer(f.hash(), f.name(), Layer.CUSTOM, f, null));
        }
        Map<String, Offer> byHash = new LinkedHashMap<>();
        for (Offer o : mine.values()) {
            byHash.putIfAbsent(o.hash(), o);
        }
        offered = byHash;
        List<Asset> out = new ArrayList<>(server.size() + mine.size());
        int swapped = 0;
        for (Map.Entry<String, String> e : server.entrySet()) {
            Offer o = mine.get(e.getKey());
            if (o != null && !o.hash().equals(e.getValue())) {
                out.add(new Asset(o.hash(), e.getKey()));
                swapped++;
            } else {
                out.add(new Asset(e.getValue(), e.getKey()));
            }
        }
        int fresh = 0;
        for (Offer o : mine.values()) {
            if (!server.containsKey(o.name())) {
                out.add(new Asset(o.hash(), o.name()));
                fresh++;
            }
        }
        announced = server.size();
        replaced = swapped;
        added = fresh;
        if (swapped > 0 || fresh > 0) {
            log.info("meridian-core: client files - the server's {}, {} replaced and {} added by the proxy",
                    server.size(), swapped, fresh);
        }
        return swapped == 0 && fresh == 0 ? null : out.toArray(Asset[]::new);
    }

    // ------------------------------------------------------------------
    // The client's request
    // ------------------------------------------------------------------

    /** The client asks for what it lacks: the proxy's part handed over, the rest asked of the server. */
    PacketHandler.Action request(RequestAssets request, ProxySession session) {
        if (!requestTaken.compareAndSet(false, true)) {
            return PacketHandler.Action.FORWARD;       // the load's request only
        }
        Asset[] asked = request.assets;
        if (asked == null) {
            log.info("meridian-core: the client asked for every file - passed on as it is");
            return PacketHandler.Action.FORWARD;
        }
        boolean headless = session.headless() != null;
        Map<String, byte[]> moduleFiles = modules.connectFiles();
        modules.deliveredAtConnect(moduleFiles.keySet());
        List<Asset> forServer = new ArrayList<>();
        List<Asset> fromStore = new ArrayList<>();
        List<Offer> fromPacks = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Asset a : asked) {
            if (a == null || a.hash == null) {
                continue;
            }
            String h = a.hash.toLowerCase();
            Offer o = offered.get(h);
            if (o != null) {
                if (o.layer() == Layer.CUSTOM && seen.add(h)) {
                    fromPacks.add(new Offer(h, a.name, Layer.CUSTOM, o.file(), null));
                }
                continue;                               // a module's goes anyway, below
            }
            if (store != null && store.has(h)) {
                if (seen.add(h)) {
                    fromStore.add(new Asset(h, a.name));
                }
                continue;
            }
            forServer.add(a);
        }
        int moduleCount = headless ? 0 : moduleFiles.size();
        last = new Stats(announced, replaced, added, asked.length, headless ? 0 : fromStore.size(),
                headless ? 0 : fromPacks.size(), moduleCount, forServer.size(), headless);
        boolean stripped = forServer.size() != asked.length;
        if (headless || (fromStore.isEmpty() && fromPacks.isEmpty() && moduleFiles.isEmpty())) {
            // Nothing to hand over (a bot has no client to hand it to): the request as it goes on.
            if (!stripped) {
                return PacketHandler.Action.FORWARD;
            }
            request.assets = forServer.toArray(Asset[]::new);
            return PacketHandler.Action.MODIFIED;
        }
        Asset[] rest = forServer.toArray(Asset[]::new);
        executor.execute(() -> handOver(session, moduleFiles, fromPacks, fromStore, rest));
        return PacketHandler.Action.DROP;
    }

    /** Off the connection's thread: the proxy's files, part by part, then the request to the server. */
    private void handOver(ProxySession session, Map<String, byte[]> moduleFiles, List<Offer> fromPacks,
                          List<Asset> fromStore, Asset[] rest) {
        int sent = 0;
        long bytes = 0;
        long started = System.nanoTime();
        try {
            boolean moduleSent = false;
            for (Map.Entry<String, byte[]> e : moduleFiles.entrySet()) {
                String hash = ClientAssetsImpl.sha256Hex(e.getValue());
                if (!modules.claim(hash, e.getKey())) {
                    continue;       // on the client already this connection
                }
                send(session, hash, e.getKey(), e.getValue().length, new java.io.ByteArrayInputStream(e.getValue()));
                moduleSent = true;
                sent++;
                bytes += e.getValue().length;
            }
            if (moduleSent) {
                // As it always has: the server's rebuild follows its own batch, this one makes sure
                // a module's files are indexed even when the server sends nothing at all.
                session.writeToClient(new RequestCommonAssetsRebuild()).join();
            }
            for (Offer o : fromPacks) {
                if (!modules.claim(o.hash(), o.name())) {
                    continue;
                }
                try (InputStream in = custom.open(o.file())) {
                    send(session, o.hash(), o.name(), o.file().size(), in);
                }
                sent++;
                bytes += o.file().size();
            }
            for (Asset a : fromStore) {
                Path file = store.file(a.hash).orElse(null);
                if (file == null || !modules.claim(a.hash, a.name)) {
                    continue;
                }
                long size = Files.size(file);
                try (InputStream in = Files.newInputStream(file)) {
                    send(session, a.hash, a.name, size, in);
                }
                store.used(a.hash);
                sent++;
                bytes += size;
            }
        } catch (IOException | CompletionException | IllegalStateException e) {
            log.warn("meridian-core: handing the client its files stopped after {}: {}", sent,
                    e instanceof CompletionException && e.getCause() != null ? e.getCause().toString() : e.toString());
        } finally {
            // The server waits for this to go on with the load, whatever became of ours.
            session.sendToServer(new RequestAssets(rest));
            if (store != null) {
                store.flush();
            }
            log.info("meridian-core: handed the client {} file(s), {} KB, in {} ms; asked the server for {}",
                    sent, bytes / 1024, (System.nanoTime() - started) / 1_000_000, rest.length);
        }
    }

    /** One file, the way the server sends one: its start, its parts, its end - each taken in turn. */
    private static void send(ProxySession session, String hash, String name, long size, InputStream in)
            throws IOException {
        if (size > Integer.MAX_VALUE) {
            throw new IOException(name + " is too large to send (" + size + " bytes)");
        }
        session.writeToClient(new AssetInitialize(new Asset(hash, name), (int) size)).join();
        long left = size;
        while (left > 0) {
            byte[] part = in.readNBytes((int) Math.min(ClientAssetsImpl.PART_SIZE, left));
            if (part.length == 0) {
                throw new IOException(name + " ended " + left + " bytes early");
            }
            session.writeToClient(new AssetPart(part)).join();
            left -= part.length;
        }
        session.writeToClient(new AssetFinalize()).join();
    }

    // ------------------------------------------------------------------
    // The handler: the announcement on its way in, the request on its way out
    // ------------------------------------------------------------------

    static final class Handler implements PacketHandler {
        private final AssetExchange exchange;

        Handler(AssetExchange exchange) {
            this.exchange = exchange;
        }

        @Override
        public Action handleS2C(ChannelHandlerContext ctx, Packet packet, ProxySession session) {
            if (!(packet instanceof WorldSettings settings)) {
                return Action.FORWARD;
            }
            Asset[] laid = exchange.compose(settings.requiredAssets);
            if (laid == null) {
                return Action.FORWARD;
            }
            settings.requiredAssets = laid;
            return Action.MODIFIED;
        }

        @Override
        public Action handleC2S(ChannelHandlerContext ctx, Packet packet, ProxySession session) {
            if (packet instanceof RequestAssets request) {
                return exchange.request(request, session);
            }
            return Action.FORWARD;
        }
    }

    /** For a bot: which of the server's files to ask for, as a player whose cache is the proxy's. */
    Asset[] botRequest(Asset[] fromServer, Predicate<String> gameHas) {
        if (fromServer == null) {
            return new Asset[0];
        }
        List<Asset> ask = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Asset a : fromServer) {
            if (a == null || a.hash == null || a.name == null) {
                continue;
            }
            String h = a.hash.toLowerCase();
            if (gameHas.test(h) || ours(h) || (store != null && store.has(h)) || !seen.add(h)) {
                continue;
            }
            ask.add(new Asset(h, a.name));
        }
        return ask.toArray(Asset[]::new);
    }
}
