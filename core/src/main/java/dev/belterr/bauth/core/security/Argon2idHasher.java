package dev.belterr.bauth.core.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

/**
 * Argon2id with output in PHC format:
 * {@code $argon2id$v=19$m=19456,t=2,p=1$<salt>$<hash>}.
 *
 * <p>The default parameters are the minimum recommended by OWASP.
 */
public final class Argon2idHasher implements PasswordHasher {

    private static final String PREFIX = "$argon2id$";
    private static final int VERSION = Argon2Parameters.ARGON2_VERSION_13;
    private static final int SALT_LENGTH = 16;
    private static final int HASH_LENGTH = 32;
    // Limits when reading a stored hash, so a corrupt value cannot exhaust memory.
    private static final int MAX_MEMORY_KIB = 1 << 20;
    private static final int MAX_ITERATIONS = 16;
    private static final int MAX_PARALLELISM = 16;

    private final int memoryKib;
    private final int iterations;
    private final int parallelism;
    private final SecureRandom random = new SecureRandom();

    public Argon2idHasher() {
        this(19_456, 2, 1);
    }

    public Argon2idHasher(int memoryKib, int iterations, int parallelism) {
        this.memoryKib = memoryKib;
        this.iterations = iterations;
        this.parallelism = parallelism;
    }

    @Override
    public String hash(String password) {
        byte[] salt = new byte[SALT_LENGTH];
        random.nextBytes(salt);
        byte[] hash = compute(password, salt, memoryKib, iterations, parallelism, HASH_LENGTH);
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        return PREFIX + "v=" + VERSION + "$m=" + memoryKib + ",t=" + iterations + ",p=" + parallelism
                + "$" + encoder.encodeToString(salt) + "$" + encoder.encodeToString(hash);
    }

    @Override
    public boolean verify(String password, String encodedHash) {
        Parsed parsed = Parsed.parse(encodedHash);
        if (parsed == null) {
            return false;
        }
        byte[] actual = compute(
                password, parsed.salt, parsed.memoryKib, parsed.iterations, parsed.parallelism,
                parsed.hash.length);
        // Constant-time comparison.
        return MessageDigest.isEqual(actual, parsed.hash);
    }

    @Override
    public boolean needsRehash(String encodedHash) {
        Parsed parsed = Parsed.parse(encodedHash);
        return parsed == null
                || parsed.memoryKib != memoryKib
                || parsed.iterations != iterations
                || parsed.parallelism != parallelism;
    }

    private static byte[] compute(
            String password, byte[] salt, int memoryKib, int iterations, int parallelism, int length) {
        Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(VERSION)
                .withMemoryAsKB(memoryKib)
                .withIterations(iterations)
                .withParallelism(parallelism)
                .withSalt(salt)
                .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(parameters);
        byte[] output = new byte[length];
        generator.generateBytes(password.getBytes(StandardCharsets.UTF_8), output);
        return output;
    }

    private record Parsed(int memoryKib, int iterations, int parallelism, byte[] salt, byte[] hash) {

        static Parsed parse(String encoded) {
            if (encoded == null || !encoded.startsWith(PREFIX)) {
                return null;
            }
            // ["", "argon2id", "v=19", "m=..,t=..,p=..", salt, hash]
            String[] parts = encoded.split("\\$");
            if (parts.length != 6 || !parts[2].equals("v=" + VERSION)) {
                return null;
            }
            try {
                int memory = 0;
                int iterations = 0;
                int parallelism = 0;
                for (String parameter : parts[3].split(",")) {
                    String[] pair = parameter.split("=", 2);
                    if (pair.length != 2) {
                        return null;
                    }
                    int value = Integer.parseInt(pair[1]);
                    switch (pair[0]) {
                        case "m" -> memory = value;
                        case "t" -> iterations = value;
                        case "p" -> parallelism = value;
                        default -> {
                            return null;
                        }
                    }
                }
                if (memory < 8 || memory > MAX_MEMORY_KIB
                        || iterations < 1 || iterations > MAX_ITERATIONS
                        || parallelism < 1 || parallelism > MAX_PARALLELISM) {
                    return null;
                }
                Base64.Decoder decoder = Base64.getDecoder();
                byte[] salt = decoder.decode(parts[4]);
                byte[] hash = decoder.decode(parts[5]);
                if (salt.length < 8 || hash.length < 16) {
                    return null;
                }
                return new Parsed(memory, iterations, parallelism, salt, hash);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }
}
