package dev.belterr.bauth.paper.command;

import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.monitor.Timings;
import dev.belterr.bauth.paper.config.Messages;
import java.util.Locale;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.CommandSender;

/** The text of {@code /bauth monitor}: one line per operation, then the queues. */
final class MonitorReport {

    private final Messages messages;

    MonitorReport(Messages messages) {
        this.messages = messages;
    }

    void send(CommandSender sender, Map<Timings.Metric, Timings.Snapshot> timings, AuthService.Load load) {
        sender.sendMessage(messages.get("command.monitor-header"));
        for (Map.Entry<Timings.Metric, Timings.Snapshot> entry : timings.entrySet()) {
            sender.sendMessage(line(entry.getKey(), entry.getValue()));
        }
        sender.sendMessage(messages.get("command.monitor-load",
                Placeholder.unparsed("database", String.valueOf(load.databaseQueue())),
                Placeholder.unparsed("hashing", String.valueOf(load.hashingQueue())),
                Placeholder.unparsed("refused", String.valueOf(load.hashingRefused()))));
    }

    private Component line(Timings.Metric metric, Timings.Snapshot snapshot) {
        return messages.get("command.monitor-line",
                Placeholder.unparsed("operation", messages.plain("command." + key(metric))),
                Placeholder.unparsed("minute", stats(snapshot.lastMinute())),
                Placeholder.unparsed("total", stats(snapshot.sinceStart())));
    }

    private String stats(Timings.Stats stats) {
        if (stats.count() == 0) {
            return messages.plain("command.monitor-none");
        }
        return messages.plain("command.monitor-stats",
                Placeholder.unparsed("count", String.valueOf(stats.count())),
                Placeholder.unparsed("average", duration(stats.averageNanos())),
                Placeholder.unparsed("max", duration(stats.maxNanos())));
    }

    private static String key(Timings.Metric metric) {
        return switch (metric) {
            case DATABASE_RUN -> "monitor-database";
            case DATABASE_WAIT -> "monitor-database-wait";
            case HASHING_RUN -> "monitor-hashing";
            case HASHING_WAIT -> "monitor-hashing-wait";
            case LOGIN -> "monitor-login";
            case REGISTER -> "monitor-register";
        };
    }

    /** Milliseconds, with one decimal below 10 ms; seconds from 10 s. */
    static String duration(long nanos) {
        double millis = nanos / 1_000_000.0;
        if (millis < 10) {
            return String.format(Locale.ROOT, "%.1f ms", millis);
        }
        if (millis < 10_000) {
            return String.format(Locale.ROOT, "%d ms", Math.round(millis));
        }
        return String.format(Locale.ROOT, "%.1f s", millis / 1000);
    }
}
