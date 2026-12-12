package dev.belterr.bauth.api;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * What other plugins may know about an account. Fields may be added in later versions.
 *
 * @param name the name with the capitalization it was registered with
 * @param uniqueId the UUID the server uses for this player (the offline UUID, also for premium)
 * @param registeredAt when the account was created
 * @param lastLoginAt the last login, if any
 * @param premium whether premium login is on: the player joins verified by Mojang, without a password
 * @param bedrock whether the account is linked to a Bedrock player
 * @param twoFactor whether a second factor is asked at logins from a new IP
 * @param emailLinked whether an email address is linked (the address itself is not shown)
 * @param discordLinked whether a Discord account is linked (the ID itself is not shown)
 */
public record AccountInfo(
        String name,
        UUID uniqueId,
        Instant registeredAt,
        Optional<Instant> lastLoginAt,
        boolean premium,
        boolean bedrock,
        boolean twoFactor,
        boolean emailLinked,
        boolean discordLinked) {
}
