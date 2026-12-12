package dev.belterr.bauth.core.network;

import dev.belterr.bauth.core.network.NetworkTokens.Claims;
import dev.belterr.bauth.core.network.NetworkTokens.Purpose;
import java.util.Optional;
import java.util.UUID;

/**
 * Messages from one backend to the others (through Redis), signed with the network key: an account
 * was deleted, or its password replaced. They carry the account's name and the sender's id, never
 * a secret. A server ignores its own, and each message counts once.
 */
public final class BackendMessages {

    /** What happened to the account. */
    public enum Kind {
        DELETED(Purpose.ACCOUNT_DELETED),
        PASSWORD_REPLACED(Purpose.PASSWORD_REPLACED);

        final Purpose purpose;

        Kind(Purpose purpose) {
            this.purpose = purpose;
        }
    }

    public record Message(Kind kind, String name) {
    }

    /** Why a message was not accepted. */
    public enum Refusal {
        /** Sent by this server. Not a problem. */
        OWN,
        /** Not signed with this key, malformed, or too old. */
        INVALID,
        /** Seen before: someone repeated it. */
        REPEATED
    }

    /** Either a message or why it was refused. */
    public record Received(Message message, Refusal refusal) {
    }

    /** The accounts' UUIDs are not needed by the receivers, which go by name. */
    private static final UUID NONE = new UUID(0, 0);

    private final NetworkTokens tokens;
    private final Nonces nonces;
    private final String origin;

    /** @param origin this server's id, random at each start */
    public BackendMessages(NetworkTokens tokens, Nonces nonces, String origin) {
        if (origin.isEmpty()) {
            throw new IllegalArgumentException("origin cannot be empty");
        }
        this.tokens = tokens;
        this.nonces = nonces;
        this.origin = origin;
    }

    public String encode(Kind kind, String name) {
        return tokens.sign(kind.purpose, name, NONE, origin);
    }

    public Received decode(String text) {
        for (Kind kind : Kind.values()) {
            Optional<Claims> claims = tokens.verify(text, kind.purpose);
            if (claims.isPresent()) {
                if (claims.get().detail().equals(origin)) {
                    return new Received(null, Refusal.OWN);
                }
                if (!nonces.firstTime(claims.get().nonce())) {
                    return new Received(null, Refusal.REPEATED);
                }
                return new Received(new Message(kind, claims.get().name()), null);
            }
        }
        return new Received(null, Refusal.INVALID);
    }

    public void cleanUp() {
        nonces.cleanUp();
    }
}
