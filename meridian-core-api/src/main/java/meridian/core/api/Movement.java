package meridian.core.api;

import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;

/**
 * The player's body, moved the way the client moves it - for a session core plays the client of
 * (headless), and for a game's player while core holds the body ({@link #take}): the game moves
 * its own player otherwise.
 *
 * <p>The body is simulated as the client simulates it, a tick at a time at 60 Hz, all the time:
 * keys and the look in, gravity, the ground's friction, pushes from the server (knockback, launch
 * pads) and the blocks out. What it does is reported to the server each tick, as the client reports
 * it, so the server sees a player walking, jumping, swimming, climbing and falling - and a fall far
 * enough hurts, as it would.
 *
 * <p>Three ways to drive it. {@link #move} plays one move toward a point - a walk, a jump, a pull-up
 * onto a ledge, a drop, a running jump over a gap, a swim, a climb, a flight - steering every tick
 * until it is there or cannot get there. {@link #hold} holds keys, for a module that steers by
 * itself. With neither, the body stands, and still falls, slides and is pushed.
 *
 * <p>What the ground allows - where the player can stand, whether its body fits, what a cell is to
 * it - is read off the blocks as the server sent them, each block's own collision boxes included.
 * {@link #predict} plays a move on a copy of the body without moving it. Finding a way through the
 * world is not this service's: a module plans the path and plays it move by move.
 */
public interface Movement {

    /**
     * Whether core can move this session's player: a headless one in a world, or a game's, whose
     * body it then takes from the game ({@link #take}) - once the server has sent the movement
     * settings.
     */
    boolean available();

    /**
     * Whether core moves the player's body now: a headless one's all the time, a game's while core
     * holds it ({@link #take}). Moves, held keys and turns of the head play only then.
     */
    default boolean driving() {
        return available();
    }

    /**
     * Takes the player's body from the game, to move it as a headless one is moved - for a module
     * that takes the player somewhere itself. While core holds it, what the game reports of its
     * movement does not reach the server, the body's reports do, and the game is shown where the
     * body is every tick, looking where it looks: the player's mouse and keys do not steer.
     *
     * <p>The game gets the body back where it is on {@link Wheel#release}, and by itself the moment
     * the player presses a key that moves them, the server teleports them, they die or they go to
     * another world; the move under way then ends {@code INTERRUPTED}. Each taker gets a hold of
     * its own, to give back for itself: the body goes back to the game when the last hold is given
     * back, so one module done with it does not take it from another still at work. A headless
     * session's body is core's anyway - its wheel is held until the session ends, and releasing
     * it does nothing.
     *
     * @return the wheel; empty when the body cannot be taken - the game has not said where it is,
     *         the server has not sent the movement settings, the player rides a mount - or core is
     *         too old to take it
     */
    default java.util.Optional<Wheel> take() {
        return java.util.Optional.empty();
    }

    /**
     * Takes the player's body as {@link #take} does, first: an urgent hold, for what cannot wait - a
     * fight that comes to a player at work. While an urgent hold is held, core holds back what it was
     * doing for the other holds, without ending it: the move under way stops, a trip of the
     * {@link Navigator}'s waits where the body is, the {@link Worker}'s job waits between its swings
     * and its steps (a job of the worker's begun meanwhile waits too). What else is started while it
     * is held - by the urgent taker - runs. Once the last
     * urgent hold is given back, what waited goes on from wherever the body is then (a trip finds
     * its way again). The holds that waited are never given back for it, so the body does not go to
     * the game in between.
     *
     * <p>The game taking the body back (a key, a teleport, a death, a world) ends the urgent hold as
     * it ends every other. A core too old to know urgent holds takes an ordinary one.
     *
     * @return the urgent hold; empty when the body cannot be taken
     */
    default java.util.Optional<Wheel> takeFirst() {
        return take();
    }

