package dev.belterr.bauth.core.security;

/** Computes and verifies password hashes. */
public interface PasswordHasher {

    /** Returns the hash in a format that includes algorithm, parameters and salt. */
    String hash(String password);

    /** Verifies a password against a hash. Returns {@code false} if the format is not recognized. */
    boolean verify(String password, String encodedHash);

    /** Whether the hash was computed with parameters different from the current ones. */
    boolean needsRehash(String encodedHash);
}
