package fr.xephi.authme.security.crypts;

/** A hash and its salt, as AuthMe's API shows it. bAuth never hands out hashes; kept for signatures. */
public class HashedPassword {

    private final String hash;
    private final String salt;

    public HashedPassword(String hash, String salt) {
        this.hash = hash;
        this.salt = salt;
    }

    public HashedPassword(String hash) {
        this(hash, null);
    }

    public String getHash() {
        return hash;
    }

    public String getSalt() {
        return salt;
    }
}