    /**
     * How many holds on the body ({@link #take}) are held now - a trip of the {@link Navigator}'s,
     * the {@link Worker}'s job, a module's own job (a miner's, a builder's) - a headless session's as
     * well as a game's. Not counted: urgent holds ({@link #takeFirst}), and the holds taken while one
     * is held, which are the urgent taker's own work (its trips run, as {@link #takeFirst} says), not
     * the work it holds back.
     *
     * <p>So a module that holds nothing itself tells by it whether another's job has the body - a job
     * to guard - or the player plays by hand; and while it holds an urgent hold, whether the job it
     * holds back is still there to give the body back to.
     *
     * @return the count; {@code -1} where core is too old to tell
     */
    default int holds() {
        return -1;
    }

    /** One taker's hold on the player's body ({@link #take}). */
    interface Wheel {

        /** Whether this hold still holds the body. */
        boolean held();

        /**
         * Gives this hold back; the game gets the body back, where it is now, once no hold is left.
         * Nothing once this hold is gone.
         */
        void release();

        /**
         * Completes once this hold is gone, with why: given back by its taker, or the body taken
         * by the game - a key, a teleport, a death, a world.
         */
        CompletableFuture<Release> released();
    }

    /** Why the game got the player's body back. */
    enum Release {
        /** A module gave it back ({@link Wheel#release}). */
        GIVEN_BACK,
        /** The player pressed a key that moves them. */
        PLAYER,
        /** The server teleported the player. */
        TELEPORT,
        /** The player died. */
        DEATH,
        /** The player went to another world. */
        WORLD,
        /** The session ended. */
        GONE
    }

    /** The body and what it can do, from the server's movement settings. */
    Capabilities capabilities();

    /**
     * Whether the player has flight switched on - the Fly of meridian-client-control, which switches it
     * through core ({@code ClientSpoof.setFlight}). A trip flies only with it on and the server letting
     * the body fly ({@link Capabilities#canFly}): in creative with it off, the body walks, and one in the
     * air comes straight down first. A core too old to tell: flight as the server allows it.
     */
    default boolean flightOn() {
        return true;
    }

    /**
     * Where the player's feet are when it stands in cell {@code cell} - on the floor in it or
     * under it, with room for the whole body above - or empty when it cannot stand there: no
     * floor, no room, a fluid at the head, or a part of the world core has not been sent.
     *
     * @deprecated the ground is the same for every player, not only one core moves: use
     *             {@link World#standAt}, which answers the same
     */
    @Deprecated
    OptionalDouble standAt(BlockPos cell);

    /**
     * Whether the player's body, feet at {@code feet} and {@code height} tall, hits no block.
     *
     * @deprecated use {@link World#fits}, which answers the same for every player
     */
    @Deprecated
    boolean fits(Vec3 feet, double height);

    /**
     * Whether core knows the blocks of {@code cell} (its part of the world was sent).
     *
     * @deprecated use {@link World#known}, which answers the same for every player
     */
    @Deprecated
    boolean known(BlockPos cell);

    /** What a cell is to the body: a wall, something to climb, a fluid. */
    Cell cell(BlockPos cell);

    /** Where the player's feet are now. */
    Vec3 position();

    /** Whether the player stands on the ground (not mid-jump or falling). */
    boolean onGround();

    /** The whole body now. */
    State state();

    /**
     * Plays one move from where the player is. Moves queue: each starts where the one before
     * ended. The future completes when the move is over, or straight away when it cannot start.
     */
    CompletableFuture<MoveResult> move(Move move);

    /** Ends the move under way and drops the queued ones ({@code INTERRUPTED}); the keys let go. */
    void stop();

    /**
     * Holds these keys from the next tick until the next call, once the moves under way are over;
     * {@code null} lets go.
     */
    void hold(Controls controls);

