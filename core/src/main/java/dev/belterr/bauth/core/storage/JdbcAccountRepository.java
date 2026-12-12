package dev.belterr.bauth.core.storage;

import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.account.AccountRepository;
import dev.belterr.bauth.core.account.PremiumMode;
import dev.belterr.bauth.core.account.TwoFactor;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Account queries shared by every SQL database. Subclasses give the connection, the table name
 * and the one statement that differs: inserting a row only if the name is free.
 *
 * <p>Not thread-safe: all calls must come from the same thread.
 */
public abstract class JdbcAccountRepository implements AccountRepository {

    private static final String COLUMNS =
            "id, unique_id, last_name, password_hash, reg_ip, reg_date, last_ip, last_login, premium_mode, premium_id, "
                    + "bedrock_id, email, discord_id, two_factor, totp_secret, totp_step";
    private static final String INSERT_COLUMNS =
            "(unique_id, last_name, name_lower, password_hash, reg_ip, reg_date, last_ip, last_login, premium_mode, "
                    + "premium_id, bedrock_id, email, discord_id, two_factor, totp_secret, totp_step)";
    private static final String INSERT_VALUES = "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    /** One database operation on a connection. */
    @FunctionalInterface
    protected interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    /** A working connection, reconnecting if needed. */
    protected abstract Connection connection() throws SQLException;

    /** Name of the accounts table, already validated. */
    protected abstract String accountsTable();

    /**
     * Statement that inserts the columns of {@code columns} with {@code values} and does
     * nothing if the name is taken, so that it updates zero rows.
     */
    protected abstract String insertIfAbsent(String table, String columns, String values);

    /**
     * Called when an operation fails. Returns {@code true} if the connection was lost and has been
     * dropped, so the operation should be tried once more on a new one.
     */
    protected boolean recover(SQLException failure) {
        return false;
    }

    /** Runs the work, retrying once if the connection was lost. */
    protected final <T> T execute(String failureMessage, Work<T> work) {
        try {
            return work.run(connection());
        } catch (SQLException first) {
            if (!recover(first)) {
                throw new StorageException(failureMessage, first);
            }
            try {
                return work.run(connection());
            } catch (SQLException second) {
                second.addSuppressed(first);
                throw new StorageException(failureMessage, second);
            }
        }
    }

