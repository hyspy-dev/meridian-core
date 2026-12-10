package meridian.core.impl.interaction;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import meridian.core.impl.InteractionRegistry;
import meridian.protocol.ApplyEffectInteraction;
import meridian.protocol.BlockType;
import meridian.protocol.DamageEntityInteraction;
import meridian.protocol.EntityEffect;
import meridian.protocol.InteractionType;
import meridian.protocol.RootInteraction;

/**
 * Whether touching a block hurts, by what the server runs when a body touches it.
 *
 * <p>The server has no "harmful" flag on a block. A body that touches one - in it, or standing on
 * it - runs the block's {@code CollisionEnter} and {@code Collision} interactions
 * ({@code CollisionResult.defaultTriggerBlocksProcessing}). A cactus or a campfire hurts through a
 * {@code DamageEntity} there, or through an effect it puts on: a brazier's {@code Burn}, the
 * {@code Block_Damage} chain's own one-off effect with a damage calculator. An orchid only changes
 * its state, a launch pad pushes, a web slows others than players: none of those hurt.
 *
 * <p>Both catalogs reach the client: the block's interactions in its type, the chains in
 * {@code UpdateRootInteractions} / {@code UpdateInteractions}, the effects in
 * {@code UpdateEntityEffects} - a modded server's blocks are told the same way. An effect's damage
 * calculator is not sent: an effect hurts when it is a debuff, deals damage over time
 * ({@code damageCalculatorCooldown}) or takes from a stat; else the game's own definition of it
 * says ({@link meridian.core.impl.assets.EffectDamage}); with none at hand, an effect with nothing
 * to show for itself - no look, no icon, no model, no stats - that lasts a blink is a hit.
 */
public final class ContactHarm {

    private final InteractionRegistry registry;
    private final IntFunction<EntityEffect> effects;
    private final IntSupplier version;
    /** Whether the game's files give an effect (by id) a damage calculator; empty when they cannot tell. */
    private final java.util.function.Function<String, java.util.Optional<Boolean>> damageInAssets;
    /** An effect that has nothing to it and lasts no longer than this is a hit, when no file tells. */
    private static final float BLINK = 0.5f;
    /** Root interaction id &rarr; whether it hurts; dropped when a catalog changes. */
    private final Map<Integer, Boolean> roots = new ConcurrentHashMap<>();
    private volatile int seen = Integer.MIN_VALUE;

    /**
     * @param effects the server's entity effects by index
     * @param version changes whenever the effect catalog does
     */
    public ContactHarm(InteractionRegistry registry, IntFunction<EntityEffect> effects, IntSupplier version,
                       java.util.function.Function<String, java.util.Optional<Boolean>> damageInAssets) {
        this.registry = registry;
        this.effects = effects;
        this.version = version;
        this.damageInAssets = damageInAssets;
    }

    /** Whether a body touching a block of this type is hurt by it. */
    public boolean hurts(BlockType type) {
        Map<InteractionType, Integer> on = type == null ? null : type.interactions;
        if (on == null || on.isEmpty()) {
            return false;
        }
        return hurtsRoot(on.get(InteractionType.CollisionEnter)) || hurtsRoot(on.get(InteractionType.Collision));
    }

    private boolean hurtsRoot(Integer rootId) {
        if (rootId == null || rootId < 0) {
            return false;
        }
        int now = registry.version() * 31 + version.getAsInt();
        if (now != seen) {
            roots.clear();
            seen = now;
        }
        return roots.computeIfAbsent(rootId, this::walk);
    }

    private boolean walk(int rootId) {
        RootInteraction root = registry.root(rootId).orElse(null);
        if (root == null) {
            return false;
        }
        CompiledInteraction chain = InteractionFlattener.compile(rootId, root.interactions,
                id -> registry.interaction(id).orElse(null));
        for (FlatOp op : chain.ops()) {
            if (op instanceof FlatOp.Node n && hurts(n.interaction())) {
                return true;
            }
        }
        return false;
    }

    private boolean hurts(meridian.protocol.Interaction node) {
        if (node instanceof DamageEntityInteraction) {
            return true;
        }
        if (node instanceof ApplyEffectInteraction apply) {
            return hurts(effects.apply(apply.effectId));
        }
        return false;
    }

    /** Whether an effect put on by a touch harms the body. */
    boolean hurts(EntityEffect e) {
        if (e == null) {
            return false;
        }
        if (e.debuff || e.damageCalculatorCooldown > 0) {
            return true;
        }
        if (e.statModifiers != null) {
            for (Float v : e.statModifiers.values()) {
                if (v != null && v < 0) {
                    return true;
                }
            }
        }
        java.util.Optional<Boolean> told = damageInAssets.apply(e.id);
        if (told.isPresent()) {
            return told.get();
        }
        boolean bare = e.applicationEffects == null && e.statusEffectIcon == null && e.modelOverride == null
                && (e.statModifiers == null || e.statModifiers.isEmpty()) && !e.infinite;
        return bare && e.duration <= BLINK;
    }

    /**
     * Why a block type hurts, in words - the effects and damage its touch chains carry - for a look at
     * what core decided; empty for a type with no touch chain.
     */
    public java.util.List<String> why(BlockType type) {
        java.util.List<String> out = new java.util.ArrayList<>();
        Map<InteractionType, Integer> on = type == null ? null : type.interactions;
        if (on == null) {
            return out;
        }
        for (InteractionType t : new InteractionType[] {InteractionType.CollisionEnter, InteractionType.Collision}) {
            Integer rootId = on.get(t);
            RootInteraction root = rootId == null ? null : registry.root(rootId).orElse(null);
            if (root == null) {
                continue;
            }
            CompiledInteraction chain = InteractionFlattener.compile(rootId, root.interactions,
                    id -> registry.interaction(id).orElse(null));
            for (FlatOp op : chain.ops()) {
                if (op instanceof FlatOp.Node n) {
                    if (n.interaction() instanceof DamageEntityInteraction) {
                        out.add(t + ": DamageEntity");
                    } else if (n.interaction() instanceof ApplyEffectInteraction a) {
                        EntityEffect e = effects.apply(a.effectId);
                        out.add(t + ": effect " + (e == null ? "#" + a.effectId : e.id) + (hurts(e) ? " hurts" : ""));
                    }
                }
            }
        }
        return out;
    }
}
