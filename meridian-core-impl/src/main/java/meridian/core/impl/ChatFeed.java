package meridian.core.impl;

import io.netty.channel.ChannelHandlerContext;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import meridian.api.packet.Packet;
import meridian.api.packet.PacketHandler;
import meridian.api.session.ProxySession;
import meridian.core.api.Chat;
import meridian.protocol.BoolParamValue;
import meridian.protocol.DoubleParamValue;
import meridian.protocol.FormattedMessage;
import meridian.protocol.IntParamValue;
import meridian.protocol.LongParamValue;
import meridian.protocol.ParamValue;
import meridian.protocol.StringParamValue;
import meridian.protocol.packets.interface_.ServerMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The server's chat lines, to whoever listens ({@link Chat#listen}) - read at EARLY, as the server
 * sent them, before core's Anonymize stars the names. Core's own lines go to the client, not past
 * here.
 */
final class ChatFeed {
    private static final Logger log = LoggerFactory.getLogger("meridian-core");
    /** The server's line for a player's chat ({@code PlayerChatEvent.DEFAULT_FORMATTER}): {username}: {message}. */
    static final String PLAYER_LINE = "server.chat.playerMessage";

    private final List<Consumer<Chat.Line>> listeners = new CopyOnWriteArrayList<>();

    AutoCloseable listen(Consumer<Chat.Line> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    PacketHandler handler() {
        return new PacketHandler() {
            @Override
            public Action handleS2C(ChannelHandlerContext ctx, Packet packet, ProxySession session) {
                if (packet instanceof ServerMessage m && m.message != null && !listeners.isEmpty()) {
                    Chat.Line line = line(m.message);
                    for (Consumer<Chat.Line> l : listeners) {
                        try {
                            l.accept(line);
                        } catch (RuntimeException e) {
                            log.warn("meridian-core: a chat listener failed", e);
                        }
                    }
                }
                return Action.FORWARD;
            }
        };
    }

    /** A message as a line: who said it, what, and the whole of it as text. */
    static Chat.Line line(FormattedMessage m) {
        if (PLAYER_LINE.equals(m.messageId)) {
            String from = param(m, "username");
            String said = param(m, "message");
            return new Chat.Line((from == null ? "" : from) + ": " + (said == null ? "" : said), from,
                    said == null ? "" : said);
        }
        String text = text(m);
        return new Chat.Line(text, null, text);
    }

    /** The message as text: its own text, or its key and what fills it in, then its children. */
    static String text(FormattedMessage m) {
        StringBuilder out = new StringBuilder();
        append(m, out, 0);
        return out.toString().strip();
    }

    private static void append(FormattedMessage m, StringBuilder out, int depth) {
        if (m == null || depth > 16) {
            return;
        }
        if (m.rawText != null) {
            out.append(m.rawText);
        } else if (m.messageId != null) {
            out.append(m.messageId);
            if (m.params != null) {
                for (Map.Entry<String, ParamValue> p : m.params.entrySet()) {
                    out.append(' ').append(value(p.getValue()));
                }
            }
            if (m.messageParams != null) {
                for (FormattedMessage p : m.messageParams.values()) {
                    out.append(' ');
                    append(p, out, depth + 1);
                }
            }
        }
        if (m.children != null) {
            for (FormattedMessage c : m.children) {
                append(c, out, depth + 1);
            }
        }
    }

    private static String param(FormattedMessage m, String key) {
        if (m.params != null && m.params.get(key) != null) {
            return value(m.params.get(key));
        }
        if (m.messageParams != null && m.messageParams.get(key) != null) {
            return text(m.messageParams.get(key));
        }
        return null;
    }

    private static String value(ParamValue v) {
        if (v instanceof StringParamValue s) {
            return s.value == null ? "" : s.value;
        }
        if (v instanceof IntParamValue i) {
            return Integer.toString(i.value);
        }
        if (v instanceof LongParamValue l) {
            return Long.toString(l.value);
        }
        if (v instanceof DoubleParamValue d) {
            return Double.toString(d.value);
        }
        if (v instanceof BoolParamValue b) {
            return Boolean.toString(b.value);
        }
        return String.valueOf(v);
    }
}
