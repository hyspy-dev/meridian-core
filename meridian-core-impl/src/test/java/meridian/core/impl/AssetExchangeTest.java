package meridian.core.impl;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import io.netty.buffer.ByteBuf;
import meridian.api.packet.Packet;
import meridian.api.packet.PacketHandler;
import meridian.api.session.ProxySession;
import meridian.api.session.SessionPhase;
import meridian.core.impl.assets.AssetStore;
import meridian.core.impl.assets.CustomPacks;
import meridian.core.impl.assets.GameAssetsImpl;
import meridian.protocol.Asset;
import meridian.protocol.packets.setup.AssetFinalize;
import meridian.protocol.packets.setup.AssetInitialize;
import meridian.protocol.packets.setup.AssetPart;
import meridian.protocol.packets.setup.RequestAssets;

/**
 * The client-file exchange, with no game and no server: the proxy's store keeps what streams by and
 * hands it over the next time; the player's packs lay their files over the server's list, the later
 * pack winning; the server is asked only for what the proxy does not hold, after the proxy's files.
 */
public class AssetExchangeTest {

    private static final Executor NOW = Runnable::run;

    // ------------------------------------------------------------------
    // The store
    // ------------------------------------------------------------------

    public void testAFileIsKeptOnlyWhenItIsWhatItsHashSays() throws Exception {
        Path dir = Files.createTempDirectory("store");
        AssetStore store = AssetStore.open(dir.resolve("assets"), NOW);
        byte[] bytes = "a texture".getBytes(StandardCharsets.UTF_8);
        String hash = ClientAssetsImpl.sha256Hex(bytes);
        AssetStore.Capture c = store.capture("BlockTextures/Mod_Block.png", hash, bytes.length);
        c.part(java.util.Arrays.copyOfRange(bytes, 0, 3));
        c.part(java.util.Arrays.copyOfRange(bytes, 3, bytes.length));
        c.end();
        check(store.has(hash), "the file is kept");
        check(store.capture("again", hash, bytes.length) == null, "a kept file is not kept twice");
        String wrong = ClientAssetsImpl.sha256Hex("something else".getBytes(StandardCharsets.UTF_8));
        AssetStore.Capture bad = store.capture("BlockTextures/Liar.png", wrong, bytes.length);
        bad.part(bytes);
        bad.end();
        check(!store.has(wrong), "bytes that are not what the hash says are not kept");
        check(store.capture("x", "../../etc/passwd", 3) == null, "a hash that is not a sha256 is refused");
        store.flush();
        String index = Files.readString(dir.resolve("assets/index.json"));
        check(index.contains("BlockTextures/Mod_Block.png") && index.contains("\"lastUsed\""), "the index names it, with times");
        check(!index.contains("Liar"), "the refused one is not in the index");
    }

    public void testTwoStoresOnOneFolderAddUp() throws Exception {
        Path dir = Files.createTempDirectory("store2");
        AssetStore a = AssetStore.open(dir.resolve("assets"), NOW);
        AssetStore b = AssetStore.open(dir.resolve("assets"), NOW);
        keep(a, "A.png", "first");
        keep(b, "B.png", "second");
        a.flush();
        b.flush();
        String index = Files.readString(dir.resolve("assets/index.json"));
        check(index.contains("A.png") && index.contains("B.png"), "both connections' files are in the index: " + index);
    }

    public void testTheGamesOwnFilesAreNotIndexed() throws Exception {
        Path dir = Files.createTempDirectory("store3");
        AssetStore store = AssetStore.open(dir.resolve("assets"), NOW);
        String game = hash("vanilla");
        String mod = hash("mod");
        Map<String, String> list = new java.util.LinkedHashMap<>();
        list.put("BlockTextures/Rock_Stone.png", game);
        list.put("BlockTextures/Mod.png", mod);
        store.announced(list, game::equals);
        check(store.hashOf("BlockTextures/Mod.png").orElse("").equals(mod), "the server's own is indexed");
        check(store.hashOf("BlockTextures/Rock_Stone.png").isEmpty(), "the game's is not");
    }

    // ------------------------------------------------------------------
    // The player's packs
    // ------------------------------------------------------------------

