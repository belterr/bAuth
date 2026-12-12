package dev.belterr.bauth.paper.config;

import dev.belterr.bauth.core.auth.AuthSettings;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.bukkit.configuration.file.FileConfiguration;

/**
 * Settings read from {@code config.yml}.
 *
 * @param language message language code, as written in the configuration
 * @param mode how players authenticate
 * @param loginTimeout time to register or log in
 * @param maxAttempts wrong passwords allowed per connection
 * @param sessionDuration time to rejoin without a password from the same IP; zero disables it
 * @param titles whether classic mode shows a title and an action bar countdown until login
 * @param limbo whether classic mode empties the inventory of players without a session until they log in
 * @param limboTeleport whether players in limbo are sent to the spawn and brought back after logging in
 * @param hidePlayers whether classic-mode players without a session and everyone else do not see each other
 * @param hideStats whether classic-mode players without a session are shown full health and hunger and no
 *     experience instead of their own
 * @param sounds the sounds of the classic-mode login
 * @param allowedCommands commands allowed without a session in classic mode, lowercase and without slash
 * @param storage where the accounts are stored
 * @param premium whether accounts can turn on premium login (verified with Mojang, no password)
 * @param bedrockAutoLogin whether Bedrock players confirmed by Floodgate join without a password
 * @param twoFactor whether players can turn on a second factor with {@code /2fa}
 * @param twoFactorIssuer name authenticator apps show for this server
 * @param email how to send emails, or {@code null} if email is off
 * @param maxAccountsPerEmail how many accounts can link the same email
 * @param discord how to reach Discord, or {@code null} if Discord is off
 * @param maxAccountsPerDiscord how many accounts can link the same Discord account
 * @param linkRequired what every account must have linked before playing
 * @param linkTimeLimit time a player who must link has to do it
 * @param network whether this server is a backend of a Velocity network with the bAuth proxy
 *     plugin, which lets players logged in on another server of the network in without asking again
 * @param domainNames names by join address ({@code premium.by-address}), or {@code null} if off
 * @param protectNames whether names without an account that belong to a premium Minecraft account
 *     can only be taken by that account ({@code premium.protect-names})
 * @param uuidType the UUID of accounts created as premium ({@code premium.uuid-type})
 * @param redis how to reach Redis to tell the other servers of the network about account changes,
 *     or {@code null} if that is off
 */
