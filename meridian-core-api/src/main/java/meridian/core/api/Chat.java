package meridian.core.api;

/**
 * Says something to the player, in their chat.
 *
 * <p>For telling them what happened — a request the server turned down, a thing that was done
 * on their behalf. The message is local: it goes to this client only, and nobody else on the
 * server sees it.
 *
 * <pre>{@code
 * Chat chat = ctx.services().require(Chat.class);
 * chat.send("[Markers] Server refused that marker - kept it local instead.");
 * }</pre>
 */
public interface Chat {

    /** Sends a line in the colour the game uses for its own notices. */
    void send(String text);

    /**
     * Sends a line in a colour of your choosing.
     *
     * @param colourHex CSS-style {@code #rrggbb}
     */
    void send(String text, String colourHex);

    /**
     * A line the server put in the player's chat.
     *
     * @param text what it says, as the game shows it ({@code Steve: hello} for a player's line); a
     *             line the game translates is given by its key and what fills it in
     * @param from the player who said it, for a player's line; {@code null} for the server's own
     * @param said what the player said, without their name; the whole text for the server's own
     */
    record Line(String text, String from, String said) {
    }

    /**
     * Listens to the chat: every line the server sends the player - other players', the server's -
     * as the server sent it (core's Anonymize does not star the names here). Not the lines core
     * itself shows ({@link #send}). Called on the session's thread - be quick.
     *
     * @return closing it stops the listening; a core too old to listen never calls
     */
    default AutoCloseable listen(java.util.function.Consumer<Line> listener) {
        return () -> { };
    }
}
