package meridian.core.impl.navigation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.PriorityQueue;
import java.util.Set;
import meridian.core.api.BlockPos;
import meridian.core.api.Goal;
import meridian.core.api.Movement.Gait;
import meridian.core.api.Movement.Kind;
import meridian.core.api.Movement;
import meridian.core.api.Navigator.Step;
import meridian.core.api.Vec3;

/**
 * A* over the places the body can be - standing on the ground, swimming in a fluid, holding on to
 * something climbable, in the air where it may fly - the edges being the body's moves: a walk (a
 * step up or down included), a jump up, a pull-up onto a ledge, a drop it survives unhurt (any
 * height into deep water), a running or sprinting jump over a gap, a swim, a climb, a flight. Costs
 * are seconds; the guess is the straight distance at the body's fastest.
 *
 * <p>The reach of each move is the body's own ({@link Movement#capabilities()}, worked out by its
 * physics). A way is still only a plan: the walker plays it on a copy of the body before playing it
 * for real, and a move that would not arrive is banned and the search run again.
 *
 * <p>Diagonal edges are walks and swims only, and only where both corners leave room. A search has
 * a budget of places - none of time: the same world gives the same way on a busy machine. A way that
 * does not reach the goal says why ({@link Why}): every place a walk gets to was looked at, the budget
 * ran out, or the world core knows ends there; it leads to the place it saw nearest the goal.
 */
final class PathFinder {

    /**
     * The most places one search looks at: counted in places, never in time - the same world gives the
     * same way on a busy machine. A search that runs out says so ({@link Why#NOT_LOOKED_THROUGH}); it is
     * not "no way". (A place costs some 40 microseconds: this many is about five seconds at the worst.)
     */
    static final int MAX_NODES = 120_000;

    /**
     * Whether the search on this thread is still wanted - the trip or the job it is for still on. Looked
     * at every so often: a death, a stop or a cancel ends a long search at once, not when it is through.
     */
    static final ThreadLocal<java.util.function.BooleanSupplier> WANTED = new ThreadLocal<>();

    private static final int[][] DIRS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    /**
     * The room a swimming body needs over the cell it swims in. Navigation's own: core's body is as
     * tall in a fluid as on land ({@link Movement.Capabilities#height}), crouched when it dives.
     */
    static final double SWIM_ROOM = 0.9;
    /**
     * The highest a swimmer gets onto a bank, over the cell it swims in - a jump out of the water.
     * Navigation's own, and short of the body's: core's body leaves the water as a whole jump from
     * a block under the surface.
     */
    static final double BANK_EXIT = 1.6;
    /** Above a step, a little room: the feet stand on a block's top, not a hair under it. */
    private static final double STEP_ROOM = 0.1;

    /** Where the body is at a place. */
    enum Mode { GROUND, WATER, CLIMB, AIR }

    /** Why a way ends where it does. */
    enum Why {
        /** At the goal. */
        THERE,
        /** Every place a walk gets to from here was looked at, all of them known: no walk goes there. */
        NO_WALK,
        /** The walk runs into the edge of the world core knows: it may go on beyond. */
        WORLD_ENDS,
        /** The search's budget of places ran out with places still to look at. */
        NOT_LOOKED_THROUGH
    }

    /** A way: its moves, whether it reaches the goal (or only gets nearer), and why it ends there. */
    record Way(List<Step> steps, boolean complete, Why why) {

        Way(List<Step> steps, boolean complete) {
            this(steps, complete, complete ? Why.THERE : Why.NOT_LOOKED_THROUGH);
        }
    }

    /**
     * What a walk from a place gets to: the way toward the goal, and every place on the ground or on a
     * climbable the search stood at, each with the cost of getting there.
     */
    record Reach(Way way, Map<BlockPos, Double> places) {}

    private record Node(int x, int y, int z, Mode mode, double feet, double g, double h, Node parent, Kind kind,
                        Gait gait, BlockPos door) {

        Node(int x, int y, int z, Mode mode, double feet, double g, double h, Node parent, Kind kind, Gait gait) {
            this(x, y, z, mode, feet, g, h, parent, kind, gait, null);
        }

        double f() {
            return g + h;
        }
    }

    private final Movement movement;
    /** Where the body stands and fits: the ground, the same for every player. */
    private final meridian.core.api.World ground;

    PathFinder(Movement movement, meridian.core.api.World ground) {
        this(movement, ground, () -> null);
    }

    PathFinder(Movement movement, meridian.core.api.World ground,
               java.util.function.Supplier<meridian.core.impl.movement.RunUps> runUps) {
        this.movement = movement;
        this.ground = ground;
        this.runUps = runUps;
    }

    /** How a sprinting jump flies after a run-up; gives {@code null} where core does not work it out. */
    private final java.util.function.Supplier<meridian.core.impl.movement.RunUps> runUps;

    /**
     * The way from the body at {@code (sx, sy, sz)} with the feet at {@code feet} to {@code goal},
     * leaving out the moves in {@code banned} (from one cell to another, see {@link #edge}).
     */
    Way find(int sx, int sy, int sz, double feet, Goal goal, Set<String> banned) {
        return search(sx, sy, sz, feet, goal, banned, null, null);
    }