    /**
     * Turns the head to {@code look}, the body with it, the way a player turns to aim - and keeps
     * it there while nothing steers. The body reports the turn to the server on its next tick, as
     * the client reports a turn of the camera, so whatever the server aims by the look (a tool's
     * area, the block a command acts on) aims there. A move under way or queued, or held keys,
     * steer the look themselves: then the head is not turned.
     *
     * <p>A forge lands without it - the server checks only that a block is within reach - but a
     * player that hits a block looks at it.
     *
     * <p>A core too old to turn the head answers {@code false}.
     *
     * @return {@code true} once the tick that turned the head has gone out to the server (which
     *         takes it on its own next tick); {@code false} when a move or held keys steer, or core
     *         does not move this player
     */
    default CompletableFuture<Boolean> look(Look look) {
        return CompletableFuture.completedFuture(false);
    }

    /**
     * Turns the head to a look as {@link #look(Look)} does, a tick at a time the way a player turns
     * with a mouse - fast, then slowing - and done once it is within {@code within} radians of it:
     * a head need not end on the very middle of what it looks at.
     *
     * @return as {@link #look(Look)}: {@code true} once the head got there and that tick went out
     */
    default CompletableFuture<Boolean> look(Look look, double within) {
        return look(look);
    }

    /**
     * Turns the head to look at {@code point} from the eyes - {@link Capabilities#eyeHeight} over
     * the feet - as {@link #look} does. A point straight over or under the eyes keeps the yaw.
     *
     * @return as {@link #look}; {@code false} as well when the point is where the eyes are
     */
    default CompletableFuture<Boolean> face(Vec3 point) {
        return face(point, FACE_WITHIN);
    }

    /** How near a look at a point is near enough: half a degree. */
    double FACE_WITHIN = Math.toRadians(0.5);

    /**
     * Turns the head to look at {@code point} as {@link #face(Vec3)} does, done once the look is
     * within {@code within} radians of it.
     */
    default CompletableFuture<Boolean> face(Vec3 point, double within) {
        Vec3 feet = position();
        if (point == null || feet == null || !driving()) {
            return CompletableFuture.completedFuture(false);
        }
        double dx = point.x() - feet.x();
        double dy = point.y() - (feet.y() + capabilities().eyeHeight());
        double dz = point.z() - feet.z();
        if (dx * dx + dy * dy + dz * dz < 1e-12) {
            return CompletableFuture.completedFuture(false);
        }
        Look l = Look.along(dx, dy, dz);
        if (Math.abs(dx) < 1e-6 && Math.abs(dz) < 1e-6) {
            l = new Look(state().yaw(), l.pitch());
        }
        return look(l, within);
    }

    /**
     * Turns the head toward the middle of a block - where a hit, a use or a dig on it aims - as
     * {@link #look} does, done once the look is on the block: within the angle of a little less
     * than half a block from the eyes, so it stops short of the very middle.
     */
    default CompletableFuture<Boolean> face(BlockPos block) {
        if (block == null) {
            return CompletableFuture.completedFuture(false);
        }
        Vec3 middle = new Vec3(block.x() + 0.5, block.y() + 0.5, block.z() + 0.5);
        Vec3 feet = position();
        if (feet == null) {
            return face(middle);
        }
        double dx = middle.x() - feet.x();
        double dy = middle.y() - (feet.y() + capabilities().eyeHeight());
        double dz = middle.z() - feet.z();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        return face(middle, dist < 0.5 ? FACE_WITHIN : Math.max(FACE_WITHIN, Math.atan(FACE_BLOCK / dist)));
    }

    /** How far from a block's middle a look at the block may end: a little less than half a block. */
    double FACE_BLOCK = 0.35;

    /** Plays a move on a copy of the body as it is now, without moving it. */
    Prediction predict(Move move);

    /**
     * Plays moves one after another on a copy of the body, each through its point into the next as
     * {@link #move} would, until one does not arrive.
     */
    Prediction predict(java.util.List<Move> moves);

