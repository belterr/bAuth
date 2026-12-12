package dev.belterr.bauth.core.security;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;

/**
 * Verifies password hashes written by other authentication plugins, so imported accounts can log
 * in with their original password. They are only ever verified, never created: after a successful
 * login the hash is replaced with Argon2id.
 *
 * <p>Formats that describe themselves are stored as the other plugin wrote them:
 *
 * <ul>
 *   <li>{@code $SHA$salt$hash}: AuthMe SHA256, {@code sha256(sha256(password) + salt)} in hex.
 *   <li>{@code pbkdf2_sha256$rounds$salt$HEX}: AuthMe PBKDF2, 64-byte key in uppercase hex.
 *   <li>{@code pbkdf2_sha256$rounds$salt$base64}: AuthMe PBKDF2_DJANGO, 32-byte key.
 *   <li>{@code pbkdf2$rounds$base64salt$base64}: AuthMe PBKDF2_BASE64.
 *   <li>{@code $2a$}, {@code $2b$}, {@code $2y$}: BCrypt.
 *   <li>{@code $argon2i$}: AuthMe ARGON2 (Argon2id is handled by {@link Argon2idHasher}).
 * </ul>
 *
 * <p>A bare hex digest does not say which algorithm made it, so the importer, which knows it from
 * the other plugin's configuration, adds a tag: {@code $md5$hex}, {@code $sha1$hex},
 * {@code $sha512$hex} and {@code $sha512-salted$salt$hex} (AuthMe SALTEDSHA512, salt in its own
 * column).
 */
public final class LegacyHashes {

    public static final String MD5 = "$md5$";
    public static final String SHA1 = "$sha1$";
    public static final String SHA512 = "$sha512$";
    public static final String SALTED_SHA512 = "$sha512-salted$";

    /** Higher values are refused: verifying must not let a stored row tie up a thread for minutes. */
    private static final int MAX_PBKDF2_ROUNDS = 1_000_000;
    private static final int MAX_ARGON2_MEMORY_KIB = 1024 * 1024;
    private static final int MAX_ARGON2_ITERATIONS = 32;

    private LegacyHashes() {
    }

    /** Whether the hash is in one of the formats this class can verify. */
    public static boolean isRecognized(String encoded) {
        if (encoded == null) {
            return false;
        }
        return encoded.startsWith("$SHA$")
                || encoded.startsWith("pbkdf2_sha256$")
                || encoded.startsWith("pbkdf2$")
                || isBcrypt(encoded)
                || encoded.startsWith("$argon2i$")
                || encoded.startsWith(MD5)
                || encoded.startsWith(SHA1)
                || encoded.startsWith(SHA512)
                || encoded.startsWith(SALTED_SHA512);
    }

    /** Returns {@code false} for a wrong password and for any format it does not recognize. */
    public static boolean verify(String password, String encoded) {
        if (password == null || encoded == null) {
            return false;
        }
        try {
            if (encoded.startsWith("$SHA$")) {
                return authMeSha256(password, encoded);
            }
            if (encoded.startsWith("pbkdf2_sha256$")) {
                return pbkdf2Sha256(password, encoded);
            }
            if (encoded.startsWith("pbkdf2$")) {
                return pbkdf2Base64(password, encoded);
            }
            if (isBcrypt(encoded)) {
                return OpenBSDBCrypt.checkPassword(encoded, password.toCharArray());
            }
            if (encoded.startsWith("$argon2i$")) {
                return argon2i(password, encoded);
            }
            if (encoded.startsWith(MD5)) {
                return digestEquals(hex("MD5", password), encoded.substring(MD5.length()));
            }
            if (encoded.startsWith(SHA1)) {
                return digestEquals(hex("SHA-1", password), encoded.substring(SHA1.length()));
            }
            if (encoded.startsWith(SHA512)) {
                return digestEquals(hex("SHA-512", password), encoded.substring(SHA512.length()));
            }
            if (encoded.startsWith(SALTED_SHA512)) {
                String[] parts = encoded.substring(SALTED_SHA512.length()).split("\\$", -1);
                return parts.length == 2 && digestEquals(hex("SHA-512", password + parts[0]), parts[1]);
            }
        } catch (IllegalArgumentException e) {
            // Malformed row: treat it as a wrong password.
            return false;
        }
        return false;
    }

    private static boolean isBcrypt(String encoded) {
        return encoded.length() == 60
                && (encoded.startsWith("$2a$") || encoded.startsWith("$2b$") || encoded.startsWith("$2y$"));
    }

