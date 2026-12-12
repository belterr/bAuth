package dev.belterr.bauth.paper.command;

import java.util.Locale;
import java.util.Set;

/** Command names as a player types them. */
public final class CommandNames {

    /** Commands classic mode lets players without a session use, with their aliases. */
    public static final Set<String> BEFORE_LOGIN = Set.of("login", "l", "register", "reg", "code", "recover");

    /**
     * The only commands a player who must link an email or Discord account can use: {@code /account},
     * and in classic mode {@code /password}, which confirms its password.
     */
    public static final Set<String> WHILE_LINKING = Set.of("account", "password");

    /**
     * bAuth commands that can carry a password, a code, an email address or a Discord account
     * as an argument. Their lines never reach the log.
     */
    public static final Set<String> HIDDEN_FROM_LOG = Set.of(
            "login", "l", "register", "reg", "code", "recover", "2fa", "account",
            "changepassword", "changepass", "password");

    private CommandNames() {
    }

    /**
     * Root of a command line, lowercase, without slash or namespace:
     * {@code "/bAuth:Login secret"} gives {@code "login"}.
     */
    public static String root(String line) {
        String text = line.strip();
        if (text.startsWith("/")) {
            text = text.substring(1);
        }
        int space = text.indexOf(' ');
        String root = space < 0 ? text : text.substring(0, space);
        int colon = root.indexOf(':');
        if (colon >= 0) {
            root = root.substring(colon + 1);
        }
        return root.toLowerCase(Locale.ROOT);
    }
}
