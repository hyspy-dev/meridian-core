package meridian.core.impl.assets;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The files one server gave its clients, kept on this machine: {@code <server>/assets/}.
 *
 * <p>The client keeps what it downloads only briefly, so a server with mods sends the same files
 * again and again. Everything the server streams through the proxy is written here, under its
 * sha256 - the name the game itself uses for a file - and the next connection hands it to the
 * client from disk instead of asking the server.
 *
 * <pre>
 * assets/
 *   objects/ab/&lt;sha256&gt;      the bytes, checked against the hash before they are kept
 *   objects/tmp/               files still arriving
 *   index.json                 name → hash (first and last seen); hash → size, stored, last used
 * </pre>
 *
 * <p>Nothing is ever removed: there is no limit. The times are kept so that a clean-up, should one
 * be wanted, has what it needs without a new format.
 *
 * <p>More than one connection may keep the same folder - the player and a bot on the same server,
 * or two proxies. A file arrives under a name of its own and is moved into place whole, so a
 * reader never sees half of one; the index is merged with what is on disk under a lock each time it
 * is written, so two writers add up instead of overwriting each other.
 *
 * <p>Disk work runs on {@code executor}, one task after another, never on the connection's thread.
 */
public final class AssetStore {
    private static final Logger log = LoggerFactory.getLogger("meridian-core");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    /** Write the index after this many new files even before a batch ends. */
    private static final int FLUSH_EVERY = 256;
    /** A file left half-arrived longer than this is from a connection that is gone. */
    private static final long STALE_PART_MS = 24L * 60 * 60 * 1000;

    private final Path root;
    private final Path objects;
    private final Path tmp;
    private final Path index;
    private final Path lockFile;
    private final Executor serial;

    /** name → its entry, as this server announced it. */
    private final Map<String, NameEntry> names = new ConcurrentHashMap<>();
    /** sha256 → its entry, for every file kept. */
    private final Map<String, ObjectEntry> objectsIndex = new ConcurrentHashMap<>();
    private volatile boolean dirty;
    private final AtomicInteger sinceFlush = new AtomicInteger();
    /** Hashes being written by this store now, so one is not started twice. */
    private final Map<String, Boolean> arriving = new ConcurrentHashMap<>();

    private AssetStore(Path root, Executor executor) {
        this.root = root;
        this.objects = root.resolve("objects");
        this.tmp = objects.resolve("tmp");
        this.index = root.resolve("index.json");
        this.lockFile = root.resolve("index.lock");
        this.serial = new SerialExecutor(executor);
    }

    /** The store in {@code root} ({@code <server>/assets}); nothing is created until a file arrives. */
    public static AssetStore open(Path root, Executor executor) {
        AssetStore store = new AssetStore(root.toAbsolutePath().normalize(), executor);
        store.readIndex();
        store.serial.execute(store::sweepStaleParts);
        return store;
    }

    public Path root() {
        return root;
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** Whether the file with this sha256 is kept here. */
    public boolean has(String hash) {
        String h = normal(hash);
        return h != null && Files.isRegularFile(objectPath(h));
    }

    /** Where the file with this sha256 is kept, when it is. */
    public Optional<Path> file(String hash) {
        String h = normal(hash);
        if (h == null) {
            return Optional.empty();
        }
        Path p = objectPath(h);
        return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }

    /** The hash this server last gave {@code name}, when it is one this store has heard of. */
    public Optional<String> hashOf(String name) {
        NameEntry e = name == null ? null : names.get(name);
        return e == null ? Optional.empty() : Optional.of(e.hash);
    }

    /** How many files are kept, and their size in bytes, by the index. */
    public long[] totals() {
        long count = 0;
        long bytes = 0;
        for (ObjectEntry e : objectsIndex.values()) {
            count++;
            bytes += e.size;
        }
        return new long[]{count, bytes};
    }

    /** Notes that the file was used - handed to a client or read - now. */
    public void used(String hash) {
        String h = normal(hash);
        if (h == null) {
            return;
        }
        long now = System.currentTimeMillis();
        objectsIndex.computeIfPresent(h, (k, e) -> new ObjectEntry(e.size, e.stored, Math.max(e.lastUsed, now)));
        dirty = true;
    }

    // ------------------------------------------------------------------
    // What the server says it has
    // ------------------------------------------------------------------

    /**
     * Records the server's list of client files ({@code WorldSettings.requiredAssets}), leaving out
     * those {@code gameHas} says the installed game ships as they are - those are the game's, not
     * the server's, and there are tens of thousands of them.
     */
    public void announced(Map<String, String> list, Predicate<String> gameHas) {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, String> e : list.entrySet()) {
            String h = normal(e.getValue());
            if (h == null || gameHas.test(h)) {
                continue;
            }
            names.merge(e.getKey(), new NameEntry(h, now, now), (old, add) -> old.hash.equals(add.hash)
                    ? new NameEntry(old.hash, old.firstSeen, now)
                    : new NameEntry(add.hash, now, now));
        }
        dirty = true;
        flush();
    }