    private static boolean authMeSha256(String password, String encoded) {
        String[] parts = encoded.split("\\$", -1);
        // ["", "SHA", salt, hash]
        if (parts.length != 4) {
            return false;
        }
        String expected = hex("SHA-256", hex("SHA-256", password) + parts[2]);
        return digestEquals(expected, parts[3]);
    }

    private static boolean pbkdf2Sha256(String password, String encoded) {
        String[] parts = encoded.split("\\$", -1);
        if (parts.length != 4) {
            return false;
        }
        int rounds = rounds(parts[1]);
        String key = parts[3];
        if (key.length() == 128 && isHex(key)) {
            // AuthMe PBKDF2: UTF-8 password, salt as text, 64-byte key.
            byte[] expected = HexFormat.of().parseHex(key.toLowerCase(Locale.ROOT));
            return MessageDigest.isEqual(
                    pbkdf2(password, StandardCharsets.UTF_8, parts[2].getBytes(StandardCharsets.UTF_8), rounds,
                            expected.length),
                    expected);
        }
        // AuthMe PBKDF2_DJANGO: ASCII password and salt, 32-byte key in base64.
        byte[] expected = Base64.getDecoder().decode(key);
        return MessageDigest.isEqual(
                pbkdf2(password, StandardCharsets.US_ASCII, parts[2].getBytes(StandardCharsets.US_ASCII), rounds,
                        expected.length),
                expected);
    }

    private static boolean pbkdf2Base64(String password, String encoded) {
        String[] parts = encoded.split("\\$", -1);
        if (parts.length != 4) {
            return false;
        }
        int rounds = rounds(parts[1]);
        byte[] salt = Base64.getDecoder().decode(parts[2]);
        byte[] expected = Base64.getDecoder().decode(parts[3]);
        return MessageDigest.isEqual(
                pbkdf2(password, StandardCharsets.UTF_8, salt, rounds, expected.length), expected);
    }

    private static int rounds(String text) {
        int rounds = Integer.parseInt(text);
        if (rounds < 1 || rounds > MAX_PBKDF2_ROUNDS) {
            throw new IllegalArgumentException("rounds out of range");
        }
        return rounds;
    }

    private static byte[] pbkdf2(String password, Charset charset, byte[] salt, int rounds, int length) {
        if (length < 16 || length > 128) {
            throw new IllegalArgumentException("key length out of range");
        }
        PKCS5S2ParametersGenerator generator = new PKCS5S2ParametersGenerator(new SHA256Digest());
        generator.init(password.getBytes(charset), salt, rounds);
        return ((KeyParameter) generator.generateDerivedMacParameters(length * 8)).getKey();
    }

    private static boolean argon2i(String password, String encoded) {
        String[] parts = encoded.split("\\$", -1);
        // ["", "argon2i", "v=19", "m=..,t=..,p=..", salt, hash]
        if (parts.length != 6 || !parts[2].equals("v=19")) {
            return false;
        }
        int memory = 0;
        int iterations = 0;
        int parallelism = 0;
        for (String parameter : parts[3].split(",")) {
            String[] pair = parameter.split("=", 2);
            if (pair.length != 2) {
                return false;
            }
            int value = Integer.parseInt(pair[1]);
            switch (pair[0]) {
                case "m" -> memory = value;
                case "t" -> iterations = value;
                case "p" -> parallelism = value;
                default -> {
                    return false;
                }
            }
        }
        if (memory < 8 || memory > MAX_ARGON2_MEMORY_KIB || iterations < 1 || iterations > MAX_ARGON2_ITERATIONS
                || parallelism < 1 || parallelism > 16) {
            return false;
        }
        byte[] salt = Base64.getDecoder().decode(parts[4]);
        byte[] expected = Base64.getDecoder().decode(parts[5]);
        if (expected.length < 16 || expected.length > 128) {
            return false;
        }
        Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_i)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(memory)
                .withIterations(iterations)
                .withParallelism(parallelism)
                .withSalt(salt)
                .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(parameters);
        byte[] actual = new byte[expected.length];
        generator.generateBytes(password.toCharArray(), actual);
        return MessageDigest.isEqual(actual, expected);
    }

    /** Lowercase hex digest of the UTF-8 bytes. */
    private static String hex(String algorithm, String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is not available", e);
        }
    }

    /** Constant-time, case-insensitive comparison of two hex strings. */
    private static boolean digestEquals(String expected, String stored) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),
                stored.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean isHex(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.digit(text.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }
}
