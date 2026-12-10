package meridian.core.impl.assets;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The player's own asset packs for one server: {@code <server>/assets_custom/}.
 *
 * <p>A pack is what a Hytale mod is: a folder, a {@code .zip}, or a plugin's {@code .jar}, with a
 * {@code manifest.json} and the files under {@code Common/} (what the client draws and plays) and
 * {@code Server/} (definitions). A pack zipped with its folder inside is taken from that folder.
 *
 * <p>Packs are read in the order of their names, case aside - {@code 10_textures} before
 * {@code 20_models} - and a later pack's file wins over an earlier one's of the same name.
 *
 * <p>Of a pack, the {@code Common/} files are used: a file under a name the game or the server
 * has replaces theirs, a new name is added. {@code Server/} definitions are not applied - that is
 * for a later layer, and a pack that has them says so once in the log.
 *
 * <p>Every file's sha256 is what the client knows it by, so each is hashed once; the hashes are kept
 * in {@code <server>/assets/custom-hashes.json} against the file's size and time (or a zip entry's
 * CRC) and taken from there while the file is unchanged.
 */
public final class CustomPacks implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger("meridian-core");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final String COMMON = "Common/";
    private static final String SERVER = "Server/";

    /** A file of a pack: what the client will be told, and where its bytes are. */
    public record PackFile(String name, String hash, long size, String pack, Path location, String entry) {
    }

    /** A pack as read: its name, and how many client files it brought. */
    public record Pack(String name, int files, boolean definitions) {
    }

    private static final CustomPacks NONE = new CustomPacks(null, List.of(), Map.of(), Map.of());

    private final Path dir;
    private final List<Pack> packs;
    /** name → the file that wins it. */
    private final Map<String, PackFile> files;
    /** sha256 → a file with those bytes. */
    private final Map<String, PackFile> byHash;
    private final Map<Path, ZipFile> zips = new java.util.concurrent.ConcurrentHashMap<>();

    private CustomPacks(Path dir, List<Pack> packs, Map<String, PackFile> files, Map<String, PackFile> byHash) {
        this.dir = dir;
        this.packs = packs;
        this.files = files;
        this.byHash = byHash;
    }

    /** No packs at all. */
    public static CustomPacks none() {
        return NONE;
    }

    /**
     * Reads every pack in {@code dir}, hashing what is new; {@code hashCache} is where the hashes are
     * kept between connections. A missing folder is no packs.
     */
    public static CustomPacks load(Path dir, Path hashCache) {
        if (dir == null || !Files.isDirectory(dir)) {
            return NONE;
        }
        long started = System.nanoTime();
        Map<String, JsonObject> cache = readCache(hashCache);
        Map<String, JsonObject> fresh = new LinkedHashMap<>();
        List<Path> entries = new ArrayList<>();
        try (Stream<Path> list = Files.list(dir)) {
            list.filter(p -> !p.getFileName().toString().startsWith("."))
                    .filter(p -> Files.isDirectory(p) || isArchive(p))
                    .forEach(entries::add);
        } catch (IOException e) {
            log.warn("meridian-core: could not list {}: {}", dir, e.toString());
            return NONE;
        }
        entries.sort(Comparator.comparing((Path p) -> p.getFileName().toString(), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(p -> p.getFileName().toString()));
        List<Pack> packs = new ArrayList<>();
        Map<String, PackFile> files = new LinkedHashMap<>();
        int hashed = 0;
        for (Path p : entries) {
            String packName = p.getFileName().toString();
            List<PackFile> found = new ArrayList<>();
            boolean[] definitions = {false};
            try {
                if (Files.isDirectory(p)) {
                    hashed += readFolder(p, packName, cache, fresh, found, definitions);
                } else {
                    hashed += readArchive(p, packName, cache, fresh, found, definitions);
                }
            } catch (IOException | RuntimeException e) {
                log.warn("meridian-core: asset pack {} could not be read: {}", p, e.toString());
                continue;
            }
            for (PackFile f : found) {
                files.put(f.name(), f);     // a later pack wins
            }
            packs.add(new Pack(packName, found.size(), definitions[0]));
            if (definitions[0]) {
                log.info("meridian-core: asset pack {} has Server/ definitions - not applied yet, its Common/ files are",
                        packName);
            }
        }
        Map<String, PackFile> byHash = new LinkedHashMap<>();
        for (PackFile f : files.values()) {
            byHash.putIfAbsent(f.hash(), f);
        }
        if (hashed > 0 || !fresh.keySet().equals(cache.keySet())) {
            writeCache(hashCache, fresh);
        }
        if (!packs.isEmpty()) {
            log.info("meridian-core: {} asset pack(s) in {}: {} client file(s), {} hashed afresh, {} ms",
                    packs.size(), dir, files.size(), hashed, (System.nanoTime() - started) / 1_000_000);
        }
        return new CustomPacks(dir, List.copyOf(packs), Collections.unmodifiableMap(files),
                Collections.unmodifiableMap(byHash));
    }

    public Path dir() {
        return dir;
    }

    public List<Pack> packs() {
        return packs;
    }

    /** The client files, name → the file that wins it. */
    public Map<String, PackFile> files() {
        return files;
    }

    /** The file of this name, when a pack has one. */
    public Optional<PackFile> file(String name) {
        return Optional.ofNullable(name == null ? null : files.get(name));
    }

    /** A file with these bytes, when a pack has one. */
    public Optional<PackFile> byHash(String hash) {
        return Optional.ofNullable(hash == null ? null : byHash.get(hash.toLowerCase()));
    }

    /** The bytes of a pack's file, as a stream the caller closes. */
    public InputStream open(PackFile f) throws IOException {
        if (f.entry() == null) {
            return Files.newInputStream(f.location());
        }
        ZipFile zip = zips.computeIfAbsent(f.location(), p -> {
            try {
                return new ZipFile(p.toFile());
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        ZipEntry e = zip.getEntry(f.entry());
        if (e == null) {
            throw new IOException(f.entry() + " is no longer in " + f.location());
        }
        return zip.getInputStream(e);
    }

    /** The bytes of a pack's file, whole. */
    public Optional<byte[]> read(PackFile f) {
        try (InputStream in = open(f)) {
            return Optional.of(in.readAllBytes());
        } catch (IOException | RuntimeException e) {
            log.warn("meridian-core: {} of pack {} could not be read: {}", f.name(), f.pack(), e.toString());
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        for (ZipFile z : zips.values()) {
            try {
                z.close();
            } catch (IOException ignored) {
                // going away anyway
            }
        }
        zips.clear();
    }

    // ------------------------------------------------------------------
    // Reading a pack
    // ------------------------------------------------------------------

    private static boolean isArchive(Path p) {
        String n = p.getFileName().toString().toLowerCase();
        return Files.isRegularFile(p) && (n.endsWith(".zip") || n.endsWith(".jar"));
    }

    private static int readFolder(Path pack, String packName, Map<String, JsonObject> cache,
                                  Map<String, JsonObject> fresh, List<PackFile> out, boolean[] definitions)
            throws IOException {
        Path root = pack;
        if (!Files.isDirectory(root.resolve("Common")) && !Files.isDirectory(root.resolve("Server"))) {
            // a pack copied with its own folder inside
            try (Stream<Path> inner = Files.list(pack)) {
                List<Path> dirs = inner.filter(Files::isDirectory).toList();
                if (dirs.size() == 1) {
                    root = dirs.get(0);
                }
            }
        }
        definitions[0] = Files.isDirectory(root.resolve("Server"));
        Path common = root.resolve("Common");
        if (!Files.isDirectory(common)) {
            return 0;
        }
        int hashed = 0;
        List<Path> all;
        try (Stream<Path> walk = Files.walk(common)) {
            all = walk.filter(Files::isRegularFile).sorted().toList();
        }
        for (Path f : all) {
            String name = common.relativize(f).toString().replace('\\', '/');
            if (!safe(name)) {
                continue;
            }
            long size = Files.size(f);
            long time = Files.getLastModifiedTime(f).toMillis();
            String key = packName + "|" + name;
            String hash = cached(cache, key, size, time);
            if (hash == null) {
                try (InputStream in = Files.newInputStream(f)) {
                    hash = sha256(in);
                }
                hashed++;
            }
            fresh.put(key, entry(size, time, hash));
            out.add(new PackFile(name, hash, size, packName, f, null));
        }
        return hashed;
    }

    private static int readArchive(Path pack, String packName, Map<String, JsonObject> cache,
                                   Map<String, JsonObject> fresh, List<PackFile> out, boolean[] definitions)
            throws IOException {
        int hashed = 0;
        try (ZipFile zip = new ZipFile(pack.toFile())) {
            String root = rootOf(zip);
            definitions[0] = hasPrefix(zip, root + SERVER);
            String common = root + COMMON;
            List<ZipEntry> entries = new ArrayList<>();
            for (Enumeration<? extends ZipEntry> en = zip.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (!e.isDirectory() && e.getName().startsWith(common)) {
                    entries.add(e);
                }
            }
            entries.sort(Comparator.comparing(ZipEntry::getName));
            for (ZipEntry e : entries) {
                String name = e.getName().substring(common.length());
                if (!safe(name)) {
                    continue;
                }
                long size = e.getSize();
                long crc = e.getCrc();
                String key = packName + "|" + name;
                String hash = cached(cache, key, size, crc);
                if (hash == null) {
                    try (InputStream in = zip.getInputStream(e)) {
                        hash = sha256(in);
                    }
                    hashed++;
                }
                fresh.put(key, entry(size, crc, hash));
                out.add(new PackFile(name, hash, size, packName, pack, e.getName()));
            }
        }
        return hashed;
    }

    /** "" when the pack's files are at the archive's top, else the one folder they sit in. */
    private static String rootOf(ZipFile zip) {
        if (hasPrefix(zip, COMMON) || hasPrefix(zip, SERVER) || zip.getEntry("manifest.json") != null) {
            return "";
        }
        String only = null;
        for (Enumeration<? extends ZipEntry> en = zip.entries(); en.hasMoreElements(); ) {
            String n = en.nextElement().getName();
            int slash = n.indexOf('/');
            if (slash <= 0) {
                return "";
            }
            String top = n.substring(0, slash + 1);
            if (only == null) {
                only = top;
            } else if (!only.equals(top)) {
                return "";
            }
        }
        return only == null ? "" : only;
    }

    private static boolean hasPrefix(ZipFile zip, String prefix) {
        for (Enumeration<? extends ZipEntry> en = zip.entries(); en.hasMoreElements(); ) {
            if (en.nextElement().getName().startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** A name the client may be given: relative, no climbing out, no empty parts. */
    private static boolean safe(String name) {
        if (name.isEmpty() || name.startsWith("/") || name.contains("\\")) {
            return false;
        }
        for (String part : name.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Hashes, kept between connections
    // ------------------------------------------------------------------

    private static String cached(Map<String, JsonObject> cache, String key, long size, long stamp) {
        JsonObject e = cache.get(key);
        if (e == null || !e.has("hash") || !e.has("size") || !e.has("stamp")) {
            return null;
        }
        return e.get("size").getAsLong() == size && e.get("stamp").getAsLong() == stamp
                ? AssetStore.normal(e.get("hash").getAsString()) : null;
    }

    private static JsonObject entry(long size, long stamp, String hash) {
        JsonObject e = new JsonObject();
        e.addProperty("size", size);
        e.addProperty("stamp", stamp);
        e.addProperty("hash", hash);
        return e;
    }

    private static Map<String, JsonObject> readCache(Path file) {
        Map<String, JsonObject> out = new LinkedHashMap<>();
        if (file == null || !Files.isRegularFile(file)) {
            return out;
        }
        try {
            JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            for (String k : json.keySet()) {
                if (json.get(k).isJsonObject()) {
                    out.put(k, json.getAsJsonObject(k));
                }
            }
        } catch (IOException | RuntimeException e) {
            log.info("meridian-core: {} could not be read ({}) - the packs are hashed afresh", file, e.toString());
        }
        return out;
    }

    private static void writeCache(Path file, Map<String, JsonObject> entries) {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            JsonObject json = new JsonObject();
            entries.forEach(json::add);
            Path next = file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
            Files.writeString(next, GSON.toJson(json), StandardCharsets.UTF_8);
            Files.move(next, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.info("meridian-core: could not keep the pack hashes in {}: {}", file, e.toString());
        }
    }

    static String sha256(InputStream in) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream d = new DigestInputStream(in, md)) {
                d.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 not available", e);
        }
    }
}
