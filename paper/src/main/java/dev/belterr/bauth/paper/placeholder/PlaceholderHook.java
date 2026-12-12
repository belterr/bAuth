package dev.belterr.bauth.paper.placeholder;

import java.util.Date;
import java.util.List;
import me.clip.placeholderapi.PlaceholderAPIPlugin;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;

/** bAuth's PlaceholderAPI expansion. Must only be loaded when PlaceholderAPI is installed. */
public final class PlaceholderHook {

    private PlaceholderHook() {
    }

    /** @return what unregisters the expansion, or null if PlaceholderAPI refused it */
    public static Runnable register(String version, AccountPlaceholders placeholders) {
        Expansion expansion = new Expansion(version, placeholders);
        return expansion.register() ? expansion::unregister : null;
    }

    private static final class Expansion extends PlaceholderExpansion {

        private final String version;
        private final AccountPlaceholders placeholders;

        Expansion(String version, AccountPlaceholders placeholders) {
            this.version = version;
            this.placeholders = placeholders;
        }

        @Override
        public @NotNull String getIdentifier() {
            return "bauth";
        }

        @Override
        public @NotNull String getAuthor() {
            return "bAuth";
        }

        @Override
        public @NotNull String getVersion() {
            return version;
        }

        /** Registered by bAuth itself, so it stays after {@code /papi reload}. */
        @Override
        public boolean persist() {
            return true;
        }

        @Override
        public @NotNull List<String> getPlaceholders() {
            return AccountPlaceholders.NAMES.stream().map(name -> "%bauth_" + name + "%").toList();
        }

        @Override
        public String onRequest(OfflinePlayer player, @NotNull String params) {
            AccountPlaceholders.Format format = new AccountPlaceholders.Format(
                    PlaceholderAPIPlugin.booleanTrue(), PlaceholderAPIPlugin.booleanFalse(),
                    instant -> PlaceholderAPIPlugin.getDateFormat().format(Date.from(instant)));
            return placeholders.value(player == null ? null : player.getUniqueId(), params, format);
        }
    }
}