    // ------------------------------------------------------------------
    // Keeping a file as it arrives
    // ------------------------------------------------------------------

    /**
     * Starts keeping a file the server is sending; {@code null} when it is kept already, being kept
     * by this store now, or its hash is not a sha256 (it comes off a wire and goes into a path).
     */
    public Capture capture(String name, String hash, long size) {
        String h = normal(hash);
        if (h == null || has(h) || arriving.putIfAbsent(h, Boolean.TRUE) != null) {
            return null;
        }
        return new Capture(name, h, size);
    }

    /** One file arriving: its parts in order, then {@link #end()} - or {@link #abandon()}. */
    public final class Capture {
        private final String name;
        private final String hash;
        private final long size;
        private Path part;
        private OutputStream out;
        private MessageDigest digest;
        private long written;
        private boolean failed;

        private Capture(String name, String hash, long size) {
            this.name = name;
            this.hash = hash;
            this.size = size;
            serial.execute(this::open);
        }

        private void open() {
            try {
                Files.createDirectories(tmp);
                part = tmp.resolve(hash + "." + ProcessHandle.current().pid() + "." + System.nanoTime() + ".part");
                out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                digest = MessageDigest.getInstance("SHA-256");
            } catch (IOException | NoSuchAlgorithmException e) {
                fail("could not start keeping " + name + ": " + e);
            }
        }

        /** The next piece. It is written later, on the store's queue: the array must not be reused. */
        public void part(byte[] piece) {
            if (piece == null || piece.length == 0) {
                return;
            }
            serial.execute(() -> {
                if (failed || out == null) {
                    return;
                }
                try {
                    out.write(piece);
                    digest.update(piece);
                    written += piece.length;
                } catch (IOException e) {
                    fail("could not write " + name + ": " + e);
                }
            });
        }

        /** The file is whole: kept if it is what its hash says, thrown away if not. */
        public void end() {
            serial.execute(() -> {
                try {
                    if (failed || out == null) {
                        return;
                    }
                    out.close();
                    out = null;
                    String actual = HexFormat.of().formatHex(digest.digest());
                    if (!actual.equals(hash)) {
                        log.warn("meridian-core: {} arrived as something else than its hash says ({} bytes of {}) - not kept",
                                name, written, size);
                        Files.deleteIfExists(part);
                        return;
                    }
                    Path target = objectPath(hash);
                    Files.createDirectories(target.getParent());
                    if (Files.exists(target)) {
                        Files.deleteIfExists(part);     // another connection kept it first
                    } else {
                        try {
                            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
                        } catch (FileAlreadyExistsException raced) {
                            Files.deleteIfExists(part);
                        } catch (IOException e) {
                            if (Files.exists(target)) {
                                Files.deleteIfExists(part);
                            } else {
                                throw e;
                            }
                        }
                    }
                    long now = System.currentTimeMillis();
                    objectsIndex.merge(hash, new ObjectEntry(written, now, now),
                            (old, add) -> new ObjectEntry(old.size, old.stored, Math.max(old.lastUsed, now)));
                    names.merge(name, new NameEntry(hash, now, now), (old, add) -> old.hash.equals(hash)
                            ? new NameEntry(hash, old.firstSeen, now) : new NameEntry(hash, now, now));
                    dirty = true;
                    if (sinceFlush.incrementAndGet() >= FLUSH_EVERY) {
                        writeIndex();
                    }
                } catch (IOException e) {
                    log.warn("meridian-core: could not keep {}: {}", name, e.toString());
                    deleteQuietly(part);
                } finally {
                    arriving.remove(hash);
                }
            });
        }

        /** The stream broke off before the file was whole. */
        public void abandon() {
            serial.execute(() -> {
                closeQuietly();
                deleteQuietly(part);
                arriving.remove(hash);
            });
        }

        private void fail(String why) {
            if (!failed) {
                log.warn("meridian-core: {}", why);
            }
            failed = true;
            closeQuietly();
            deleteQuietly(part);
        }

