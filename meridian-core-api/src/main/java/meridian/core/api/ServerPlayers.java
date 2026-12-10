package meridian.core.api;

import java.util.List;
import java.util.UUID;

/**
 * Who is on the server, as its player list tells the client ({@code AddToServerPlayerList},
 * {@code RemoveFromServerPlayerList}): everyone connected, in any of its worlds - not only those in
 * sight. The player's own entry is in it too.
 *
 * <p>Names are the server's own, also while core's Anonymize setting stars them on the screen.
 */
public interface ServerPlayers {

    /**
     * A player on the server.
     *
     * @param uuid  their account
     * @param name  their name
     * @param self  this session's own player
     */
    record Online(UUID uuid, String name, boolean self) {
    }

    /** What happens to the list; called on the session's thread - be quick. */
    interface Listener {

        /**
         * A player is on the server: one who joined, and - when this session joins - each one there
         * already, the player's own entry among them.
         */
        default void joined(Online player) {
        }

        /** A player left the server. */
        default void left(Online player) {
        }
    }

    /** Everyone on the server now; empty before the server has sent its list. */
    List<Online> online();

    /** Starts listening; closing what comes back stops it. */
    AutoCloseable subscribe(Listener listener);
}
