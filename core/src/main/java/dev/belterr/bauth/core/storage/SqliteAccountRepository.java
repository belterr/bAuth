package dev.belterr.bauth.core.storage;

import dev.belterr.bauth.core.limbo.LimboSnapshot;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Accounts and limbo snapshots in a SQLite file.
 *
 * <p>Uses a single connection, so all calls must come from the same thread.
 */
public final class SqliteAccountRepository extends JdbcAccountRepository {

    /**
     * Migrations in order. The position in the list is the version number. Each runs in one
     * transaction; statements are separated by semicolons.
     */
    private static final List<String> MIGRATIONS = List.of(
            """
            CREATE TABLE accounts (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                unique_id     TEXT    NOT NULL,
                last_name     TEXT    NOT NULL,
                name_lower    TEXT    NOT NULL UNIQUE,
                password_hash TEXT    NOT NULL,
                reg_ip        TEXT,
                reg_date      INTEGER NOT NULL,
                last_ip       TEXT,
                last_login    INTEGER
            )
            """,
            "CREATE INDEX accounts_reg_ip ON accounts (reg_ip)",
            """
            CREATE TABLE limbo (
                unique_id TEXT    PRIMARY KEY,
                world     TEXT,
                x         REAL    NOT NULL,
                y         REAL    NOT NULL,
                z         REAL    NOT NULL,
                yaw       REAL    NOT NULL,
                pitch     REAL    NOT NULL,
                inventory BLOB    NOT NULL,
                saved_at  INTEGER NOT NULL
            )
            """,
            // Premium and Bedrock links.
            """
            ALTER TABLE accounts ADD COLUMN premium_mode INTEGER NOT NULL DEFAULT 0;
            ALTER TABLE accounts ADD COLUMN premium_id TEXT;
            ALTER TABLE accounts ADD COLUMN bedrock_id TEXT;
            CREATE UNIQUE INDEX accounts_premium_id ON accounts (premium_id);
            CREATE UNIQUE INDEX accounts_bedrock_id ON accounts (bedrock_id)
            """,
            // Second factor and email and Discord links. Not unique: how many accounts may
            // share one email or Discord account is a setting.
            """
            ALTER TABLE accounts ADD COLUMN email TEXT;
            ALTER TABLE accounts ADD COLUMN discord_id TEXT;
            ALTER TABLE accounts ADD COLUMN two_factor INTEGER NOT NULL DEFAULT 0;
            ALTER TABLE accounts ADD COLUMN totp_secret TEXT;
            ALTER TABLE accounts ADD COLUMN totp_step INTEGER NOT NULL DEFAULT 0;
            CREATE INDEX accounts_email ON accounts (email);
            CREATE INDEX accounts_discord_id ON accounts (discord_id)
            """);

    private final Connection connection;

    private SqliteAccountRepository(Connection connection) {
        this.connection = connection;
    }

    @Override
    protected Connection connection() {
        return connection;
    }

    @Override
    protected String accountsTable() {
        return "accounts";
    }

    @Override
    protected String insertIfAbsent(String table, String columns, String values) {
        return "INSERT OR IGNORE INTO " + table + " " + columns + " " + values;
    }

    /** Opens the file, creates it if missing and applies pending migrations. */
    public static SqliteAccountRepository open(Path file) {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new StorageException("SQLite driver not found", e);
        }
        try {
            Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA journal_mode=WAL");
                // FULL: a committed limbo snapshot must survive a power loss, not only a crash of the
                // server process, because the player's inventory is emptied right after it.
                statement.execute("PRAGMA synchronous=FULL");
            }
            SqliteAccountRepository repository = new SqliteAccountRepository(connection);
            repository.migrate();
            return repository;
        } catch (SQLException e) {
            throw new StorageException("Could not open the database " + file, e);
        }
    }

    private void migrate() throws SQLException {
        int current;
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("PRAGMA user_version")) {
            current = result.next() ? result.getInt(1) : 0;
        }
        for (int version = current; version < MIGRATIONS.size(); version++) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                for (String sql : MIGRATIONS.get(version).split(";")) {
                    if (!sql.isBlank()) {
                        statement.execute(sql);
                    }
                }
                statement.execute("PRAGMA user_version=" + (version + 1));
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    @Override
    public boolean insertLimboIfAbsent(LimboSnapshot snapshot) {
        String sql = "INSERT OR IGNORE INTO limbo (unique_id, world, x, y, z, yaw, pitch, inventory, saved_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, snapshot.uniqueId().toString());
            statement.setString(2, snapshot.world());
            statement.setDouble(3, snapshot.x());
            statement.setDouble(4, snapshot.y());
            statement.setDouble(5, snapshot.z());
            statement.setFloat(6, snapshot.yaw());
            statement.setFloat(7, snapshot.pitch());
            statement.setBytes(8, snapshot.inventory());
            statement.setLong(9, snapshot.savedAt().toEpochMilli());
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new StorageException("Could not save the limbo snapshot", e);
        }
    }

    @Override
    public Optional<LimboSnapshot> findLimbo(UUID uniqueId) {
        String sql = "SELECT world, x, y, z, yaw, pitch, inventory, saved_at FROM limbo WHERE unique_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uniqueId.toString());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(new LimboSnapshot(
                        uniqueId,
                        result.getString("world"),
                        result.getDouble("x"),
                        result.getDouble("y"),
                        result.getDouble("z"),
                        result.getFloat("yaw"),
                        result.getFloat("pitch"),
                        result.getBytes("inventory"),
                        Instant.ofEpochMilli(result.getLong("saved_at"))));
            }
        } catch (SQLException e) {
            throw new StorageException("Could not read the limbo snapshot", e);
        }
    }

    @Override
    public boolean deleteLimbo(UUID uniqueId) {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM limbo WHERE unique_id = ?")) {
            statement.setString(1, uniqueId.toString());
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new StorageException("Could not delete the limbo snapshot", e);
        }
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new StorageException("Could not close the database", e);
        }
    }
}