    public void testPacksInNameOrderTheLaterWinning() throws Exception {
        Path server = Files.createTempDirectory("packs");
        Path custom = server.resolve("assets_custom");
        write(custom.resolve("20_late/manifest.json"), "{}");
        write(custom.resolve("20_late/Common/BlockTextures/Rock_Stone.png"), "late stone");
        write(custom.resolve("10_early/Common/BlockTextures/Rock_Stone.png"), "early stone");
        write(custom.resolve("10_early/Common/BlockTextures/Only_Early.png"), "only early");
        write(custom.resolve("10_early/Server/Item/Items/Thing.json"), "{}");
        // a zip with its folder inside, as packs are often zipped
        zip(custom.resolve("30_zipped.zip"), Map.of(
                "My Pack/manifest.json", "{}",
                "My Pack/Common/UI/Custom/Shop.ui", "Group {}"));
        CustomPacks packs = CustomPacks.load(custom, server.resolve("assets/custom-hashes.json"));
        check(packs.packs().size() == 3, "three packs: " + packs.packs());
        check(packs.packs().get(0).name().equals("10_early") && packs.packs().get(0).definitions(),
                "the early one first, its definitions noticed: " + packs.packs());
        check(text(packs, "BlockTextures/Rock_Stone.png").equals("late stone"), "the later pack wins a name");
        check(text(packs, "BlockTextures/Only_Early.png").equals("only early"), "the earlier pack's own name stays");
        check(text(packs, "UI/Custom/Shop.ui").equals("Group {}"), "the zip is read from its folder");
        check(packs.byHash(hash("late stone")).isPresent(), "a file is found by its hash");
        packs.close();
        check(Files.readString(server.resolve("assets/custom-hashes.json")).contains("Rock_Stone"), "the hashes are kept");
        CustomPacks again = CustomPacks.load(custom, server.resolve("assets/custom-hashes.json"));
        check(again.files().equals(packs.files()), "read again from the kept hashes, the same files");
        again.close();
    }

    // ------------------------------------------------------------------
    // The exchange
    // ------------------------------------------------------------------

    public void testTheListLayeredTheRequestSplit() throws Exception {
        Path server = Files.createTempDirectory("exchange");
        Path custom = server.resolve("assets_custom");
        write(custom.resolve("pack/Common/BlockTextures/Rock_Stone.png"), "my stone");   // replaces the game's
        write(custom.resolve("pack/Common/BlockTextures/Mine.png"), "mine");             // a new name
        AssetStore store = AssetStore.open(server.resolve("assets"), NOW);
        keep(store, "BlockTextures/Mod_Kept.png", "kept before");                          // from an earlier visit
        CustomPacks packs = CustomPacks.load(custom, server.resolve("assets/custom-hashes.json"));
        ClientAssetsImpl modules = new ClientAssetsImpl(new SessionHolder());
        modules.provideAtConnect("UI/Custom/Module.png", "module".getBytes(StandardCharsets.UTF_8));
        GameAssetsImpl game = new GameAssetsImpl(Optional.empty(), Optional.empty(), NOW);
        AssetExchange exchange = new AssetExchange(modules, game, store, packs, NOW);

        Asset[] fromServer = {
                new Asset(hash("vanilla stone"), "BlockTextures/Rock_Stone.png"),
                new Asset(hash("kept before"), "BlockTextures/Mod_Kept.png"),
                new Asset(hash("new mod"), "BlockTextures/Mod_New.png")};
        Asset[] laid = exchange.compose(fromServer);
        Map<String, String> byName = new HashMap<>();
        for (Asset a : laid) {
            byName.put(a.name, a.hash);
        }
        check(byName.get("BlockTextures/Rock_Stone.png").equals(hash("my stone")), "the pack's stone takes the name");
        check(byName.containsKey("BlockTextures/Mine.png") && byName.containsKey("UI/Custom/Module.png"),
                "new names added: " + byName.keySet());
        check(byName.get("BlockTextures/Mod_New.png").equals(hash("new mod")), "the server's own stays");

        // The client lacks the stone, the kept one, the new one and the pack's new file.
        FakeSession session = new FakeSession();
        RequestAssets request = new RequestAssets(new Asset[]{
                new Asset(hash("my stone"), "BlockTextures/Rock_Stone.png"),
                new Asset(hash("kept before"), "BlockTextures/Mod_Kept.png"),
                new Asset(hash("new mod"), "BlockTextures/Mod_New.png"),
                new Asset(hash("mine"), "BlockTextures/Mine.png")});
        PacketHandler.Action action = exchange.request(request, session);
        check(action == PacketHandler.Action.DROP, "the request waits for the proxy's files: " + action);
        List<String> handed = session.files();
        check(handed.contains("BlockTextures/Rock_Stone.png") && handed.contains("BlockTextures/Mine.png")
                        && handed.contains("BlockTextures/Mod_Kept.png") && handed.contains("UI/Custom/Module.png"),
                "the proxy hands over the packs', the kept and the module's: " + handed);
        check(!handed.contains("BlockTextures/Mod_New.png"), "but not what it does not hold");
        check(session.toServer.size() == 1 && session.toServer.get(0) instanceof RequestAssets r
                        && r.assets.length == 1 && r.assets[0].name.equals("BlockTextures/Mod_New.png"),
                "the server is asked for the one it alone has");
        check(session.lastIsRequest, "and only after the proxy's files went out");
        check(text(session, "BlockTextures/Rock_Stone.png").equals("my stone"), "the bytes are the pack's");

        // A bot asks as a player whose cache is the proxy's: not the game's, not what is kept, not ours.
        Predicate<String> gameHas = hash("vanilla stone")::equals;
        Asset[] ask = exchange.botRequest(laid, gameHas);
        check(ask.length == 1 && ask[0].name.equals("BlockTextures/Mod_New.png"), "a bot asks for the new mod file only: "
                + java.util.Arrays.stream(ask).map(a -> a.name).toList());
        packs.close();
    }