    /**
     * The keys and the look of one tick.
     *
     * @param forward forward (1) or back (-1), and anything between
     * @param strafe  right (1) or left (-1)
     * @param yaw     where the body faces, radians; 0 faces -z, a quarter turn faces -x
     * @param pitch   the look up or down, radians
     * @param jump    the jump key held (swims up, flies up)
     * @param crouch  crouch held (slides at a sprint, swims and flies down, lets go of a ledge)
     * @param sprint  sprint held
     * @param walk    walking, not running
     * @param fly     wants to fly, where flying is allowed
     */
    record Controls(double forward, double strafe, float yaw, float pitch, boolean jump, boolean crouch,
                    boolean sprint, boolean walk, boolean fly) {

        public static Controls idle(float yaw, float pitch) {
            return new Controls(0, 0, yaw, pitch, false, false, false, false, false);
        }
    }

    /**
     * The body in one tick: where, how fast, and what it is doing - the movement states it reports.
     */
    record State(Vec3 position, Vec3 velocity, float yaw, float pitch, boolean onGround, boolean inFluid,
                 boolean swimming, boolean climbing, boolean flying, boolean crouching, boolean sprinting,
                 boolean sliding, boolean rolling, boolean mantling, boolean hanging) {}

    /**
     * What a cell is to the body.
     *
     * @param solid     its block stops the body (some of the cell may still be free: a slab)
     * @param climbable a ladder, a vine, a rope - held on to and climbed
     * @param fluid     the fluid in it, {@code null} for none
     * @param swimmable a fluid the body swims in
     * @param hurts     lava, fire and their kin, and blocks that hurt a body touching them - a
     *                  cactus, a campfire, a lit brazier - by what the server runs on a touch
     * @param door      a door in it, and whether it is open; {@code door} is the cell holding the
     *                  door's block (its lower half), to use it
     * @param slows     a block the body goes through slowly - a web: passable, at a cost
     */
    /**
     * The boxes of what stops the body in a cell, in world coordinates: a full block's is the cell, a
     * slab's its lower half, a rubble's a quarter of a block high in the cell's middle. Empty where
     * nothing in the cell stops the body - or core does not tell.
     */
    default java.util.List<Box> solidBoxes(BlockPos cell) {
        return java.util.List.of();
    }

    record Cell(boolean solid, boolean climbable, String fluid, boolean swimmable, boolean hurts, Door doorState,
                BlockPos door, boolean slows) {

        /** A cell that slows nothing - as a core before {@code slows} told it. */
        public Cell(boolean solid, boolean climbable, String fluid, boolean swimmable, boolean hurts, Door doorState,
                    BlockPos door) {
            this(solid, climbable, fluid, swimmable, hurts, doorState, door, false);
        }

        /** Whether the cell holds a door that is shut. */
        public boolean closedDoor() {
            return doorState == Door.CLOSED;
        }
    }

    /** A door's state, for a cell. */
    enum Door { NONE, CLOSED, OPEN }

