package meridian.core.impl.assets;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import meridian.core.api.GameAssets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether an entity effect deals damage, by the game's own definition of it.
 *
 * <p>The server sends an effect without its damage calculator: a one-off hit on a touch
 * ({@code Block_Damage}: a fifth of a second of an effect with a {@code DamageCalculator}) and a
 * fall immunity a mushroom shelf gives ({@code Parent: Immunity_Fall}) look the same on the wire.
 * The installed game's {@code Assets.zip} holds both definitions. An effect defined in place - inside
 * an interaction, a block - goes by an id the server makes of where it stands:
 * {@code ***<the asset holding it>_<the keys down to it>} ({@code AssetExtraInfo.generateKey}),
 * {@code ***Block_Damage_Next_EffectId}; a named one by its file's name. An effect hurts when it, or
 * one it inherits from ({@code Parent}), has a {@code DamageCalculator}.
 */
public final class EffectDamage {
    private static final Logger log = LoggerFactory.getLogger("meridian-core");
    private static final String[] WHERE = {"Server/Item/", "Server/Entity/Effects/"};
    private static final String EFFECTS = "Server/Entity/Effects/";

    private final GameAssets assets;
    /** A file's name without {@code .json} &rarr; its paths (an effect's first). */
    private volatile Map<String, java.util.List<String>> index;
    private final Map<String, Optional<Boolean>> answers = new ConcurrentHashMap<>();

    public EffectDamage(GameAssets assets) {
        this.assets = assets;
    }

    /**
     * Whether the effect with this id deals damage; empty when the game's files cannot tell - none
     * at hand, or an effect a server made its own.
     */
    public Optional<Boolean> damages(String effectId) {
        if (effectId == null || effectId.isEmpty() || assets == null || !assets.available()) {
            return Optional.empty();
        }
        return answers.computeIfAbsent(effectId, this::find);
    }

    private Optional<Boolean> find(String effectId) {
        try {
            JsonObject effect = effect(effectId);
            if (effect == null) {
                return Optional.empty();
            }
            return Optional.of(damaging(effect, new HashSet<>()));
        } catch (RuntimeException e) {
            log.debug("meridian-core: effect {} not read from the game's files", effectId, e);
            return Optional.empty();
        }
    }

    /** The effect's definition: a named effect's file, or the object a generated id points into. */
    private JsonObject effect(String id) {
        if (!id.startsWith("*")) {
            return named(id);
        }
        String rest = id.replace("*", "");
        // The holding asset's name has underscores of its own: the longest name that is a file and
        // that the keys after it lead into is the one.
        for (int cut = rest.lastIndexOf('_'); cut > 0; cut = rest.lastIndexOf('_', cut - 1)) {
            String holder = rest.substring(0, cut);
            for (String path : paths(holder)) {
                JsonElement doc = json(path);
                // An item's block is an asset of its own, its document the item's "BlockType".
                for (JsonElement root : new JsonElement[] {doc, step(doc, "BlockType")}) {
                    JsonElement at = root;
                    for (String key : rest.substring(cut + 1).split("_")) {
                        at = step(at, key);
                        if (at == null) {
                            break;
                        }
                    }
                    if (at != null && at.isJsonObject()) {
                        return at.getAsJsonObject();
                    }
                }
            }
        }
        return null;
    }

    private static JsonElement step(JsonElement at, String key) {
        if (at == null) {
            return null;
        }
        if (at.isJsonObject()) {
            return at.getAsJsonObject().get(key);
        }
        if (at.isJsonArray()) {
            JsonArray a = at.getAsJsonArray();
            try {
                int i = Integer.parseInt(key);
                return i >= 0 && i < a.size() ? a.get(i) : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private boolean damaging(JsonObject effect, Set<String> seen) {
        if (effect.has("DamageCalculator")) {
            return true;
        }
        JsonElement parent = effect.get("Parent");
        if (parent != null && parent.isJsonPrimitive()) {
            String name = parent.getAsString();
            if (seen.add(name)) {
                JsonObject p = named(name);
                return p != null && damaging(p, seen);
            }
        }
        return false;
    }

    private JsonObject named(String name) {
        for (String path : paths(name)) {
            if (path.startsWith(EFFECTS)) {
                JsonElement e = json(path);
                return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
            }
        }
        return null;
    }

    private java.util.List<String> paths(String name) {
        Map<String, java.util.List<String>> i = index;
        if (i == null) {
            synchronized (this) {
                i = index;
                if (i == null) {
                    i = new HashMap<>();
                    for (String where : WHERE) {
                        for (String path : assets.list(where)) {
                            if (path.endsWith(".json")) {
                                String file = path.substring(path.lastIndexOf('/') + 1, path.length() - 5);
                                i.computeIfAbsent(file, k -> new java.util.ArrayList<>()).add(path);
                            }
                        }
                    }
                    index = i;
                }
            }
        }
        return i.getOrDefault(name, java.util.List.of());
    }

    private JsonElement json(String path) {
        Optional<byte[]> bytes = assets.read(path);
        return bytes.map(b -> JsonParser.parseString(new String(b, StandardCharsets.UTF_8))).orElse(null);
    }
}
