package dev.belterr.bauth.paper.config;

import dev.belterr.bauth.core.auth.AuthResult;
import dev.belterr.bauth.core.auth.AuthSettings;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.slf4j.Logger;

/**
 * Messages in MiniMessage format, in the language set by {@code language} in {@code config.yml}.
 *
 * <p>Each key is looked up, in order, in the server copy ({@code plugins/bAuth/lang/<code>.yml}),
 * in the plugin's bundled file for that language and in the plugin's English file. If it is in
 * none of them, the key itself is shown.
 */
public final class Messages {

    public static final String FALLBACK = "en";

    private static final String FOLDER = "lang";
    private static final String LEGACY_FILE = "messages.yml";
    private static final Pattern CODE = Pattern.compile("[a-z]{2,3}([_-][a-z0-9]+)?");

    private final List<ConfigurationSection> layers;
    private final String language;
    private final TagResolver limits;

    Messages(List<? extends ConfigurationSection> layers, String language, AuthSettings settings) {
        this.layers = List.copyOf(layers);
        this.language = language;
        this.limits = TagResolver.resolver(
                Placeholder.unparsed("min", Integer.toString(settings.minPasswordLength())),
                Placeholder.unparsed("max", Integer.toString(settings.maxPasswordLength())));
    }

    /**
     * Loads the requested language. An unknown code does not stop the plugin: English is used and
     * a warning is logged to the console.
     */
    public static Messages load(JavaPlugin plugin, AuthSettings settings, String requested, Logger logger) {
        File folder = new File(plugin.getDataFolder(), FOLDER);
        migrateLegacyFile(plugin, folder, logger);

        String code = normalize(requested);
        if (code == null || !exists(plugin, folder, code)) {
            logger.warn("Language '{}' does not exist. Using '{}'. Bundled languages: es, en.", requested, FALLBACK);
            code = FALLBACK;
        }

        File file = new File(folder, code + ".yml");
        if (!file.exists() && plugin.getResource(resource(code)) != null) {
            plugin.saveResource(resource(code), false);
        }

        List<ConfigurationSection> layers = new ArrayList<>();
        if (file.exists()) {
            layers.add(YamlConfiguration.loadConfiguration(file));
        }
        addBundled(plugin, code, layers);
        if (!code.equals(FALLBACK)) {
            addBundled(plugin, FALLBACK, layers);
        }
        return new Messages(layers, code, settings);
    }

    /** Lowercase code, or {@code null} if it does not look like a language code. */
    static String normalize(String requested) {
        if (requested == null) {
            return null;
        }
        String code = requested.strip().toLowerCase(Locale.ROOT);
        return CODE.matcher(code).matches() ? code : null;
    }

    /** A language exists if the plugin bundles it or the server owner added its file. */
    private static boolean exists(JavaPlugin plugin, File folder, String code) {
        return plugin.getResource(resource(code)) != null || new File(folder, code + ".yml").exists();
    }

    /**
     * Earlier versions stored the texts, in Spanish, in {@code messages.yml}. It is moved to
     * {@code lang/es.yml} to keep the server's changes without mixing them with other languages.
     */
    private static void migrateLegacyFile(JavaPlugin plugin, File folder, Logger logger) {
        File legacy = new File(plugin.getDataFolder(), LEGACY_FILE);
        if (!legacy.exists()) {
            return;
        }
        File spanish = new File(folder, "es.yml");
        if (spanish.exists()) {
            logger.warn("{} is no longer used; the texts are in {}/", LEGACY_FILE, FOLDER);
            return;
        }
        try {
            Files.createDirectories(folder.toPath());
            Files.move(legacy.toPath(), spanish.toPath());
            logger.info("{} was moved to {}/es.yml", LEGACY_FILE, FOLDER);
        } catch (IOException e) {
            logger.warn("Could not move {} to {}/es.yml", LEGACY_FILE, FOLDER, e);
        }
    }

    private static void addBundled(JavaPlugin plugin, String code, List<ConfigurationSection> layers) {
        InputStream bundled = plugin.getResource(resource(code));
        if (bundled != null) {
            layers.add(YamlConfiguration.loadConfiguration(new InputStreamReader(bundled, StandardCharsets.UTF_8)));
        }
    }

    private static String resource(String code) {
        return FOLDER + "/" + code + ".yml";
    }

    /** Code of the language in use. */
    public String language() {
        return language;
    }

    /** Unformatted text of a key, exactly as it is in the file. */
    String raw(String key) {
        for (ConfigurationSection layer : layers) {
            String text = layer.getString(key);
            if (text != null) {
                return text;
            }
        }
        return key;
    }

    public Component get(String key, TagResolver... placeholders) {
        return MiniMessage.miniMessage().deserialize(
                raw(key), TagResolver.resolver(limits, TagResolver.resolver(placeholders)));
    }

    /** Plain text, for places that do not support formatting, such as a command description. */
    public String plain(String key) {
        return PlainTextComponentSerializer.plainText().serialize(get(key));
    }

    public String plain(String key, TagResolver... placeholders) {
        return PlainTextComponentSerializer.plainText().serialize(get(key, placeholders));
    }

    /** Error message for a result other than {@link AuthResult#SUCCESS}. */
    public Component error(AuthResult result) {
        return get(switch (result) {
            case WRONG_PASSWORD -> "error.wrong-password";
            case PASSWORD_TOO_SHORT -> "error.password-too-short";
            case PASSWORD_TOO_LONG -> "error.password-too-long";
            case PASSWORD_MISMATCH -> "error.password-mismatch";
            case THROTTLED -> "error.throttled";
            case ALREADY_REGISTERED -> "error.already-registered";
            case NOT_REGISTERED -> "error.not-registered";
            case TOO_MANY_ACCOUNTS -> "error.too-many-accounts";
            case WRONG_CODE -> "error.wrong-code";
            case CODE_UNAVAILABLE -> "kick.code-unavailable";
            case SUCCESS, NEEDS_CODE -> "error.internal";
        });
    }
}
