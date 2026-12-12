package dev.belterr.bauth.core.storage;

import dev.belterr.bauth.core.limbo.LimboSnapshot;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Accounts in MySQL, MariaDB or PostgreSQL, so several servers can share them.
 *
 * <p>Limbo snapshots are not stored here: they belong to one server's player data, so they stay in
 * that server's SQLite file (see {@link SplitAccountRepository}).
 *
 * <p>Uses one connection, like the single database thread that calls it. Before using a connection
 * that has been idle, it checks it and opens a new one if the server dropped it.
 */
public final class RemoteAccountRepository extends JdbcAccountRepository {

    /** SQL dialect. MariaDB speaks the MySQL dialect. */
    public enum Dialect {
        MYSQL,
        POSTGRESQL
    }

    private static final Pattern PREFIX = Pattern.compile("[A-Za-z0-9_]{0,32}");
    private static final long CHECK_AFTER_IDLE_MILLIS = 10_000;

    private final Dialect dialect;
    private final String url;
    private final Properties properties;
    private final String accounts;
    private final String schema;
    private Connection connection;
    private long lastUse;

    private RemoteAccountRepository(Dialect dialect, String url, Properties properties, String prefix) {
        this.dialect = dialect;
        this.url = url;
        this.properties = properties;
        this.accounts = prefix + "accounts";
        this.schema = prefix + "schema";
    }

    /**
     * Connects and creates the tables if they are missing.
     *
     * @param properties connection properties, including {@code user} and {@code password}; the
     *     password never goes into the URL, so it cannot end up in an error message
     * @param prefix prefix of the table names, letters, digits and underscores only
     */
    public static RemoteAccountRepository open(Dialect dialect, String url, Properties properties, String prefix) {
        if (!PREFIX.matcher(prefix).matches()) {
            throw new IllegalArgumentException("The table prefix may only have letters, digits and underscores");
        }
        loadDriver(dialect);
        Properties copy = new Properties();
        copy.putAll(properties);
        // Without timeouts, a database server that stops answering would block the only database
        // thread for good, and with it the limbo restores that go to the local file.
        if (dialect == Dialect.MYSQL) {
            copy.setProperty("useAffectedRows", "true");
            copy.putIfAbsent("connectTimeout", "10000");
            copy.putIfAbsent("socketTimeout", "30000");
        } else {
            copy.putIfAbsent("connectTimeout", "10");
            copy.putIfAbsent("socketTimeout", "30");
        }
        RemoteAccountRepository repository = new RemoteAccountRepository(dialect, url, copy, prefix);
        try {
            repository.migrate();
        } catch (SQLException e) {
            repository.close();
            throw new StorageException("Could not prepare the " + dialect.name().toLowerCase(Locale.ROOT)
                    + " database at " + url, e);
        }
        return repository;
    }

