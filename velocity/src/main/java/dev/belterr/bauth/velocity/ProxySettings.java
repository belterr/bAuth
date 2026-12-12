package dev.belterr.bauth.velocity;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * {@code plugins/bauth/config.yml} on the proxy.
 *
 * @param authServers servers a player who has not logged in yet may be on; empty for any
 * @param language "en" or "es", for the messages the proxy itself shows
 * @param premium whether the proxy verifies premium accounts with Mojang (needs {@code storage})
 * @param storage the account database the backends share, or {@code null} if not configured
 * @param protectNames whether a name without an account that belongs to a premium Minecraft
 *     account must be verified by Mojang as that account (needs {@code premium})
 * @param uuidType the UUID of accounts created as premium
 */
public record ProxySettings(Set<String> authServers, String language, boolean premium, Database storage,
        boolean protectNames, dev.belterr.bauth.core.premium.UuidType uuidType) {

    /**
     * The {@code storage} section: the same database, with the same keys, as the backends'.
     *
     * @param type mysql, mariadb or postgresql
     * @param port 0 for the default port of the type
     */
    public record Database(String type, String host, int port, String database, String username, String password,
            String tablePrefix, Map<String, String> properties) {

        public boolean isPostgresql() {
            return type.equals("postgresql");
        }

        /** JDBC URL without credentials. */
        public String url() {
            int actualPort = port != 0 ? port : isPostgresql() ? 5432 : 3306;
            return "jdbc:" + (isPostgresql() ? "postgresql" : "mysql") + "://" + host + ":" + actualPort + "/" + database;
        }

        /** Connection properties, credentials included. */
        public Properties connectionProperties() {
            Properties result = new Properties();
            result.putAll(properties);
            result.setProperty("user", username);
            result.setProperty("password", password);
            return result;
        }

        @Override
        public String toString() {
            // The password must not end up in a log by accident.
            return "Database[type=" + type + ", host=" + host + ", port=" + port + ", database=" + database + "]";
        }
    }

    private static final Map<String, Map<String, String>> MESSAGES = Map.of(
            "en", Map.of(
                    "log-in-first", "Log in first: you can change servers after that.",
                    "no-auth-server", "No login server is available. Try again later.",
                    "internal", "Your account could not be checked. Try again in a moment.",
                    "premium-name", "This name belongs to a premium Minecraft account. Join with the official "
                            + "launcher, signed in to that account, or choose another name.",
                    "premium-name-unchecked", "New names cannot be checked with Mojang right now. Try again in a moment."),
            "es", Map.of(
                    "log-in-first", "Inicia sesión primero: después podrás cambiar de servidor.",
                    "no-auth-server", "No hay ningún servidor de inicio de sesión disponible. Inténtalo más tarde.",
                    "internal", "No se pudo comprobar tu cuenta. Inténtalo de nuevo en un momento.",
                    "premium-name", "Este nombre pertenece a una cuenta premium de Minecraft. Entra con el launcher "
                            + "oficial y esa cuenta, o elige otro nombre.",
                    "premium-name-unchecked", "Ahora mismo no se pueden comprobar nombres nuevos con Mojang. "
                            + "Inténtalo de nuevo en un momento."));

    /** Creates the file with the defaults on the first start. */
    public static ProxySettings load(Path folder) throws IOException {
        Path file = folder.resolve("config.yml");
        if (!Files.exists(file)) {
            Files.createDirectories(folder);
            try (InputStream defaults = ProxySettings.class.getResourceAsStream("/config.yml")) {
                Files.copy(defaults, file);
            }
        }
        Map<String, Object> root;
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
            root = loaded instanceof Map<?, ?> map ? cast(map) : Map.of();
        }
        Set<String> servers = root.get("auth-servers") instanceof List<?> list
                ? list.stream().map(String::valueOf).map(String::strip).filter(name -> !name.isEmpty())
                        .collect(Collectors.toUnmodifiableSet())
                : Set.of();
        String language = String.valueOf(root.getOrDefault("language", "en")).strip().toLowerCase(Locale.ROOT);
        boolean premium = section(root, "premium").get("enabled") instanceof Boolean enabled && enabled;
        Database storage = database(section(root, "storage"));
        if (premium && storage == null) {
            throw new IllegalArgumentException("premium.enabled needs the storage section: the same mysql, mariadb or "
                    + "postgresql database as the backend servers");
        }
        boolean protectNames = section(root, "premium").get("protect-names") instanceof Boolean on && on;
        if (protectNames && !premium) {
            throw new IllegalArgumentException("premium.protect-names needs premium.enabled: true");
        }
        Object uuidType = section(root, "premium").getOrDefault("uuid-type", "offline");
        return new ProxySettings(servers, MESSAGES.containsKey(language) ? language : "en", premium, storage,
                protectNames, dev.belterr.bauth.core.premium.UuidType.parse(String.valueOf(uuidType)));
    }

    private static Database database(Map<String, Object> section) {
        if (section.isEmpty()) {
            return null;
        }
        String type = text(section, "type", "").strip().toLowerCase(Locale.ROOT);
        if (!type.equals("mysql") && !type.equals("mariadb") && !type.equals("postgresql")) {
            throw new IllegalArgumentException("storage.type must be mysql, mariadb or postgresql, not '" + type + "'");
        }
        int port;
        try {
            port = Integer.parseInt(text(section, "port", "0").strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("storage.port must be a number");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("storage.port must be between 0 and 65535");
        }
        Map<String, String> properties = new TreeMap<>();
        section(section, "properties").forEach((key, value) -> properties.put(key, String.valueOf(value)));
        return new Database(type, text(section, "host", "localhost"), port, text(section, "database", "bauth"),
                text(section, "username", "bauth"), text(section, "password", ""),
                text(section, "table-prefix", "bauth_"), Map.copyOf(properties));
    }

    private static String text(Map<String, Object> section, String key, String fallback) {
        Object value = section.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    private static Map<String, Object> section(Map<String, Object> root, String key) {
        return root.get(key) instanceof Map<?, ?> map ? cast(map) : Map.of();
    }

    public String message(String key) {
        return MESSAGES.get(language).get(key);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }
}
