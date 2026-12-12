package dev.belterr.bauth.core.importer;

import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.security.LegacyHashes;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Reads the accounts of an AuthMe database and turns them into bAuth accounts. Passwords keep
 * their AuthMe hash, which {@link LegacyHashes} verifies, and are upgraded on the first login.
 *
 * <p>It only reads. Saving is done by the caller, which must never overwrite an existing account.
 */
public final class AuthMeImporter {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_]{1,64}");

    private AuthMeImporter() {
    }

    /**
     * Where AuthMe keeps its accounts and how it hashed them, as found in its {@code config.yml}.
     *
     * @param table {@code DataSource.mySQLTablename}
     * @param nameColumn {@code DataSource.mySQLColumnName}, the lowercase name
     * @param realNameColumn {@code DataSource.mySQLRealName}
     * @param passwordColumn {@code DataSource.mySQLColumnPassword}
     * @param saltColumn {@code DataSource.mySQLColumnSalt}; empty if not used
     * @param lastIpColumn {@code DataSource.mySQLColumnIp}
     * @param lastLoginColumn {@code DataSource.mySQLColumnLastLogin}, milliseconds
     * @param registerDateColumn {@code DataSource.mySQLColumnRegisterDate}, milliseconds
     * @param registerIpColumn {@code DataSource.mySQLColumnRegisterIp}
     * @param uuidColumn {@code DataSource.mySQLPlayerUUID}; empty if not used
     * @param hashAlgorithm {@code settings.security.passwordHash}, for example {@code SHA256}
     */
    public record Schema(
            String table,
            String nameColumn,
            String realNameColumn,
            String passwordColumn,
            String saltColumn,
            String lastIpColumn,
            String lastLoginColumn,
            String registerDateColumn,
            String registerIpColumn,
            String uuidColumn,
            String hashAlgorithm) {

        /** AuthMe's defaults. */
        public static Schema defaults() {
            return new Schema("authme", "username", "realname", "password", "", "ip", "lastlogin",
                    "regdate", "regip", "", "SHA256");
        }
    }

    /**
     * @param accounts accounts ready to save
     * @param unsupported names whose hash bAuth cannot verify; they are in {@code accounts}
     *     too, so nobody else can register the name, but they cannot log in until an admin sets a
     *     new password
     * @param invalid rows skipped because they had no name
     */
    public record Result(List<Account> accounts, List<String> unsupported, int invalid) {
    }

    /** Reads every row. Runs on the caller's thread and blocks. */
    public static Result read(Connection source, Schema schema, Instant now) throws SQLException {
        if (!IDENTIFIER.matcher(schema.table()).matches()) {
            throw new IllegalArgumentException("Invalid AuthMe table name: " + schema.table());
        }
        List<Account> accounts = new ArrayList<>();
        List<String> unsupported = new ArrayList<>();
        int invalid = 0;
        // SELECT * and look the columns up by name: AuthMe adds columns over time and the names
        // come from its configuration, so they are never put into the SQL.
        try (Statement statement = source.createStatement();
                ResultSet rows = statement.executeQuery("SELECT * FROM " + schema.table())) {
            Map<String, Integer> columns = columns(rows.getMetaData());
            int name = require(columns, schema.nameColumn());
            int password = require(columns, schema.passwordColumn());
            int realName = optional(columns, schema.realNameColumn());
            int salt = optional(columns, schema.saltColumn());
            int lastIp = optional(columns, schema.lastIpColumn());
            int lastLogin = optional(columns, schema.lastLoginColumn());
            int registerDate = optional(columns, schema.registerDateColumn());
            int registerIp = optional(columns, schema.registerIpColumn());
            int uuid = optional(columns, schema.uuidColumn());

            while (rows.next()) {
                String username = trim(rows.getString(name));
                if (username == null) {
                    invalid++;
                    continue;
                }
                // The real name keeps the capitalization the player registered with. AuthMe
                // sometimes stores a placeholder there, so it is only used if it is the same name.
                String real = realName < 0 ? null : trim(rows.getString(realName));
                String display = real != null && real.equalsIgnoreCase(username) ? real : username;

                String hash = convertHash(
                        trim(rows.getString(password)),
                        salt < 0 ? null : trim(rows.getString(salt)),
                        schema.hashAlgorithm());
                if (!isVerifiable(hash)) {
                    unsupported.add(display);
                }

                Instant registered = instant(registerDate < 0 ? 0 : rows.getLong(registerDate));
                Instant lastSeen = instant(lastLogin < 0 ? 0 : rows.getLong(lastLogin));
                accounts.add(new Account(
                        0,
                        uniqueId(uuid < 0 ? null : trim(rows.getString(uuid)), display),
                        display,
                        hash == null ? "" : hash,
                        registerIp < 0 ? null : trim(rows.getString(registerIp)),
                        registered == null ? now : registered,
                        lastIp < 0 ? null : trim(rows.getString(lastIp)),
                        lastSeen));
            }
        }
        return new Result(accounts, unsupported, invalid);
    }

    /**
     * Adds the tag bAuth needs to formats that do not describe themselves. Self-describing hashes
     * are kept as they are, whatever the configured algorithm, because AuthMe may hold rows from an
     * earlier algorithm.
     */
    static String convertHash(String hash, String salt, String algorithm) {
        if (hash == null || LegacyHashes.isRecognized(hash) || hash.startsWith("$argon2id$")) {
            return hash;
        }
        String lower = hash.toLowerCase(Locale.ROOT);
        return switch (algorithm == null ? "" : algorithm.toUpperCase(Locale.ROOT)) {
            case "MD5" -> isHex(lower, 32) ? LegacyHashes.MD5 + lower : hash;
            case "SHA1" -> isHex(lower, 40) ? LegacyHashes.SHA1 + lower : hash;
            case "SHA512" -> isHex(lower, 128) ? LegacyHashes.SHA512 + lower : hash;
            case "SALTEDSHA512" -> isHex(lower, 128) && salt != null && !salt.contains("$")
                    ? LegacyHashes.SALTED_SHA512 + salt + "$" + lower
                    : hash;
            default -> hash;
        };
    }

    private static boolean isVerifiable(String hash) {
        return hash != null && (LegacyHashes.isRecognized(hash) || hash.startsWith("$argon2id$"));
    }

    /** UUID from AuthMe if it has one; otherwise the one the server gives that name in offline mode. */
    private static UUID uniqueId(String stored, String name) {
        if (stored != null) {
            try {
                return UUID.fromString(stored);
            } catch (IllegalArgumentException e) {
                // Fall through to the offline UUID.
            }
        }
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    private static Instant instant(long millis) {
        return millis > 0 ? Instant.ofEpochMilli(millis) : null;
    }

    private static Map<String, Integer> columns(ResultSetMetaData meta) throws SQLException {
        Map<String, Integer> columns = new HashMap<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            columns.put(meta.getColumnLabel(i).toLowerCase(Locale.ROOT), i);
        }
        return columns;
    }

    private static int require(Map<String, Integer> columns, String column) {
        int index = optional(columns, column);
        if (index < 0) {
            throw new IllegalArgumentException("The AuthMe table has no column '" + column + "'");
        }
        return index;
    }

    private static int optional(Map<String, Integer> columns, String column) {
        if (column == null || column.isBlank()) {
            return -1;
        }
        return columns.getOrDefault(column.toLowerCase(Locale.ROOT), -1);
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean isHex(String text, int length) {
        if (text.length() != length) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (Character.digit(text.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }
}