public record PluginSettings(
        AuthSettings auth,
        String language,
        AuthMode mode,
        Duration loginTimeout,
        int maxAttempts,
        Duration sessionDuration,
        boolean titles,
        boolean limbo,
        boolean limboTeleport,
        boolean hidePlayers,
        boolean hideStats,
        dev.belterr.bauth.paper.classic.LimboView.Sounds sounds,
        Set<String> allowedCommands,
        StorageSettings storage,
        boolean premium,
        boolean bedrockAutoLogin,
        boolean twoFactor,
        String twoFactorIssuer,
        dev.belterr.bauth.paper.link.EmailSender.Settings email,
        int maxAccountsPerEmail,
        dev.belterr.bauth.paper.link.DiscordClient.Settings discord,
        int maxAccountsPerDiscord,
        dev.belterr.bauth.paper.link.LinkRequirement.Required linkRequired,
        Duration linkTimeLimit,
        boolean network,
        dev.belterr.bauth.core.network.RedisLink.Settings redis,
        dev.belterr.bauth.core.auth.DomainNames domainNames,
        boolean protectNames,
        dev.belterr.bauth.core.premium.UuidType uuidType) {

    /**
     * @throws IllegalArgumentException if any value is invalid
     * @throws java.util.regex.PatternSyntaxException if {@code name-pattern} does not compile
     */
    public static PluginSettings load(FileConfiguration config) {
        AuthSettings auth = new AuthSettings(
                config.getInt("password.min-length", 8),
                config.getInt("password.max-length", 64),
                Pattern.compile(config.getString("name-pattern", "^[a-zA-Z0-9_]{3,16}$")),
                config.getInt("security.attempts-per-minute", 10),
                config.getInt("security.max-accounts-per-ip", 3),
                Set.copyOf(config.getStringList("security.ip-limit-exempt").stream().map(String::strip).toList()),
                twoFactorAlways(config.getString("two-factor.ask", "new-ip")),
                config.getInt("security.codes-per-ip", 5));
        int timeout = config.getInt("login.timeout-seconds", 45);
        int attempts = config.getInt("login.max-attempts", 3);
        if (timeout < 5 || attempts < 1) {
            throw new IllegalArgumentException(
                    "login.timeout-seconds must be at least 5 and login.max-attempts at least 1");
        }
        String modeName = config.getString("mode", "dialog");
        AuthMode mode = switch (modeName.toLowerCase(Locale.ROOT)) {
            case "dialog" -> AuthMode.DIALOG;
            case "classic" -> AuthMode.CLASSIC;
            default -> throw new IllegalArgumentException(
                    "mode must be dialog or classic, not '" + modeName + "'");
        };
        double sessionMinutes = config.getDouble("session.minutes", 10);
        if (sessionMinutes < 0) {
            throw new IllegalArgumentException("session.minutes cannot be negative");
        }
        Duration sessionDuration = Duration.ofMillis(Math.round(sessionMinutes * 60_000));
        List<String> allowed = config.getStringList("classic.allowed-commands");
        Set<String> allowedCommands = allowed.stream()
                .map(command -> command.strip().replaceFirst("^/", "").toLowerCase(Locale.ROOT))
                .filter(command -> !command.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        return new PluginSettings(auth, config.getString("language", "en"), mode, Duration.ofSeconds(timeout), attempts, sessionDuration,
                config.getBoolean("classic.titles", true),
                config.getBoolean("classic.limbo.enabled", true),
                config.getBoolean("classic.limbo.teleport-to-spawn", true),
                config.getBoolean("classic.limbo.hide-players", true),
                config.getBoolean("classic.limbo.hide-stats", true),
                sounds(config),
                allowedCommands,
                StorageSettings.load(config.getConfigurationSection("storage")),
                config.getBoolean("premium.enabled", true),
                config.getBoolean("bedrock.auto-login", true),
                config.getBoolean("two-factor.enabled", true),
                config.getString("two-factor.issuer", "Minecraft"),
                email(config),
                Math.max(1, config.getInt("email.max-accounts", 1)),
                discord(config),
                Math.max(1, config.getInt("discord.max-accounts", 1)),
                linkRequired(config),
                Duration.ofMinutes(Math.max(1, config.getInt("link.time-limit-minutes", 10))),
                config.getBoolean("network.enabled", false),
                redis(config),
                domainNames(config),
                protectNames(config),
                dev.belterr.bauth.core.premium.UuidType.parse(config.getString("premium.uuid-type", "offline")));
    }

    /** {@code classic.sounds}: Minecraft sound names; an empty one plays nothing. */
    private static dev.belterr.bauth.paper.classic.LimboView.Sounds sounds(FileConfiguration config) {
        if (!config.getBoolean("classic.sounds.enabled", true)) {
            return dev.belterr.bauth.paper.classic.LimboView.Sounds.NONE;
        }
        return new dev.belterr.bauth.paper.classic.LimboView.Sounds(
                sound(config, "prompt", "block.note_block.pling"),
                sound(config, "failure", "entity.villager.no"),
                sound(config, "success", "entity.player.levelup"));
    }

    private static net.kyori.adventure.key.Key sound(FileConfiguration config, String name, String fallback) {
        String value = config.getString("classic.sounds." + name, fallback).strip().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return null;
        }
        if (!net.kyori.adventure.key.Key.parseable(value)) {
            throw new IllegalArgumentException("classic.sounds." + name + " is not a sound name: '" + value + "'");
        }
        return net.kyori.adventure.key.Key.key(value);
    }

    /** {@code premium.protect-names}: needs premium login, and by-address already does the same. */
    private static boolean protectNames(FileConfiguration config) {
        if (!config.getBoolean("premium.protect-names", false)) {
            return false;
        }
        if (!config.getBoolean("premium.enabled", true)) {
            throw new IllegalArgumentException("premium.protect-names needs premium.enabled: true");
        }
        if (config.getBoolean("premium.by-address.enabled", false)) {
            throw new IllegalArgumentException("premium.protect-names and premium.by-address cannot both be on: "
                    + "by-address already keeps offline players off premium names");
        }
        return true;
    }

    /**
     * Names by join address ({@code premium.by-address}), or {@code null} if off. Needs premium
     * login on this server: the premium addresses are verified by its own handshake.
     */
    private static dev.belterr.bauth.core.auth.DomainNames domainNames(FileConfiguration config) {
        if (!config.getBoolean("premium.by-address.enabled", false)) {
            return null;
        }
        if (!config.getBoolean("premium.enabled", true)) {
            throw new IllegalArgumentException("premium.by-address needs premium.enabled: true");
        }
        if (config.getBoolean("network.enabled", false)) {
            throw new IllegalArgumentException("premium.by-address is not available in network mode yet");
        }
        java.util.List<java.util.regex.Pattern> hosts = new java.util.ArrayList<>();
        for (String host : config.getStringList("premium.by-address.premium-addresses")) {
            try {
                hosts.add(java.util.regex.Pattern.compile(host.strip(), java.util.regex.Pattern.CASE_INSENSITIVE));
            } catch (java.util.regex.PatternSyntaxException e) {
                throw new IllegalArgumentException("premium.by-address.premium-addresses: '" + host
                        + "' is not a valid regular expression: " + e.getDescription());
            }
        }
        String position = config.getString("premium.by-address.position", "suffix").strip().toLowerCase(java.util.Locale.ROOT);
        if (!position.equals("suffix") && !position.equals("prefix")) {
            throw new IllegalArgumentException("premium.by-address.position must be suffix or prefix");
        }
        try {
            return new dev.belterr.bauth.core.auth.DomainNames(hosts,
                    config.getString("premium.by-address.premium-tag", ""),
                    config.getString("premium.by-address.offline-tag", "+"),
                    position.equals("prefix"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("premium.by-address: " + e.getMessage());
        }
    }

    /** Redis needs network mode: its messages are signed with the network key. */
    private static dev.belterr.bauth.core.network.RedisLink.Settings redis(FileConfiguration config) {
        if (!config.getBoolean("network.redis.enabled", false)) {
            return null;
        }
        if (!config.getBoolean("network.enabled", false)) {
            throw new IllegalArgumentException("network.redis.enabled needs network.enabled: its messages are signed "
                    + "with the network key");
        }
        return new dev.belterr.bauth.core.network.RedisLink.Settings(
                config.getString("network.redis.host", "127.0.0.1"),
                config.getInt("network.redis.port", 6379),
                config.getString("network.redis.username", ""),
                config.getString("network.redis.password", ""),
                config.getBoolean("network.redis.ssl", false),
                config.getString("network.redis.channel", "bauth"));
    }

    /** Fails when the required channel is disabled: nobody could meet the requirement. */
    private static dev.belterr.bauth.paper.link.LinkRequirement.Required linkRequired(FileConfiguration config) {
        var required = dev.belterr.bauth.paper.link.LinkRequirement.Required.parse(config.getString("link.required", "none"));
        boolean email = config.getBoolean("email.enabled", false);
        boolean discord = config.getBoolean("discord.enabled", false);
        switch (required) {
            case EMAIL -> {
                if (!email) {
                    throw new IllegalArgumentException("link.required is email but email.enabled is false");
                }
            }
            case DISCORD -> {
                if (!discord) {
                    throw new IllegalArgumentException("link.required is discord but discord.enabled is false");
                }
            }
            case ANY -> {
                if (!email && !discord) {
                    throw new IllegalArgumentException("link.required is any but email and Discord are both disabled");
                }
            }
            case NONE -> {
            }
        }
        return required;
    }

    private static dev.belterr.bauth.paper.link.DiscordClient.Settings discord(FileConfiguration config) {
        if (!config.getBoolean("discord.enabled", false)) {
            return null;
        }
        String token = config.getString("discord.token", "").strip();
        if (token.isEmpty()) {
            throw new IllegalArgumentException("discord.enabled is true but discord.token is empty");
        }
        return new dev.belterr.bauth.paper.link.DiscordClient.Settings(token, config.getString("discord.guild-id", "").strip());
    }

    private static dev.belterr.bauth.paper.link.EmailSender.Settings email(FileConfiguration config) {
        if (!config.getBoolean("email.enabled", false)) {
            return null;
        }
        return new dev.belterr.bauth.paper.link.EmailSender.Settings(
                config.getString("email.host", "localhost"),
                config.getInt("email.port", 587),
                dev.belterr.bauth.paper.link.EmailSender.Security.parse(config.getString("email.security", "starttls")),
                config.getString("email.username", ""),
                config.getString("email.password", ""),
                config.getString("email.from", ""));
    }

    private static boolean twoFactorAlways(String ask) {
        return switch (ask.toLowerCase(Locale.ROOT)) {
            case "new-ip" -> false;
            case "always" -> true;
            default -> throw new IllegalArgumentException("two-factor.ask must be new-ip or always, not '" + ask + "'");
        };
    }
}
