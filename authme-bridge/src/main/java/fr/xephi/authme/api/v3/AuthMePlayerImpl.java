package fr.xephi.authme.api.v3;

import dev.belterr.bauth.paper.compat.AuthMeBackend;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** {@link AuthMePlayer} over a bAuth account. */
class AuthMePlayerImpl implements AuthMePlayer {

    private final AuthMeBackend.Info info;

    AuthMePlayerImpl(AuthMeBackend.Info info) {
        this.info = info;
    }

    @Override
    public String getName() {
        return info.name();
    }

    @Override
    public Optional<UUID> getUuid() {
        return Optional.ofNullable(info.uniqueId());
    }

    @Override
    public Optional<String> getEmail() {
        return Optional.empty();
    }

    @Override
    public Instant getRegistrationDate() {
        return info.registeredAt();
    }

    @Override
    public Optional<String> getRegistrationIpAddress() {
        return Optional.ofNullable(info.registrationIp());
    }

    @Override
    public Optional<Instant> getLastLoginDate() {
        return Optional.ofNullable(info.lastLoginAt());
    }

    @Override
    public Optional<String> getLastLoginIpAddress() {
        return Optional.ofNullable(info.lastIp());
    }
}
