package dev.belterr.bauth.core.security;

/**
 * Hashes with the current algorithm and also accepts the formats of {@link LegacyHashes}. A legacy
 * hash always needs a rehash, so the next successful login replaces it with the current one.
 */
public final class UpgradingHasher implements PasswordHasher {

    private final PasswordHasher current;

    public UpgradingHasher(PasswordHasher current) {
        this.current = current;
    }

    @Override
    public String hash(String password) {
        return current.hash(password);
    }

    @Override
    public boolean verify(String password, String encodedHash) {
        if (LegacyHashes.isRecognized(encodedHash)) {
            return LegacyHashes.verify(password, encodedHash);
        }
        return current.verify(password, encodedHash);
    }

    @Override
    public boolean needsRehash(String encodedHash) {
        return LegacyHashes.isRecognized(encodedHash) || current.needsRehash(encodedHash);
    }
}