    @Override
    public Optional<Account> findByName(String name) {
        String sql = "SELECT " + COLUMNS + " FROM " + accountsTable() + " WHERE name_lower = ?";
        return execute("Could not read the account", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, Account.normalize(name));
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.of(read(result)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<Account> findByPremiumId(UUID premiumId) {
        String sql = "SELECT " + COLUMNS + " FROM " + accountsTable() + " WHERE premium_id = ?";
        return execute("Could not read the account", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, premiumId.toString());
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.of(read(result)) : Optional.empty();
                }
            }
        });
    }

    /** Every account. Used to copy them to another store. */
    public List<Account> findAll() {
        String sql = "SELECT " + COLUMNS + " FROM " + accountsTable() + " ORDER BY id";
        return execute("Could not read the accounts", connection -> {
            List<Account> all = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql);
                    ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    all.add(read(result));
                }
            }
            return all;
        });
    }

    /** How many accounts there are. */
    public int count() {
        return execute("Could not count the accounts", connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + accountsTable());
                    ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        });
    }

    @Override
    public int countByRegistrationIp(String ip) {
        String sql = "SELECT COUNT(*) FROM " + accountsTable() + " WHERE reg_ip = ?";
        return execute("Could not count the accounts of an IP", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, ip);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getInt(1) : 0;
                }
            }
        });
    }

    @Override
    public List<String> names() {
        return listNames("SELECT last_name FROM " + accountsTable(), null);
    }

    @Override
    public List<String> namesByLastIp(String ip) {
        return listNames("SELECT last_name FROM " + accountsTable() + " WHERE last_ip = ?", ip);
    }

    /** @param sql a fixed query with at most one parameter, never user input */
    private List<String> listNames(String sql, String parameter) {
        return execute("Could not list the accounts", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                if (parameter != null) {
                    statement.setString(1, parameter);
                }
                try (ResultSet result = statement.executeQuery()) {
                    List<String> names = new ArrayList<>();
                    while (result.next()) {
                        names.add(result.getString(1));
                    }
                    return names;
                }
            }
        });
    }

    @Override
    public boolean insert(Account account) {
        String sql = insertIfAbsent(accountsTable(), INSERT_COLUMNS, INSERT_VALUES);
        return execute("Could not save the account", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, account);
                return statement.executeUpdate() == 1;
            }
        });
    }

    @Override
    public int insertAll(List<Account> accounts) {
        String sql = insertIfAbsent(accountsTable(), INSERT_COLUMNS, INSERT_VALUES);
        return execute("Could not save the imported accounts", connection -> {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                int inserted = 0;
                for (Account account : accounts) {
                    bind(statement, account);
                    inserted += statement.executeUpdate();
                }
                connection.commit();
                return inserted;
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(connection);
                throw e;
            } finally {
                try {
                    connection.setAutoCommit(true);
                } catch (SQLException e) {
                    // A lost connection is replaced on the next call.
                }
            }
        });
    }

    @Override
    public void updatePassword(String name, String passwordHash) {
        String sql = "UPDATE " + accountsTable() + " SET password_hash = ? WHERE name_lower = ?";
        execute("Could not update the password", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, passwordHash);
                statement.setString(2, Account.normalize(name));
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public void updateName(String name) {
        String sql = "UPDATE " + accountsTable() + " SET last_name = ? WHERE name_lower = ?";
        execute("Could not update the name", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, name);
                statement.setString(2, Account.normalize(name));
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public boolean rename(String oldName, String newName) {
        String sql = "UPDATE " + accountsTable() + " SET last_name = ?, name_lower = ? WHERE name_lower = ?";
        boolean sameName = Account.normalize(oldName).equals(Account.normalize(newName));
        if (!sameName && findByName(newName).isPresent()) {
            return false;
        }
        try {
            return execute("Could not rename the account", connection -> {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, newName);
                    statement.setString(2, Account.normalize(newName));
                    statement.setString(3, Account.normalize(oldName));
                    return statement.executeUpdate() == 1;
                }
            });
        } catch (StorageException e) {
            // The name is unique: someone took it between the check and the update.
            if (!sameName && findByName(newName).isPresent()) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void updateUniqueId(String name, UUID uniqueId) {
        String sql = "UPDATE " + accountsTable() + " SET unique_id = ? WHERE name_lower = ?";
        execute("Could not update the UUID", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, uniqueId.toString());
                statement.setString(2, Account.normalize(name));
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public void updateLastLogin(String name, String ip, Instant when) {
        String sql = "UPDATE " + accountsTable() + " SET last_ip = ?, last_login = ? WHERE name_lower = ?";
        execute("Could not update the last login", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, ip);
                statement.setLong(2, when.toEpochMilli());
                statement.setString(3, Account.normalize(name));
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public void updatePremium(String name, PremiumMode mode, UUID premiumId) {
        String sql = "UPDATE " + accountsTable() + " SET premium_mode = ?, premium_id = ? WHERE name_lower = ?";
        execute("Could not update the premium mode", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, mode.code());
                statement.setString(2, premiumId == null ? null : premiumId.toString());
                statement.setString(3, Account.normalize(name));
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public void updateBedrockId(String name, UUID bedrockId) {
        String sql = "UPDATE " + accountsTable() + " SET bedrock_id = ? WHERE name_lower = ?";
        execute("Could not link the Bedrock player", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, bedrockId == null ? null : bedrockId.toString());
                statement.setString(2, Account.normalize(name));
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public void updateTwoFactor(String name, TwoFactor twoFactor, String totpSecret, long totpStep) {
        String sql = "UPDATE " + accountsTable() + " SET two_factor = ?, totp_secret = ?, totp_step = ? WHERE name_lower = ?";
        execute("Could not update the second factor", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, twoFactor.code());
                statement.setString(2, totpSecret);
                statement.setLong(3, totpStep);
                statement.setString(4, Account.normalize(name));
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public boolean useTotpStep(String name, long step) {
        // Compare and set in one statement, so two servers sharing the database cannot both
        // accept the same code.
        String sql = "UPDATE " + accountsTable() + " SET totp_step = ? WHERE name_lower = ? AND totp_step < ?";
        return execute("Could not record the used code", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setLong(1, step);
                statement.setString(2, Account.normalize(name));
                statement.setLong(3, step);
                return statement.executeUpdate() == 1;
            }
        });
    }

    @Override
    public void updateEmail(String name, String email) {
        updateColumn("email", email, "Could not link the email", name);
    }

    @Override
    public void updateDiscordId(String name, String discordId) {
        updateColumn("discord_id", discordId, "Could not link the Discord account", name);
    }

    /** @param column a fixed column name, never user input */
    private void updateColumn(String column, String value, String failure, String name) {
        String sql = "UPDATE " + accountsTable() + " SET " + column + " = ? WHERE name_lower = ?";
        execute(failure, connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, value);
                statement.setString(2, Account.normalize(name));
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public int countByEmail(String email) {
        return countBy("email", email);
    }

    @Override
    public int countByDiscordId(String discordId) {
        return countBy("discord_id", discordId);
    }

    /** @param column a fixed column name, never user input */
    private int countBy(String column, String value) {
        String sql = "SELECT COUNT(*) FROM " + accountsTable() + " WHERE " + column + " = ?";
        return execute("Could not count the linked accounts", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, value);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getInt(1) : 0;
                }
            }
        });
    }

    @Override
    public boolean delete(String name) {
        String sql = "DELETE FROM " + accountsTable() + " WHERE name_lower = ?";
        return execute("Could not delete the account", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, Account.normalize(name));
                return statement.executeUpdate() > 0;
            }
        });
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException e) {
            // The connection is gone; the server discards the open transaction.
        }
    }

    private static void bind(PreparedStatement statement, Account account) throws SQLException {
        statement.setString(1, account.uniqueId().toString());
        statement.setString(2, account.name());
        statement.setString(3, account.normalizedName());
        statement.setString(4, account.passwordHash());
        statement.setString(5, account.registrationIp());
        statement.setLong(6, account.registeredAt().toEpochMilli());
        statement.setString(7, account.lastIp());
        if (account.lastLogin() == null) {
            statement.setNull(8, Types.BIGINT);
        } else {
            statement.setLong(8, account.lastLogin().toEpochMilli());
        }
        statement.setInt(9, account.premiumMode().code());
        statement.setString(10, account.premiumId() == null ? null : account.premiumId().toString());
        statement.setString(11, account.bedrockId() == null ? null : account.bedrockId().toString());
        statement.setString(12, account.email());
        statement.setString(13, account.discordId());
        statement.setInt(14, account.twoFactor().code());
        statement.setString(15, account.totpSecret());
        statement.setLong(16, account.totpStep());
    }

    private static Account read(ResultSet result) throws SQLException {
        long lastLogin = result.getLong("last_login");
        boolean hasLastLogin = !result.wasNull();
        return new Account(
                result.getLong("id"),
                UUID.fromString(result.getString("unique_id").trim()),
                result.getString("last_name"),
                result.getString("password_hash"),
                result.getString("reg_ip"),
                Instant.ofEpochMilli(result.getLong("reg_date")),
                result.getString("last_ip"),
                hasLastLogin ? Instant.ofEpochMilli(lastLogin) : null,
                PremiumMode.fromCode(result.getInt("premium_mode")),
                uuidOrNull(result.getString("premium_id")),
                uuidOrNull(result.getString("bedrock_id")),
                result.getString("email"),
                result.getString("discord_id"),
                TwoFactor.fromCode(result.getInt("two_factor")),
                result.getString("totp_secret"),
                result.getLong("totp_step"));
    }

    private static UUID uuidOrNull(String text) {
        return text == null || text.isBlank() ? null : UUID.fromString(text.trim());
    }
}