    // ------------------------------------------------------------------

    private static void keep(AssetStore store, String name, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        AssetStore.Capture c = store.capture(name, ClientAssetsImpl.sha256Hex(bytes), bytes.length);
        c.part(bytes);
        c.end();
    }

    private static String hash(String content) {
        return ClientAssetsImpl.sha256Hex(content.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(CustomPacks packs, String name) {
        return new String(packs.read(packs.file(name).orElseThrow()).orElseThrow(), StandardCharsets.UTF_8);
    }

    private static String text(FakeSession s, String name) {
        return new String(s.bytes.get(name), StandardCharsets.UTF_8);
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static void zip(Path file, Map<String, String> entries) throws IOException {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream z = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
    }

    /** A session that keeps what is written to either side. */
    private static final class FakeSession implements ProxySession {
        final List<Packet> toClient = new ArrayList<>();
        final List<Packet> toServer = new ArrayList<>();
        final Map<String, byte[]> bytes = new HashMap<>();
        boolean lastIsRequest;
        private String current;
        private java.io.ByteArrayOutputStream buffer;

        List<String> files() {
            return new ArrayList<>(bytes.keySet());
        }

        @Override
        public CompletableFuture<Void> writeToClient(Packet packet) {
            sendToClient(packet);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void sendToClient(Packet packet) {
            toClient.add(packet);
            lastIsRequest = false;
            if (packet instanceof AssetInitialize i) {
                current = i.asset.name;
                buffer = new java.io.ByteArrayOutputStream();
            } else if (packet instanceof AssetPart p) {
                buffer.writeBytes(p.part);
            } else if (packet instanceof AssetFinalize) {
                bytes.put(current, buffer.toByteArray());
            }
        }

        @Override
        public void sendToServer(Packet packet) {
            toServer.add(packet);
            lastIsRequest = packet instanceof RequestAssets;
        }

        @Override
        public SessionPhase phase() {
            return null;
        }

        @Override
        public void disconnect() {
        }

        @Override
        public <R extends Packet> CompletableFuture<R> sendAndAwait(Packet request, Class<R> responseType,
                                                                    Predicate<R> matcher, Duration timeout) {
            return new CompletableFuture<>();
        }

        @Override
        public void sendRawToClient(ByteBuf framed) {
        }

        @Override
        public void sendRawToServer(ByteBuf framed) {
        }

        @Override
        public <T> T getAttachment(Class<T> type) {
            return null;
        }

        @Override
        public <T> void setAttachment(Class<T> type, T value) {
        }
    }

    private static void check(boolean ok, String why) {
        if (!ok) {
            throw new AssertionError(why);
        }
    }

    public static void main(String[] args) throws Exception {
        AssetExchangeTest t = new AssetExchangeTest();
        int n = 0;
        for (var m : AssetExchangeTest.class.getDeclaredMethods()) {
            if (m.getName().startsWith("test")) {
                try {
                    m.invoke(t);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    System.out.println("FAIL " + m.getName() + ": " + e.getCause());
                    throw e;
                }
                System.out.println("PASS " + m.getName());
                n++;
            }
        }
        System.out.println("PASS " + n + " tests");
    }
}