    /**
     * The body and its reach.
     *
     * @param width        the body's width and depth
     * @param height       its height
     * @param eyeHeight    the eyes above the feet
     * @param stepHeight   the most it walks up without jumping
     * @param jumpHeight   the most it jumps up onto
     * @param mantleHeight the highest ledge it pulls itself up onto ({@code 0} where the server has
     *                     pulling up switched off)
     * @param safeDrop     the furthest it drops without being hurt
     * @param walkSpeed    blocks a second, walking
     * @param runSpeed     running
     * @param sprintSpeed  sprinting
     * @param runLeap      the widest gap a running jump clears, level
     * @param sprintLeap   a sprinting jump's
     * @param swimSpeed    blocks a second, swimming
     * @param climbSpeed   climbing up
     * @param flySpeed     flying, where it is allowed; {@code 0} where not
     * @param gravity      how fast a fall gathers speed, blocks a second each second - the server's
     *                     ({@code PhysicsConstants.GRAVITY_ACCELERATION}); the air holds a fall back
     *                     only near its terminal speed, far beyond any fall a path takes
     */
    record Capabilities(double width, double height, double eyeHeight, double stepHeight, double jumpHeight,
                        double mantleHeight, double safeDrop, double walkSpeed, double runSpeed, double sprintSpeed,
                        double runLeap, double sprintLeap, double swimSpeed, double climbSpeed, double flySpeed,
                        double gravity) {

        /**
         * The capabilities without the gravity, which is then the server's 32.
         *
         * @deprecated core gives the gravity: use the canonical constructor
         */
        @Deprecated
        public Capabilities(double width, double height, double eyeHeight, double stepHeight, double jumpHeight,
                            double mantleHeight, double safeDrop, double walkSpeed, double runSpeed,
                            double sprintSpeed, double runLeap, double sprintLeap, double swimSpeed,
                            double climbSpeed, double flySpeed) {
            this(width, height, eyeHeight, stepHeight, jumpHeight, mantleHeight, safeDrop, walkSpeed, runSpeed,
                    sprintSpeed, runLeap, sprintLeap, swimSpeed, climbSpeed, flySpeed, 32);
        }

        /**
         * How long a fall of {@code height} blocks takes, seconds, from standing still:
         * {@code √(2·height / gravity)} - what the body's own fall gives to the hundredth of a
         * second over any drop it survives.
         */
        public double fallSeconds(double height) {
            return height <= 0 || gravity <= 0 ? 0 : Math.sqrt(2 * height / gravity);
        }

        public double speed(Gait gait) {
            return switch (gait) {
                case WALK -> walkSpeed;
                case RUN -> runSpeed;
                case SPRINT -> sprintSpeed;
            };
        }

        public double leap(Gait gait) {
            return gait == Gait.SPRINT ? sprintLeap : gait == Gait.RUN ? runLeap : 0;
        }

        public boolean canFly() {
            return flySpeed > 0;
        }
    }

    /** How fast the player goes. */
    enum Gait { WALK, RUN, SPRINT }

    /** The kinds of move. */
    enum Kind {
        /** Along the ground to a point no higher than a step (or a block the body hops up by itself). */
        WALK,
        /** A jump up onto a point. */
        JUMP,
        /** A jump to a ledge, then pulling up onto it. */
        MANTLE,
        /** Walking off an edge and falling to a point below. */
        DROP,
        /** A running jump over a gap, onto a point across it. */
        LEAP,
        /** Through a fluid, to a point in it or on its bank. */
        SWIM,
        /** Up or down something climbable, to a point on it or off its top. */
        CLIMB,
        /** Flying to a point, where flying is allowed. */
        FLY
    }

    /** One move: of {@code kind}, to feet at {@code to}, at {@code gait}. */
    record Move(Kind kind, Vec3 to, Gait gait) {
        public static Move walk(Vec3 to) {
            return new Move(Kind.WALK, to, Gait.RUN);
        }
    }

    /** How a move went, and where the feet ended up. */
    record MoveResult(Status status, Vec3 at) {
        public enum Status {
            /** It played out: the feet are at the target. */
            ARRIVED,
            /** It could not get there: the way, or the target, is not free, or it fell short. */
            BLOCKED,
            /** It was cut short: stopped, or the server moved the player. */
            INTERRUPTED,
            /** Core does not move this session's player. */
            NOT_AVAILABLE
        }

        public boolean arrived() {
            return status == Status.ARRIVED;
        }
    }

    /**
     * Moves played on a copy of the body.
     *
     * @param result  how the last one played would go
     * @param seconds how long they would take
     * @param hurt    whether the body would land hard enough to be hurt
     * @param arrived how many of the moves would arrive before one does not
     */
    record Prediction(MoveResult result, double seconds, boolean hurt, int arrived) {}
}
