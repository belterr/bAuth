package fr.xephi.authme.api.v3;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** An account, as AuthMe's API shows it. */
public interface AuthMePlayer {

    String getName();

    Optional<UUID> getUuid();

    /** Always empty: bAuth does not share email addresses with other plugins. */
    Optional<String> getEmail();

    Instant getRegistrationDate();

    Optional<String> getRegistrationIpAddress();

    Optional<Instant> getLastLoginDate();

    Optional<String> getLastLoginIpAddress();
}