    /**
     * {@link #find} from a place the body is not at - on the ground there - keeping every place the
     * walk gets to: what a way made for the body (dug, built) may lead to, or start from.
     */
    Reach reach(int sx, int sy, int sz, double feet, Goal goal, boolean fromBody) {
        return reach(sx, sy, sz, feet, goal, fromBody, Set.of());
    }

    /** {@link #reach(int, int, int, double, Goal, boolean)} with the moves in {@code banned} left out. */
    Reach reach(int sx, int sy, int sz, double feet, Goal goal, boolean fromBody, Set<String> banned) {
        Map<BlockPos, Double> places = new HashMap<>();
        Way way = search(sx, sy, sz, feet, goal, banned, fromBody ? null : Mode.GROUND, places);
        return new Reach(way, places);
    }

    /** How many places the last search looked at: what a long search cost, for the log. */
    volatile int lastLooked;

    private Way search(int sx, int sy, int sz, double feet, Goal goal, Set<String> banned, Mode startAs,
                       Map<BlockPos, Double> places) {
        Movement.Capabilities caps = movement.capabilities();
        World w = new World(movement, ground);
        PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> Double.compare(a.f(), b.f()));
        Map<Long, Double> best = new HashMap<>();
        Set<Long> closed = new HashSet<>();
        Movement.State now = movement.state();
        Mode startMode = startAs != null ? startAs : now.swimming() ? Mode.WATER : now.climbing() ? Mode.CLIMB
                : now.flying() ? Mode.AIR : Mode.GROUND;
        if (startMode == Mode.AIR && !(caps.canFly() && movement.flightOn()) && w.stand(sx, sy, sz).isPresent()) {
            startMode = Mode.GROUND;       // flight off, flying just over the ground: on from it afoot
        }
        Node start = new Node(sx, sy, sz, startMode, feet, 0, guess(sx, sy, sz, goal, caps), null, null, null);
        open.add(start);
        best.put(key(sx, sy, sz, startMode), 0.0);
        Node nearest = start;
        int expanded = 0;
        boolean cut = false;
        while (!open.isEmpty()) {
            Node n = open.poll();
            long k = key(n.x(), n.y(), n.z(), n.mode());
            if (!closed.add(k)) {
                continue;
            }
            if (places != null && (n.mode() == Mode.GROUND || n.mode() == Mode.CLIMB)) {
                places.putIfAbsent(new BlockPos(n.x(), n.y(), n.z()), n.g());
            }
            if (goal.reachedBy(n.x(), n.y(), n.z()) && n.mode() != Mode.AIR && n.mode() != Mode.CLIMB) {
                lastLooked = expanded;
                return new Way(steps(n), true, Why.THERE);
            }
            if (n.h() < nearest.h()) {
                nearest = n;
            }
            if (++expanded > MAX_NODES) {
                cut = true;
                break;
            }
            if ((expanded & 1023) == 0) {
                java.util.function.BooleanSupplier wanted = WANTED.get();
                if (wanted != null && !wanted.getAsBoolean()) {
                    cut = true;     // nobody waits for it any more
                    break;
                }
            }
            List<Node> next = new ArrayList<>();
            switch (n.mode()) {
                case GROUND -> {
                    ground(n, caps, w, goal, next);
                    leaps(n, caps, w, goal, next);
                    intoWater(n, caps, w, goal, next);
                    climbs(n, caps, w, goal, next);
                }
                case WATER -> swims(n, caps, w, goal, next);
                case CLIMB -> climbs(n, caps, w, goal, next);
                case AIR -> { }
            }
            if (caps.canFly() && movement.flightOn()) {
                flights(n, caps, w, goal, next);
            } else if (n.mode() == Mode.AIR) {
                descend(n, caps, w, goal, next);   // flight off: in the air, only straight down to land
            }
            for (Node m : next) {
                // From the block the move starts at: a leap's run-up goes before it.
                Node from = m.parent() != null ? m.parent() : n;
                if (banned.contains(edge(from.x(), from.y(), from.z(), m.x(), m.y(), m.z(), m.kind()))) {
                    continue;
                }
                long nk = key(m.x(), m.y(), m.z(), m.mode());
                if (closed.contains(nk)) {
                    continue;
                }
                Double known = best.get(nk);
                if (known == null || m.g() < known) {
                    best.put(nk, m.g());
                    open.add(m);
                }
            }
        }
        lastLooked = expanded;
        return new Way(steps(nearest), false, cut ? Why.NOT_LOOKED_THROUGH : w.sawUnknown ? Why.WORLD_ENDS : Why.NO_WALK);
    }

    // ------------------------------------------------------------------
    // Straightened
    // ------------------------------------------------------------------

    /** How far apart the places a straight line over the ground is checked at are. */
    private static final double ALONG = 0.2;
    /** Room kept round the body's sides on a straight line. */
    private static final double SIDE_ROOM = 0.05;

    /**
     * The way with its walks over level ground straightened: from where the body is, or the last
     * point kept, on to the farthest walk of a run of them that a straight line reaches - the whole
     * body over the same floor all the way, nothing in the way, nothing that burns, no fluid. A
     * corner of the grid becomes a slant, and turns come fewer and gentler. The walk before a move
     * of another kind - a jump, a pull-up, a leap, a door - is kept, so that move starts where it
     * was planned from.
     */
    List<Step> straightened(Vec3 from, List<Step> steps) {
        if (steps.size() < 2) {
            return steps;
        }
        Movement.Capabilities caps = movement.capabilities();
        World w = new World(movement, ground);
        double half = caps.width() / 2 + SIDE_ROOM;
        List<Step> out = new ArrayList<>(steps.size());
        double ax = from.x();
        double az = from.z();
        double feet = from.y();
        int i = 0;
        while (i < steps.size()) {
            Step st = steps.get(i);
            if (!level(st, feet)) {
                out.add(st);
                ax = st.x() + 0.5;
                az = st.z() + 0.5;
                feet = st.feet();
                i++;
                continue;
            }
            int last = i;
            for (int k = i + 1; k < steps.size() && level(steps.get(k), feet) && skippable(steps, k - 1); k++) {
                if (!straight(w, ax, az, steps.get(k).x() + 0.5, steps.get(k).z() + 0.5, feet, half, caps.height())) {
                    break;
                }
                last = k;
            }
            Step kept = steps.get(last);
            out.add(kept);
            ax = kept.x() + 0.5;
            az = kept.z() + 0.5;
            feet = kept.feet();
            i = last + 1;
        }
        return out;
    }

    /** A walk on the level at {@code feet}, through no door. */
    private static boolean level(Step s, double feet) {
        return s.kind() == Kind.WALK && s.door() == null && Math.abs(s.feet() - feet) < 1e-3
                && s.gait() != Gait.SPRINT;
    }

    /** A walk that may be left out of a straight line: one that a walk follows. */
    private static boolean skippable(List<Step> steps, int i) {
        return i + 1 < steps.size() && steps.get(i + 1).kind() == Kind.WALK && steps.get(i + 1).door() == null;
    }

    /** Whether the whole body goes along the line over the same floor, nothing in its way. */
    private static boolean straight(World w, double x0, double z0, double x1, double z1, double feet, double half,
                                    double height) {
        double dx = x1 - x0;
        double dz = z1 - z0;
        double len = Math.hypot(dx, dz);
        int n = Math.max(1, (int) Math.ceil(len / ALONG));
        int y = (int) Math.floor(feet + 1e-3);
        for (int t = 0; t <= n; t++) {
            double px = x0 + dx * t / n;
            double pz = z0 + dz * t / n;
            if (!w.fits(px, feet, pz, height)) {
                return false;
            }
            for (int c = 0; c < 4; c++) {
                int cx = (int) Math.floor(px + ((c & 1) == 0 ? -half : half));
                int cz = (int) Math.floor(pz + ((c & 2) == 0 ? -half : half));
                OptionalDouble under = w.stand(cx, y, cz);
                if (under.isEmpty() || Math.abs(under.getAsDouble() - feet) > 1e-3) {
                    return false;
                }
                Movement.Cell at = w.cell(cx, y, cz);
                Movement.Cell head = w.cell(cx, y + 1, cz);
                if (at.fluid() != null || head.fluid() != null) {
                    return false;
                }
            }
            // Nothing that hurts or slows within a hand of the body: a touch on the side is a touch.
            for (int c = 0; c < 4; c++) {
                int cx = (int) Math.floor(px + ((c & 1) == 0 ? -half - CLEARANCE : half + CLEARANCE));
                int cz = (int) Math.floor(pz + ((c & 2) == 0 ? -half - CLEARANCE : half + CLEARANCE));
                if (burns(w, cx, y, cz) || w.slows(cx, y, cz)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** The name of a move from one cell to another, for banning it. */
    static String edge(int x0, int y0, int z0, int x1, int y1, int z1, Kind kind) {
        return x0 + "," + y0 + "," + z0 + ">" + x1 + "," + y1 + "," + z1 + ":" + kind;
    }

    // ------------------------------------------------------------------
    // The ground
    // ------------------------------------------------------------------

    private void ground(Node n, Movement.Capabilities caps, World w, Goal goal, List<Node> out) {
        int up = (int) Math.ceil(Math.max(caps.mantleHeight(), caps.jumpHeight()));
        int down = (int) Math.floor(caps.safeDrop());
        for (int[] d : DIRS) {
            boolean diagonal = d[0] != 0 && d[1] != 0;
            for (int dy = up; dy >= -down; dy--) {
                int x = n.x() + d[0];
                int y = n.y() + dy;
                int z = n.z() + d[1];
                OptionalDouble stand = w.stand(x, y, z);
                if (stand.isEmpty()) {
                    // A shut door on the level: through it, once it is opened.
                    if (!diagonal && Math.abs(y - n.feet()) <= caps.stepHeight() + 1e-6) {
                        BlockPos door = w.closedDoor(x, y, z);
                        if (door != null && w.cell(x, y - 1, z).solid()) {
                            out.add(new Node(x, y, z, Mode.GROUND, y, n.g() + 1.0 / caps.runSpeed() + 1.0,
                                    guess(x, y, z, goal, caps), n, Kind.WALK, Gait.RUN, door));
                        }
                    }
                    continue;
                }
                double feet = stand.getAsDouble();
                double rise = feet - n.feet();
                Kind kind;
                double cost;
                double dist = diagonal ? Math.sqrt(2) : 1;
                if (Math.abs(rise) <= caps.stepHeight() + 1e-6) {
                    kind = Kind.WALK;
                    cost = dist / caps.runSpeed();
                } else if (rise > 0 && rise <= caps.jumpHeight() + 1e-6) {
                    kind = Kind.JUMP;
                    cost = (dist + rise) / caps.runSpeed();
                } else if (rise > 0 && rise <= caps.mantleHeight() + 1e-6) {
                    // By its length, not its time (a pull-up takes 1.5 s): a shorter way over a ledge
                    // is liked better than a longer one round it.
                    kind = Kind.MANTLE;
                    cost = (dist + rise) / caps.runSpeed();
                } else if (rise < 0 && -rise <= caps.safeDrop()) {
                    kind = Kind.DROP;
                    cost = 0.3 + caps.fallSeconds(-rise) + 0.3 * -rise / caps.safeDrop();
                } else {
                    continue;
                }
                if (diagonal) {
                    if (kind != Kind.WALK) {
                        continue;
                    }
                    double top = Math.max(feet, n.feet());
                    // Both corners leave room for the body: no cutting past a block, nor brushing
                    // through a bramble or a fire on the corner.
                    int ty = (int) Math.floor(top + 1e-3);
                    if (!w.fits(n.x() + d[0] + 0.5, top, n.z() + 0.5, caps.height())
                            || !w.fits(n.x() + 0.5, top, n.z() + d[1] + 0.5, caps.height())
                            || burns(w, n.x() + d[0], ty, n.z()) || burns(w, n.x(), ty, n.z() + d[1])
                            || w.slows(n.x() + d[0], ty, n.z()) || w.slows(n.x(), ty, n.z() + d[1])) {
                        continue;
                    }
                }
                if (kind == Kind.JUMP || kind == Kind.MANTLE) {
                    // Room to rise where it stands.
                    if (!w.fits(n.x() + 0.5, n.feet(), n.z() + 0.5, caps.height() + rise)) {
                        continue;
                    }
                } else if (kind == Kind.DROP) {
                    // A clear fall over the landing, from the height it steps off at.
                    if (!w.fits(x + 0.5, feet, z + 0.5, caps.height() - rise)) {
                        continue;
                    }
                }
                int fy = (int) Math.floor(feet + 1e-3);
                if (w.slows(x, fy, z)) {
                    // A web: gone through only where going round costs more.
                    cost = cost * SLOW_FACTOR + SLOW_COST;
                }
                if (besideHarm(w, x, fy, z)) {
                    // Next to a cactus or a fire: the body sways as it walks, and a touch on the side
                    // hurts as one on top does - a step further off is liked better.
                    cost += BESIDE_HARM_COST;
                }
                out.add(new Node(x, y, z, Mode.GROUND, feet, n.g() + cost, guess(x, y, z, goal, caps), n, kind,
                        Gait.RUN));
            }
        }
    }

    /** How far from the body's sides nothing that hurts or slows may be on a straightened line. */
    private static final double CLEARANCE = 0.2;
    /** What standing next to something that hurts costs more. */
    private static final double BESIDE_HARM_COST = 1.5;

    /** Whether something that hurts is beside the body's cells (feet and head) at {@code (x, y, z)}. */
    private static boolean besideHarm(World w, int x, int y, int z) {
        for (int[] d : SIDES) {
            if (burns(w, x + d[0], y, z + d[1])) {
                return true;
            }
        }
        return false;
    }

    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    /** A cell that slows the body (a web) costs this many times its walk ... */
    private static final double SLOW_FACTOR = 3;
    /** ... and this many seconds more: a detour of a few blocks is liked better. */
    private static final double SLOW_COST = 3;

    /** The widest gap a leap is looked for over, blocks. */
    private static final int MAX_GAP = 7;
    /** A leap is planned to come down at least this far onto the far side. */
    private static final double LEAP_MARGIN = 0.2;
    /** How far under a ledge's top the head may be for the hands to take it ({@code MANTLE_OVER_HEAD}). */
    private static final double GRAB_UNDER = 0.157;
    /** ... planned with the head this much higher than that. */
    private static final double GRAB_MARGIN = 0.1;
    /** What a pull-up at the end of a leap costs more: the hands could slip. */
    private static final double GRAB_COST = 0.6;

    /**
     * Sprinting jumps over a gap along an axis, after a run-up: the level ground ahead up to the gap,
     * up to {@link meridian.core.impl.movement.RunUps#MOST} blocks of it, sprinted along - the longer
     * the run-up, the faster the take-off. No ground under the blocks between, room for the arc over
     * (and under) them. Across, the ground from three up to two down:
     * <ul>
     *   <li>come down on, when the feet are over its top as the body's front passes its near side;</li>
     *   <li>or its ledge taken by the hands, when the body meets its wall short of the top with the
     *       head no more than a hand under it - then pulled up onto.</li>
     * </ul>
     * Where core does not work out the run-ups, the running and sprinting jumps from the block the
     * body is on, as {@link Movement.Capabilities} gives them.
     */
    private void leaps(Node n, Movement.Capabilities caps, World w, Goal goal, List<Node> out) {
        meridian.core.impl.movement.RunUps ru = runUps.get();
        if (ru == null) {
            standingLeaps(n, caps, w, goal, out);
            return;
        }
        double height = caps.height();
        for (int i = 0; i < 4; i++) {
            int[] d = DIRS[i];
            // The run-up: the level ground ahead, up to the gap.
            int run = 0;
            boolean level = true;
            while (run <= ru.most()) {
                int cx = n.x() + d[0] * (run + 1);
                int cz = n.z() + d[1] * (run + 1);
                OptionalDouble at = w.stand(cx, n.y(), cz);
                if (at.isEmpty()) {
                    break;
                }
                if (Math.abs(at.getAsDouble() - n.feet()) > 1e-3 || burns(w, cx, n.y(), cz)) {
                    level = false;
                    break;
                }
                run++;
            }
            if (!level || run > ru.most()) {
                continue;
            }
            int tx = n.x() + d[0] * run;
            int tz = n.z() + d[1] * run;
            for (int gap = 1; gap <= MAX_GAP; gap++) {
                int gx = tx + d[0] * gap;
                int gz = tz + d[1] * gap;
                if (!w.fits(gx + 0.5, n.feet(), gz + 0.5, height + 1) || w.stand(gx, n.y(), gz).isPresent()) {
                    break;
                }
                int lx = tx + d[0] * (gap + 1);
                int lz = tz + d[1] * (gap + 1);
                int up = Math.max(1, (int) Math.floor(caps.mantleHeight() + 1e-6));
                for (int dy = up; dy >= -2; dy--) {
                    OptionalDouble stand = w.stand(lx, n.y() + dy, lz);
                    if (stand.isEmpty()) {
                        continue;
                    }
                    double feet = stand.getAsDouble();
                    double rise = feet - n.feet();
                    double over = ru.feetWhenFrontAt(run, gap + LEAP_MARGIN);
                    boolean lands = !Double.isNaN(over) && over >= rise + 0.02;
                    double atWall = ru.feetWhenFrontAt(run, gap);
                    boolean grabs = !lands && caps.mantleHeight() > 0 && rise <= caps.mantleHeight() + 1e-6
                            && !Double.isNaN(atWall) && atWall < rise
                            && atWall + height >= rise - GRAB_UNDER + GRAB_MARGIN;
                    if (!lands && !grabs) {
                        break;
                    }
                    if (!arcRoom(w, ru, run, tx, tz, d, gap, n.feet(), rise, height)) {
                        break;
                    }
                    if (lands && rise > 0 && !w.fits(lx + 0.5, n.feet(), lz + 0.5, height + rise + 0.5)) {
                        break;
                    }
                    // The run-up's blocks, sprinted along, then the leap.
                    Node from = n;
                    double g = n.g();
                    for (int j = 1; j <= run; j++) {
                        int cx = n.x() + d[0] * j;
                        int cz = n.z() + d[1] * j;
                        g += 1.0 / caps.runSpeed();
                        from = new Node(cx, n.y(), cz, Mode.GROUND, n.feet(), g, guess(cx, n.y(), cz, goal, caps), from,
                                Kind.WALK, Gait.SPRINT);
                    }
                    boolean running = run == 0 && lands && rise <= 1 && rise >= -2
                            && gap + (rise > 0 ? 0.6 : 0) <= caps.runLeap() - 0.2;
                    // By length, as climbs are: the gap and the landing's block, and what is climbed.
                    double cost = (gap + 1 + Math.max(rise, 0)) / caps.runSpeed() + 0.4 + (grabs ? GRAB_COST : 0);
                    out.add(new Node(lx, n.y() + dy, lz, Mode.GROUND, feet, g + cost,
                            guess(lx, n.y() + dy, lz, goal, caps), from, Kind.LEAP, running ? Gait.RUN : Gait.SPRINT));
                    break;
                }
            }
        }
    }

    /** Something that burns where the body would be. */
    private static boolean burns(World w, int x, int y, int z) {
        return w.cell(x, y, z).hurts() || w.cell(x, y + 1, z).hurts();
    }

    /**
     * Room for the body over the gap's blocks along the flight - down to where the feet go on it,
     * when that is under the edge, and up over the landing's top.
     */
    private static boolean arcRoom(World w, meridian.core.impl.movement.RunUps ru, int run, int tx, int tz, int[] d,
                                   int gap, double feet, double rise, double height) {
        for (int j = 1; j <= gap; j++) {
            double y = ru.feetWhenFrontAt(run, Math.min(j + 1.0, gap));
            double low = Math.min(0, Double.isNaN(y) ? rise : Math.min(y, j == gap ? rise : y)) - 0.1;
            double top = Math.max(1, Math.max(rise, 0) + 0.2) + height;
            if (!w.fits(tx + d[0] * j + 0.5, feet + low, tz + d[1] * j + 0.5, top - low)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Running jumps over a gap along an axis from the block the body is on: no ground under the
     * cells between, room for the arc over them, ground across - level, a block up or down - within
     * what a running jump carries, else what a sprinting one does.
     */
    private void standingLeaps(Node n, Movement.Capabilities caps, World w, Goal goal, List<Node> out) {
        double far = caps.sprintLeap() > 0 ? caps.sprintLeap() : caps.runLeap();
        if (far < 1.5) {
            return;
        }
        int maxGap = (int) Math.floor(far);
        for (int i = 0; i < 4; i++) {
            int[] d = DIRS[i];
            for (int gap = 1; gap <= maxGap; gap++) {
                // Every cell crossed: open below at the feet' level, room for the body and the arc.
                int gx = n.x() + d[0] * gap;
                int gz = n.z() + d[1] * gap;
                if (!w.fits(gx + 0.5, n.feet(), gz + 0.5, caps.height() + 1)) {
                    break;
                }
                if (w.stand(gx, n.y(), gz).isPresent()) {
                    // Ground here: a walk, not a gap.
                    break;
                }
                int lx = n.x() + d[0] * (gap + 1);
                int lz = n.z() + d[1] * (gap + 1);
                for (int dy = 1; dy >= -2; dy--) {
                    OptionalDouble stand = w.stand(lx, n.y() + dy, lz);
                    if (stand.isEmpty()) {
                        continue;
                    }
                    double feet = stand.getAsDouble();
                    double rise = feet - n.feet();
                    // Gap and landing: the distance from the edge to the landing's near side.
                    double span = gap + (rise > 0 ? 0.6 : 0) - (rise < 0 ? 0.4 * -rise : 0);
                    Gait gait;
                    if (span <= caps.runLeap() - 0.2) {
                        gait = Gait.RUN;
                    } else if (span <= caps.sprintLeap() - 0.2) {
                        gait = Gait.SPRINT;
                    } else {
                        continue;
                    }
                    if (rise > 0 && !w.fits(lx + 0.5, n.feet(), lz + 0.5, caps.height() + rise + 0.5)) {
                        continue;
                    }
                    double speed = gait == Gait.SPRINT ? caps.sprintSpeed() : caps.runSpeed();
                    double cost = (gap + 1) / speed + 0.4;
                    out.add(new Node(lx, n.y() + dy, lz, Mode.GROUND, feet, n.g() + cost,
                            guess(lx, n.y() + dy, lz, goal, caps), n, Kind.LEAP, gait));
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Water
    // ------------------------------------------------------------------

    /** Off the ground into a fluid the body swims in: stepped or dropped into, any height into deep water. */
    private void intoWater(Node n, Movement.Capabilities caps, World w, Goal goal, List<Node> out) {
        int down = (int) Math.floor(caps.safeDrop()) * 3;
        for (int i = 0; i < 4; i++) {
            int[] d = DIRS[i];
            int x = n.x() + d[0];
            int z = n.z() + d[1];
            for (int dy = 0; dy >= -down; dy--) {
                int y = n.y() + dy;
                if (!w.fits(x + 0.5, y, z + 0.5, SWIM_ROOM)) {
                    break;
                }
                if (w.swim(x, y, z)) {
                    double fall = n.feet() - y;
                    // A long fall needs deep water to come down in.
                    if (fall > caps.safeDrop() && !(w.swim(x, y - 1, z) && w.swim(x, y - 2, z))) {
                        break;
                    }
                    double cost = 1 / caps.swimSpeed() + caps.fallSeconds(fall);
                    out.add(new Node(x, y, z, Mode.WATER, y, n.g() + cost, guess(x, y, z, goal, caps), n, Kind.SWIM,
                            Gait.RUN));
                    break;
                }
            }
        }
    }

    private void swims(Node n, Movement.Capabilities caps, World w, Goal goal, List<Node> out) {
        // Through the fluid: across (with diagonals), up and down.
        for (int[] d : DIRS) {
            boolean diagonal = d[0] != 0 && d[1] != 0;
            int x = n.x() + d[0];
            int z = n.z() + d[1];
            if (w.swim(x, n.y(), z) && w.fits(x + 0.5, n.y(), z + 0.5, SWIM_ROOM)) {
                if (diagonal && (!w.fits(n.x() + d[0] + 0.5, n.y(), n.z() + 0.5, SWIM_ROOM)
                        || !w.fits(n.x() + 0.5, n.y(), n.z() + d[1] + 0.5, SWIM_ROOM))) {
                    continue;
                }
                double cost = (diagonal ? Math.sqrt(2) : 1) / caps.swimSpeed();
                out.add(new Node(x, n.y(), z, Mode.WATER, n.y(), n.g() + cost, guess(x, n.y(), z, goal, caps), n,
                        Kind.SWIM, Gait.RUN));
            }
        }
        for (int dy : new int[] {1, -1}) {
            int y = n.y() + dy;
            if (w.swim(n.x(), y, n.z()) && w.fits(n.x() + 0.5, y, n.z() + 0.5, SWIM_ROOM)) {
                out.add(new Node(n.x(), y, n.z(), Mode.WATER, y, n.g() + 1 / 2.5, guess(n.x(), y, n.z(), goal, caps),
                        n, Kind.SWIM, Gait.RUN));
            }
        }
        // Out onto a bank: up to a jump out of the water.
        for (int i = 0; i < 4; i++) {
            int[] d = DIRS[i];
            int x = n.x() + d[0];
            int z = n.z() + d[1];
            for (int dy = 2; dy >= -1; dy--) {
                int y = n.y() + dy;
                OptionalDouble stand = w.stand(x, y, z);
                if (stand.isEmpty() || w.swim(x, y, z)) {
                    continue;
                }
                double feet = stand.getAsDouble();
                if (feet - n.feet() > BANK_EXIT) {
                    continue;
                }
                out.add(new Node(x, y, z, Mode.GROUND, feet, n.g() + 1.0, guess(x, y, z, goal, caps), n, Kind.SWIM,
                        Gait.RUN));
                break;
            }
        }
        // Standing in shallow water at its bottom.
        OptionalDouble here = w.stand(n.x(), n.y(), n.z());
        if (here.isPresent()) {
            out.add(new Node(n.x(), n.y(), n.z(), Mode.GROUND, here.getAsDouble(), n.g() + 0.2,
                    guess(n.x(), n.y(), n.z(), goal, caps), n, Kind.SWIM, Gait.RUN));
        }
    }

    // ------------------------------------------------------------------
    // Climbing
    // ------------------------------------------------------------------

    /** Onto, along and off something climbable: a ladder, a vine, a rope. */
    private void climbs(Node n, Movement.Capabilities caps, World w, Goal goal, List<Node> out) {
        double per = 1 / Math.max(0.5, caps.climbSpeed());
        if (n.mode() == Mode.GROUND) {
            // Onto it: in this cell or the next, at the feet or a block up.
            for (int i = -1; i < 4; i++) {
                int x = n.x() + (i < 0 ? 0 : DIRS[i][0]);
                int z = n.z() + (i < 0 ? 0 : DIRS[i][1]);
                for (int dy = 0; dy <= 1; dy++) {
                    int y = n.y() + dy;
                    if (i < 0 && dy == 0) {
                        continue;
                    }
                    if (w.climb(x, y, z) && w.fits(x + 0.5, y, z + 0.5, caps.height())) {
                        out.add(new Node(x, y, z, Mode.CLIMB, y, n.g() + per + 0.2, guess(x, y, z, goal, caps), n,
                                Kind.CLIMB, Gait.RUN));
                    }
                }
            }
            return;
        }
        // Along it, up and down.
        for (int dy : new int[] {1, -1}) {
            int y = n.y() + dy;
            if (w.climb(n.x(), y, n.z()) && w.fits(n.x() + 0.5, y, n.z() + 0.5, caps.height())) {
                out.add(new Node(n.x(), y, n.z(), Mode.CLIMB, y, n.g() + per, guess(n.x(), y, n.z(), goal, caps), n,
                        Kind.CLIMB, Gait.RUN));
            }
        }
        // Off it: onto ground beside it or at its foot, up to a step above (the body itself gets past
        // the top with an air step more: core's AIR_STEP_HEIGHT, 0.5).
        for (int i = -1; i < 4; i++) {
            int x = n.x() + (i < 0 ? 0 : DIRS[i][0]);
            int z = n.z() + (i < 0 ? 0 : DIRS[i][1]);
            for (int dy = 1; dy >= -1; dy--) {
                int y = n.y() + dy;
                OptionalDouble stand = w.stand(x, y, z);
                if (stand.isEmpty()) {
                    continue;
                }
                double feet = stand.getAsDouble();
                if (feet - n.feet() > caps.stepHeight() + STEP_ROOM) {
                    continue;
                }
                out.add(new Node(x, y, z, Mode.GROUND, feet, n.g() + per + 0.3, guess(x, y, z, goal, caps), n,
                        Kind.CLIMB, Gait.RUN));
                break;
            }
        }
    }

    // ------------------------------------------------------------------
    // Flying
    // ------------------------------------------------------------------

    /**
     * Flight off, the body in the air (it flew before - creative): straight down a cell at a time,
     * flying, until it stands - then on afoot.
     */
    private void descend(Node n, Movement.Capabilities caps, World w, Goal goal, List<Node> out) {
        int x = n.x();
        int y = n.y() - 1;
        int z = n.z();
        if (!w.fits(x + 0.5, y, z + 0.5, caps.height())) {
            return;
        }
        double cost = 1 / Math.max(0.1, caps.flySpeed() > 0 ? caps.flySpeed() : caps.runSpeed());
        OptionalDouble stand = w.stand(x, y, z);
        out.add(stand.isPresent()
                ? new Node(x, y, z, Mode.GROUND, stand.getAsDouble(), n.g() + cost + 0.2, guess(x, y, z, goal, caps), n,
                        Kind.FLY, Gait.RUN)
                : new Node(x, y, z, Mode.AIR, y, n.g() + cost, guess(x, y, z, goal, caps), n, Kind.FLY, Gait.RUN));
    }

    private void flights(Node n, Movement.Capabilities caps, World w, Goal goal, List<Node> out) {
        double speed = caps.flySpeed();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }
                    int x = n.x() + dx;
                    int y = n.y() + dy;
                    int z = n.z() + dz;
                    if (!w.fits(x + 0.5, y, z + 0.5, caps.height())) {
                        continue;
                    }
                    if ((dx != 0 && dz != 0) && (!w.fits(n.x() + dx + 0.5, y, n.z() + 0.5, caps.height())
                            || !w.fits(n.x() + 0.5, y, n.z() + dz + 0.5, caps.height()))) {
                        continue;
                    }
                    double cost = Math.sqrt(dx * dx + dy * dy + dz * dz) / speed;
                    OptionalDouble stand = w.stand(x, y, z);
                    if (stand.isPresent() && dy <= 0) {
                        // Down onto ground: landed.
                        out.add(new Node(x, y, z, Mode.GROUND, stand.getAsDouble(), n.g() + cost + 0.2,
                                guess(x, y, z, goal, caps), n, Kind.FLY, Gait.RUN));
                    } else {
                        out.add(new Node(x, y, z, Mode.AIR, y, n.g() + cost, guess(x, y, z, goal, caps), n, Kind.FLY,
                                Gait.RUN));
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------

    /** The least time left: the straight distance to the goal's edge at the body's fastest. */
    private static double guess(int x, int y, int z, Goal goal, Movement.Capabilities caps) {
        double dx = x - goal.x();
        double dy = y - goal.y();
        double dz = z - goal.z();
        double d = Math.max(0, Math.sqrt(dx * dx + dy * dy + dz * dz) - goal.radius());
        return d / Math.max(caps.sprintSpeed(), caps.flySpeed());
    }

    private static List<Step> steps(Node last) {
        List<Step> out = new ArrayList<>();
        for (Node n = last; n != null && n.parent() != null; n = n.parent()) {
            out.add(new Step(n.kind(), n.x(), n.y(), n.z(), n.feet(), n.gait(), n.door()));
        }
        Collections.reverse(out);
        return out;
    }

    private static long key(int x, int y, int z, Mode mode) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((long) (y & 0x3FF) << 2)
                | mode.ordinal();
    }

    /** What the search asks of the world, each answer kept for the search. */
    private static final class World {
        private final Movement movement;
        private final meridian.core.api.World ground;
        private final Map<Long, OptionalDouble> stands = new HashMap<>();
        private final Map<Long, Movement.Cell> cells = new HashMap<>();
        private final Map<String, Boolean> fits = new HashMap<>();

        World(Movement movement, meridian.core.api.World ground) {
            this.movement = movement;
            this.ground = ground;
        }

        /** A place the search asked of lies beyond the world core knows: the walk may go on there. */
        boolean sawUnknown;

        OptionalDouble stand(int x, int y, int z) {
            return stands.computeIfAbsent(key(x, y, z, Mode.GROUND), k -> {
                if (!ground.known(x, y, z)) {
                    sawUnknown = true;
                }
                return ground.standAt(new BlockPos(x, y, z));
            });
        }

        Movement.Cell cell(int x, int y, int z) {
            return cells.computeIfAbsent(key(x, y, z, Mode.GROUND), k -> movement.cell(new BlockPos(x, y, z)));
        }

        boolean swim(int x, int y, int z) {
            Movement.Cell c = cell(x, y, z);
            return c.swimmable() && !c.hurts();
        }

        boolean climb(int x, int y, int z) {
            return cell(x, y, z).climbable();
        }

        /** Whether the body standing with its feet in cell {@code (x, y, z)} is in something that slows it. */
        boolean slows(int x, int y, int z) {
            return cell(x, y, z).slows() || cell(x, y + 1, z).slows();
        }

        /** The shut door filling a cell (at it, or its upper half over it), or {@code null}. */
        BlockPos closedDoor(int x, int y, int z) {
            Movement.Cell c = cell(x, y, z);
            if (c.closedDoor()) {
                return c.door();
            }
            Movement.Cell up = cell(x, y + 1, z);
            return up.closedDoor() ? up.door() : null;
        }

        boolean fits(double x, double feet, double z, double height) {
            String k = x + "," + feet + "," + z + "," + height;
            return fits.computeIfAbsent(k, kk -> ground.fits(new Vec3(x, feet, z), height));
        }
    }
}