        private void closeQuietly() {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // going away anyway
                }
                out = null;
            }
        }
    }

    // ------------------------------------------------------------------
    // The index
    // ------------------------------------------------------------------

    /** Writes the index now (on the store's own queue) when anything changed. */
    public void flush() {
        serial.execute(this::writeIndex);
    }

    private void writeIndex() {
        if (!dirty) {
            return;
        }
        sinceFlush.set(0);
        dirty = false;
        try {
            Files.createDirectories(root);
            // One JVM-wide monitor per folder (interned: shared by every class loader that loads
            // this class), and a file lock against other processes.
            synchronized (lockFile.toString().intern()) {
                try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                     FileLock ignored = ch.lock()) {
                    readIndexInto(names, objectsIndex);     // what others wrote meanwhile
                    Path next = root.resolve("index.json." + ProcessHandle.current().pid() + ".tmp");
                    Files.writeString(next, GSON.toJson(toJson()), StandardCharsets.UTF_8);
                    Files.move(next, index, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                }
            }
        } catch (IOException e) {
            dirty = true;
            log.warn("meridian-core: could not write {}: {}", index, e.toString());
        }
    }

    private void readIndex() {
        readIndexInto(names, objectsIndex);
    }

    /** Merges the index on disk into these maps: earliest first sight, latest last sight. */
    private void readIndexInto(Map<String, NameEntry> n, Map<String, ObjectEntry> o) {
        if (!Files.isRegularFile(index)) {
            return;
        }
        try {
            JsonObject json = JsonParser.parseString(Files.readString(index, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject ns = json.has("names") ? json.getAsJsonObject("names") : new JsonObject();
            for (String name : ns.keySet()) {
                JsonObject e = ns.getAsJsonObject(name);
                String h = normal(e.has("hash") ? e.get("hash").getAsString() : null);
                if (h == null) {
                    continue;
                }
                NameEntry disk = new NameEntry(h, longOf(e, "firstSeen"), longOf(e, "lastSeen"));
                n.merge(name, disk, (mine, theirs) -> {
                    long first = Math.min(mine.firstSeen, theirs.firstSeen);
                    return mine.lastSeen >= theirs.lastSeen
                            ? new NameEntry(mine.hash, mine.hash.equals(theirs.hash) ? first : mine.firstSeen, mine.lastSeen)
                            : new NameEntry(theirs.hash, mine.hash.equals(theirs.hash) ? first : theirs.firstSeen, theirs.lastSeen);
                });
            }
            JsonObject os = json.has("objects") ? json.getAsJsonObject("objects") : new JsonObject();
            for (String hash : os.keySet()) {
                String h = normal(hash);
                if (h == null) {
                    continue;
                }
                JsonObject e = os.getAsJsonObject(hash);
                ObjectEntry disk = new ObjectEntry(longOf(e, "size"), longOf(e, "stored"), longOf(e, "lastUsed"));
                o.merge(h, disk, (mine, theirs) -> new ObjectEntry(Math.max(mine.size, theirs.size),
                        Math.min(mine.stored, theirs.stored), Math.max(mine.lastUsed, theirs.lastUsed)));
            }
        } catch (IOException | RuntimeException e) {
            log.warn("meridian-core: {} could not be read ({}) - it is written afresh", index, e.toString());
        }
    }

    private JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("version", 1);
        JsonObject ns = new JsonObject();
        names.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            JsonObject o = new JsonObject();
            o.addProperty("hash", e.getValue().hash);
            o.addProperty("firstSeen", e.getValue().firstSeen);
            o.addProperty("lastSeen", e.getValue().lastSeen);
            ns.add(e.getKey(), o);
        });
        json.add("names", ns);
        JsonObject os = new JsonObject();
        objectsIndex.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            JsonObject o = new JsonObject();
            o.addProperty("size", e.getValue().size);
            o.addProperty("stored", e.getValue().stored);
            o.addProperty("lastUsed", e.getValue().lastUsed);
            os.add(e.getKey(), o);
        });
        json.add("objects", os);
        return json;
    }

    private static long longOf(JsonObject o, String key) {
        return o.has(key) ? o.get(key).getAsLong() : 0L;
    }

    // ------------------------------------------------------------------

    private Path objectPath(String hash) {
        return objects.resolve(hash.substring(0, 2)).resolve(hash);
    }

    /** The hash in the form files are kept under, or null when it is not a sha256. */
    static String normal(String hash) {
        if (hash == null) {
            return null;
        }
        String h = hash.trim().toLowerCase();
        return SHA256.matcher(h).matches() ? h : null;
    }

    /** Files half-arrived from a connection long gone. */
    private void sweepStaleParts() {
        if (!Files.isDirectory(tmp)) {
            return;
        }
        long before = System.currentTimeMillis() - STALE_PART_MS;
        try (DirectoryStream<Path> parts = Files.newDirectoryStream(tmp, "*.part")) {
            for (Path p : parts) {
                if (Files.getLastModifiedTime(p).toMillis() < before) {
                    deleteQuietly(p);
                }
            }
        } catch (IOException ignored) {
            // the next store opened tries again
        }
    }

    private static void deleteQuietly(Path p) {
        if (p == null) {
            return;
        }
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // left for the sweep
        }
    }

    private record NameEntry(String hash, long firstSeen, long lastSeen) {
    }

    private record ObjectEntry(long size, long stored, long lastUsed) {
    }
}
