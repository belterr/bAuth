package dev.belterr.bauth.paper.importer;

import dev.belterr.bauth.core.importer.AuthMeImporter.Schema;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Properties;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Finds AuthMe's database from its {@code config.yml} and opens it for reading. AuthMe does not
 * need to be installed or running: only its folder is used.
 */
public final class AuthMeSource {

    private final YamlConfiguration config;
    private final Path folder;

    private AuthMeSource(YamlConfiguration config, Path folder) {
        this.config = config;
        this.folder = folder;
    }

    /** @throws IllegalStateException if the folder has no AuthMe {@code config.yml} */
    public static AuthMeSource load(Path folder) {
        Path file = folder.resolve("config.yml");
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("Not found: " + file);
        }
        return new AuthMeSource(YamlConfiguration.loadConfiguration(file.toFile()), folder);
    }

    public String backend() {
        return config.getString("DataSource.backend", "SQLITE").toUpperCase(Locale.ROOT);
    }

    public Schema schema() {
        return new Schema(
                text("DataSource.mySQLTablename", "authme"),
                text("DataSource.mySQLColumnName", "username"),
                text("DataSource.mySQLRealName", "realname"),
                text("DataSource.mySQLColumnPassword", "password"),
                text("DataSource.mySQLColumnSalt", ""),
                text("DataSource.mySQLColumnIp", "ip"),
                text("DataSource.mySQLColumnLastLogin", "lastlogin"),
                text("DataSource.mySQLColumnRegisterDate", "regdate"),
                text("DataSource.mySQLColumnRegisterIp", "regip"),
                text("DataSource.mySQLPlayerUUID", ""),
                text("settings.security.passwordHash", "SHA256"));
    }

    /** Where the accounts are read from, without credentials, for messages. */
    public String describe() {
        return switch (backend()) {
            case "SQLITE" -> sqliteFile().toString();
            case "POSTGRESQL" -> postgresqlUrl();
            default -> mysqlUrl();
        };
    }

    /** Opens the database read-only where the driver allows it. */
    public Connection open() throws SQLException {
        return switch (backend()) {
            case "SQLITE" -> {
                Path file = sqliteFile();
                if (!Files.isRegularFile(file)) {
                    throw new SQLException("The AuthMe database file does not exist: " + file);
                }
                load("org.sqlite.JDBC");
                Properties properties = new Properties();
                properties.setProperty("open_mode", "1"); // SQLITE_OPEN_READONLY
                yield DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath(), properties);
            }
            case "MYSQL", "MARIADB" -> {
                load("com.mysql.cj.jdbc.Driver");
                Properties properties = credentials();
                // The same SSL mode AuthMe uses, so it connects wherever AuthMe connected.
                boolean ssl = config.getBoolean("DataSource.mySQLUseSSL", true);
                boolean verify = config.getBoolean("DataSource.mySQLCheckServerCertificate", true);
                properties.setProperty("sslMode", !ssl ? "DISABLED" : !verify ? "PREFERRED" : "VERIFY_CA");
                if (config.getBoolean("DataSource.mySQLAllowPublicKeyRetrieval", true)) {
                    properties.setProperty("allowPublicKeyRetrieval", "true");
                }
                properties.setProperty("connectTimeout", "10000");
                Connection connection = DriverManager.getConnection(mysqlUrl(), properties);
                connection.setReadOnly(true);
                yield connection;
            }
            case "POSTGRESQL" -> {
                load("org.postgresql.Driver");
                Properties properties = credentials();
                properties.setProperty("connectTimeout", "10");
                Connection connection = DriverManager.getConnection(postgresqlUrl(), properties);
                connection.setReadOnly(true);
                yield connection;
            }
            default -> throw new SQLException("Unknown AuthMe backend: " + backend());
        };
    }

    private Path sqliteFile() {
        return folder.resolve(text("DataSource.mySQLDatabase", "authme") + ".db");
    }

    private String mysqlUrl() {
        return "jdbc:mysql://" + text("DataSource.mySQLHost", "127.0.0.1") + ":"
                + text("DataSource.mySQLPort", "3306") + "/" + text("DataSource.mySQLDatabase", "authme");
    }

    private String postgresqlUrl() {
        return "jdbc:postgresql://" + text("DataSource.mySQLHost", "127.0.0.1") + ":"
                + text("DataSource.mySQLPort", "5432") + "/" + text("DataSource.mySQLDatabase", "authme");
    }

    private Properties credentials() {
        Properties properties = new Properties();
        properties.setProperty("user", text("DataSource.mySQLUsername", "authme"));
        properties.setProperty("password", text("DataSource.mySQLPassword", ""));
        return properties;
    }

    private String text(String path, String fallback) {
        Object value = config.get(path);
        return value == null ? fallback : String.valueOf(value).strip();
    }

    private static void load(String driver) throws SQLException {
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new SQLException("The JDBC driver " + driver + " is not available", e);
        }
    }
}