    /**
     * Registers the driver explicitly: inside a plugin, the class loader that DriverManager scans
     * may not see drivers that the server downloaded for this plugin.
     */
    private static void loadDriver(Dialect dialect) {
        String driver = dialect == Dialect.POSTGRESQL ? "org.postgresql.Driver" : "com.mysql.cj.jdbc.Driver";
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new StorageException("The JDBC driver " + driver + " is not available", e);
        }
    }

    @Override
    protected Connection connection() throws SQLException {
        long now = System.currentTimeMillis();
        if (connection != null && (connection.isClosed()
                || (now - lastUse > CHECK_AFTER_IDLE_MILLIS && !connection.isValid(5)))) {
            closeQuietly();
        }
        if (connection == null) {
            connection = DriverManager.getConnection(url, properties);
        }
        lastUse = now;
        return connection;
    }

    /**
     * A connection the server closed (restart, idle timeout, killed session) fails on its next
     * statement. That statement is retried once on a new connection.
     */
    @Override
    protected boolean recover(SQLException failure) {
        String state = failure.getSQLState();
        boolean lost = failure instanceof java.sql.SQLRecoverableException
                || failure instanceof java.sql.SQLNonTransientConnectionException
                || failure instanceof java.sql.SQLTransientConnectionException
                || (state != null && (state.startsWith("08") || state.equals("57P01") || state.equals("57P02")
                        || state.equals("57P03")));
        if (lost) {
            closeQuietly();
        }
        return lost;
    }

    @Override
    protected String accountsTable() {
        return accounts;
    }

    @Override
    protected String insertIfAbsent(String table, String columns, String values) {
        return switch (dialect) {
            // INSERT IGNORE would also turn real errors into warnings; this only skips the duplicate.
            // With useAffectedRows (set in open) an unchanged duplicate counts as zero rows. Like the
            // other databases, it skips a row that repeats any unique column, not only the name.
            case MYSQL -> "INSERT INTO " + table + " " + columns + " " + values
                    + " ON DUPLICATE KEY UPDATE id = id";
            case POSTGRESQL -> "INSERT INTO " + table + " " + columns + " " + values
                    // Any unique column: the name, or a Mojang or Bedrock link already in use.
                    + " ON CONFLICT DO NOTHING";
        };
    }

    /** One schema change. */
    @FunctionalInterface
    private interface Migration {
        void apply(Connection connection) throws SQLException;
    }

    /** Runs each statement of a script separated by semicolons. */
    private static Migration script(String sql) {
        return connection -> {
            try (Statement statement = connection.createStatement()) {
                for (String part : sql.split(";")) {
                    if (!part.isBlank()) {
                        statement.execute(part);
                    }
                }
            }
        };
    }

    /** Migrations in order; each is idempotent because MySQL does not roll back DDL. */
    private List<Migration> migrations() {
        return switch (dialect) {
            case MYSQL -> List.of(script("""
                    CREATE TABLE IF NOT EXISTS %s (
                        id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        unique_id     CHAR(36)     NOT NULL,
                        last_name     VARCHAR(64)  NOT NULL,
                        name_lower    VARCHAR(64)  NOT NULL,
                        password_hash VARCHAR(512) NOT NULL,
                        reg_ip        VARCHAR(45),
                        reg_date      BIGINT       NOT NULL,
                        last_ip       VARCHAR(45),
                        last_login    BIGINT,
                        UNIQUE KEY %s_name (name_lower),
                        KEY %s_reg_ip (reg_ip)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
                    """.formatted(accounts, accounts, accounts)),
                    // Premium and Bedrock links. MySQL has no IF NOT EXISTS for these.
                    connection -> {
                        addMysqlColumn(connection, "premium_mode", "SMALLINT NOT NULL DEFAULT 0");
                        addMysqlColumn(connection, "premium_id", "CHAR(36) NULL");
                        addMysqlColumn(connection, "bedrock_id", "CHAR(36) NULL");
                        addMysqlUniqueIndex(connection, accounts + "_premium_id", "premium_id");
                        addMysqlUniqueIndex(connection, accounts + "_bedrock_id", "bedrock_id");
                    },
                    // Second factor and email and Discord links.
                    connection -> {
                        addMysqlColumn(connection, "email", "VARCHAR(254) NULL");
                        addMysqlColumn(connection, "discord_id", "VARCHAR(32) NULL");
                        addMysqlColumn(connection, "two_factor", "SMALLINT NOT NULL DEFAULT 0");
                        addMysqlColumn(connection, "totp_secret", "VARCHAR(255) NULL");
                        addMysqlColumn(connection, "totp_step", "BIGINT NOT NULL DEFAULT 0");
                        addMysqlIndex(connection, accounts + "_email", "email", false);
                        addMysqlIndex(connection, accounts + "_discord_id", "discord_id", false);
                    });
            case POSTGRESQL -> List.of(script(
                    """
                    CREATE TABLE IF NOT EXISTS %s (
                        id            BIGSERIAL    PRIMARY KEY,
                        unique_id     CHAR(36)     NOT NULL,
                        last_name     VARCHAR(64)  NOT NULL,
                        name_lower    VARCHAR(64)  NOT NULL UNIQUE,
                        password_hash VARCHAR(512) NOT NULL,
                        reg_ip        VARCHAR(45),
                        reg_date      BIGINT       NOT NULL,
                        last_ip       VARCHAR(45),
                        last_login    BIGINT
                    )
                    """.formatted(accounts)
                    + ";CREATE INDEX IF NOT EXISTS %s_reg_ip ON %s (reg_ip)".formatted(accounts, accounts)),
                    script("""
                            ALTER TABLE %1$s ADD COLUMN IF NOT EXISTS premium_mode SMALLINT NOT NULL DEFAULT 0;
                            ALTER TABLE %1$s ADD COLUMN IF NOT EXISTS premium_id CHAR(36);
                            ALTER TABLE %1$s ADD COLUMN IF NOT EXISTS bedrock_id CHAR(36);
                            CREATE UNIQUE INDEX IF NOT EXISTS %1$s_premium_id ON %1$s (premium_id);
                            CREATE UNIQUE INDEX IF NOT EXISTS %1$s_bedrock_id ON %1$s (bedrock_id)
                            """.formatted(accounts)),
                    script("""
                            ALTER TABLE %1$s ADD COLUMN IF NOT EXISTS email VARCHAR(254);
                            ALTER TABLE %1$s ADD COLUMN IF NOT EXISTS discord_id VARCHAR(32);
                            ALTER TABLE %1$s ADD COLUMN IF NOT EXISTS two_factor SMALLINT NOT NULL DEFAULT 0;
                            ALTER TABLE %1$s ADD COLUMN IF NOT EXISTS totp_secret VARCHAR(255);
                            ALTER TABLE %1$s ADD COLUMN IF NOT EXISTS totp_step BIGINT NOT NULL DEFAULT 0;
                            CREATE INDEX IF NOT EXISTS %1$s_email ON %1$s (email);
                            CREATE INDEX IF NOT EXISTS %1$s_discord_id ON %1$s (discord_id)
                            """.formatted(accounts)));
        };
    }

    private void addMysqlColumn(Connection connection, String column, String definition) throws SQLException {
        String check = "SELECT COUNT(*) FROM information_schema.columns "
                + "WHERE table_schema = DATABASE() AND LOWER(table_name) = LOWER(?) AND column_name = ?";
        if (!exists(connection, check, column)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + accounts + " ADD COLUMN " + column + " " + definition);
            }
        }
    }

    private void addMysqlUniqueIndex(Connection connection, String index, String column) throws SQLException {
        addMysqlIndex(connection, index, column, true);
    }

    private void addMysqlIndex(Connection connection, String index, String column, boolean unique)
            throws SQLException {
        String check = "SELECT COUNT(*) FROM information_schema.statistics "
                + "WHERE table_schema = DATABASE() AND LOWER(table_name) = LOWER(?) AND index_name = ?";
        if (!exists(connection, check, index)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + index + " ON " + accounts
                        + " (" + column + ")");
            }
        }
    }

    private boolean exists(Connection connection, String sql, String name) throws SQLException {
        try (java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, accounts);
            statement.setString(2, name);
            try (var result = statement.executeQuery()) {
                return result.next() && result.getInt(1) > 0;
            }
        }
    }

    private void migrate() throws SQLException {
        Connection connection = connection();
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + schema + " (version INT NOT NULL)");
        }
        int current;
        try (Statement statement = connection.createStatement();
                var result = statement.executeQuery("SELECT MAX(version) FROM " + schema)) {
            current = result.next() ? result.getInt(1) : 0;
        }
        List<Migration> migrations = migrations();
        for (int version = current; version < migrations.size(); version++) {
            migrations.get(version).apply(connection);
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO " + schema + " (version) VALUES (" + (version + 1) + ")");
            }
        }
    }

    @Override
    public boolean insertLimboIfAbsent(LimboSnapshot snapshot) {
        throw new UnsupportedOperationException("Limbo snapshots are kept in the local SQLite file");
    }

    @Override
    public Optional<LimboSnapshot> findLimbo(UUID uniqueId) {
        throw new UnsupportedOperationException("Limbo snapshots are kept in the local SQLite file");
    }

    @Override
    public boolean deleteLimbo(UUID uniqueId) {
        throw new UnsupportedOperationException("Limbo snapshots are kept in the local SQLite file");
    }

    @Override
    public void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException e) {
                // Nothing left to do with a broken connection.
            }
            connection = null;
        }
    }
}
