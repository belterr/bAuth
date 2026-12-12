package dev.belterr.bauth.core.premium;

import java.util.Locale;
import java.util.UUID;

/**
 * The UUID an account created as premium plays with ({@code premium.uuid-type}). It is chosen
 * once, when the account is created, and stored with it: the account keeps it after a change of
 * this setting and after a premium name change. Accounts created with a password keep the UUID the
 * server gave them, even if they later turn premium on.
 */
public enum UuidType {
    /** The UUID the server gives the name in offline mode, as for any other player. */
    OFFLINE,
    /** The Mojang account's own UUID, as on a server in online mode. */
    MOJANG,
    /** A new random UUID. */
    RANDOM;

    /**
     * @param offline the UUID the server gave the name
     * @param mojang the verified Mojang account's UUID
     */
    public UUID forNewAccount(UUID offline, UUID mojang) {
        return switch (this) {
            case OFFLINE -> offline;
            case MOJANG -> mojang;
            case RANDOM -> UUID.randomUUID();
        };
    }

    /**
     * @param value {@code offline}, {@code mojang} or {@code random}, in any capitalization
     * @throws IllegalArgumentException for any other value
     */
    public static UuidType parse(String value) {
        if (value != null) {
            for (UuidType type : values()) {
                if (type.name().equals(value.strip().toUpperCase(Locale.ROOT))) {
                    return type;
                }
            }
        }
        throw new IllegalArgumentException("premium.uuid-type must be offline, mojang or random, not \"" + value + "\"");
    }
}
