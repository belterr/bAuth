package fr.xephi.authme.security.crypts;

/** AuthMe's interface for hashing methods. bAuth always hashes with Argon2id and never uses one. */
public interface EncryptionMethod {

    HashedPassword computeHash(String password, String name);

    String computeHash(String password, String salt, String name);

    boolean comparePassword(String password, HashedPassword hashedPassword, String name);

    String generateSalt();

    boolean hasSeparateSalt();
}
