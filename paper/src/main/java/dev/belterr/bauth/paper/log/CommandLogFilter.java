package dev.belterr.bauth.paper.log;

import dev.belterr.bauth.paper.command.CommandNames;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.filter.AbstractFilter;
import org.apache.logging.log4j.message.Message;
import org.apache.logging.log4j.message.ParameterizedMessage;

/**
 * Removes from the server log the {@code "<player> issued server command: /login ..."} lines
 * that contain a password.
 *
 * <p>Hides bAuth's password commands and also any command from a player without a session:
 * if they mistype the command ({@code /logn secret}) the password would be in the line too.
 */
public final class CommandLogFilter extends AbstractFilter {

    private static final Pattern COMMAND_LINE =
            Pattern.compile("^(\\S+) issued server command: (.*)$", Pattern.DOTALL);

    private final Predicate<String> unauthenticated;

    /** @param unauthenticated tells whether the player with that name has no session */
    public CommandLogFilter(Predicate<String> unauthenticated) {
        super(Filter.Result.NEUTRAL, Filter.Result.NEUTRAL);
        this.unauthenticated = unauthenticated;
    }

    /** Installs the filter in the server's log4j configuration. */
    public void install() {
        Configuration config = context().getConfiguration();
        config.addFilter(this);
        config.getRootLogger().addFilter(this);
        context().updateLoggers();
    }

    public void uninstall() {
        Configuration config = context().getConfiguration();
        config.removeFilter(this);
        config.getRootLogger().removeFilter(this);
        context().updateLoggers();
    }

    private static LoggerContext context() {
        return (LoggerContext) LogManager.getContext(false);
    }

    boolean hides(String text) {
        if (text == null) {
            return false;
        }
        Matcher matcher = COMMAND_LINE.matcher(text);
        if (!matcher.matches()) {
            return false;
        }
        return CommandNames.HIDDEN_FROM_LOG.contains(CommandNames.root(matcher.group(2)))
                || unauthenticated.test(matcher.group(1));
    }

    private Filter.Result decide(String text) {
        return hides(text) ? Filter.Result.DENY : Filter.Result.NEUTRAL;
    }

    @Override
    public Filter.Result filter(LogEvent event) {
        Message message = event.getMessage();
        return message == null ? Filter.Result.NEUTRAL : decide(message.getFormattedMessage());
    }

    @Override
    public Filter.Result filter(Logger logger, Level level, Marker marker, Message msg, Throwable t) {
        return msg == null ? Filter.Result.NEUTRAL : decide(msg.getFormattedMessage());
    }

    @Override
    public Filter.Result filter(Logger logger, Level level, Marker marker, Object msg, Throwable t) {
        return msg == null ? Filter.Result.NEUTRAL : decide(msg.toString());
    }

    @Override
    public Filter.Result filter(Logger logger, Level level, Marker marker, String msg, Object... params) {
        if (msg == null) {
            return Filter.Result.NEUTRAL;
        }
        return decide(params == null || params.length == 0 ? msg : ParameterizedMessage.format(msg, params));
    }
}
