package dev.belterr.bauth.paper.config;

import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import org.bukkit.configuration.ConfigurationSection;

/**
 * The {@code storage} section of {@code config.yml}.
 *
 * @param type sqlite, mysql, mariadb or postgresql
 * @param port 0 for the default port of the type
 * @param properties extra JDBC connection properties
 */
public record StorageSettings(
        String type,
        String host,
        int port,
        String database,
        String username,
        String password,
        String tablePrefix,
        Map<String, String> properties) {

    public static StorageSettings sqlite() {
        return new StorageSettings("sqlite", "localhost", 0, "bauth", "bauth", "", "bauth_", Map.of());
    }

    static StorageSettings load(ConfigurationSection section) {
        if (section == null) {
            return sqlite();
        }
        String type = section.getString("type", "sqlite").strip().toLowerCase(Locale.ROOT);
        if (!type.equals("sqlite") && !type.equals("mysql") && !type.equals("mariadb") && !type.equals("postgresql")) {
            throw new IllegalArgumentException(
                    "storage.type must be sqlite, mysql, mariadb or postgresql, not '" + type + "'");
        }
        int port = section.getInt("port", 0);
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("storage.port must be between 0 and 65535");
        }
        Map<String, String> properties = new TreeMap<>();
        ConfigurationSection extra = section.getConfigurationSection("properties");
        if (extra != null) {
            for (String key : extra.getKeys(false)) {
                properties.put(key, String.valueOf(extra.get(key)));
            }
        }
        return new StorageSettings(
                type,
                section.getString("host", "localhost"),
                port,
                section.getString("database", "bauth"),
                section.getString("username", "bauth"),
                section.getString("password", ""),
                section.getString("table-prefix", "bauth_"),
                Map.copyOf(properties));
    }

    public boolean isSqlite() {
        return type.equals("sqlite");
    }

    public boolean isPostgresql() {
        return type.equals("postgresql");
    }

    /** JDBC URL without credentials. */
    public String url() {
        int actualPort = port != 0 ? port : isPostgresql() ? 5432 : 3306;
        String scheme = isPostgresql() ? "postgresql" : "mysql";
        return "jdbc:" + scheme + "://" + host + ":" + actualPort + "/" + database;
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
        return "StorageSettings[type=" + type + ", host=" + host + ", port=" + port + ", database=" + database + "]";
    }
}
