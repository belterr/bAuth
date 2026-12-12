package dev.belterr.bauth.paper.premium;

import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.paper.hook.BedrockDetector;
import dev.belterr.bauth.paper.network.NetworkMode;
import java.net.SocketAddress;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;

/**
 * Logins without a password: a premium account that Mojang verified on this connection, or a
 * Bedrock player that Floodgate confirmed and whose account is linked to them. Used by both modes.
 */
public final class AutoLogin {

    /** What to do with a connection before asking for a password. */
    public enum Outcome {
        /** Ask for the password as usual. */
        NONE,
        PREMIUM,
        /** Names by join address: a new premium account was created for a verified name. */
        PREMIUM_REGISTERED,
        BEDROCK,
        /** A new passwordless account was created for a Bedrock player. */
        BEDROCK_REGISTERED,
        /** A Bedrock player could not get an account: too many from their IP. */
        TOO_MANY_ACCOUNTS,
        /**
         * Logged in on another server of the network, as the bAuth proxy plugin vouched: no
         * password and no second factor, which that login already passed.
         */
        NETWORK
    }

    private final AuthService service;
    /** {@code null} when premium logins are disabled. */
    private final PremiumLogins premium;
    private final BedrockDetector bedrock;
    private final boolean bedrockAutoLogin;
    /** {@code null} outside network mode. */
    private final NetworkMode network;
    private final Logger logger;

    public AutoLogin(AuthService service, PremiumLogins premium, BedrockDetector bedrock, boolean bedrockAutoLogin,
            NetworkMode network, Logger logger) {
        this.service = service;
        this.network = network;
        this.premium = premium;
        this.bedrock = bedrock;
        this.bedrockAutoLogin = bedrockAutoLogin;
        this.logger = logger;
    }

    /**
     * What to do with a connection before asking for a password.
     *
     * @param needsCode the login without a password still needs the account's second factor; it
     *     is not recorded until the code is accepted
     */
    public record Check(Outcome outcome, boolean needsCode) {
        static final Check NONE = new Check(Outcome.NONE, false);
    }

    public CompletableFuture<Check> check(SocketAddress key, String name, UUID uniqueId, String ip) {
        if (network != null && network.consume(name, ip)) {
            // The account must still exist: it could have been deleted since that login.
            return service.find(name).thenApply(account -> account.isPresent() ? new Check(Outcome.NETWORK, false) : Check.NONE);
        }
        CompletableFuture<Outcome> outcome;
        if (premium != null && premium.isVerified(key, name)) {
            outcome = CompletableFuture.completedFuture(
                    premium.wasRegistered(key, name) ? Outcome.PREMIUM_REGISTERED : Outcome.PREMIUM);
        } else if (!bedrockAutoLogin || !bedrock.isBedrock(uniqueId)) {
            return CompletableFuture.completedFuture(Check.NONE);
        } else {
            outcome = service.bedrockLogin(name, uniqueId, ip).thenApply(result -> switch (result) {
                case LOGGED_IN -> Outcome.BEDROCK;
                case REGISTERED -> Outcome.BEDROCK_REGISTERED;
                case TOO_MANY_ACCOUNTS -> Outcome.TOO_MANY_ACCOUNTS;
                case NEEDS_PASSWORD -> Outcome.NONE;
            });
        }
        return outcome.thenCompose(found -> {
            if (found == Outcome.NONE || found == Outcome.TOO_MANY_ACCOUNTS) {
                return CompletableFuture.completedFuture(new Check(found, false));
            }
            // Records the login, unless the second factor is needed first.
            return service.finishAutoLogin(name, ip).thenApply(result -> switch (result) {
                case SUCCESS -> new Check(found, false);
                case NEEDS_CODE -> new Check(found, true);
                default -> Check.NONE; // Deleted in the meantime: ask for the password as usual.
            });
        });
    }

    /**
     * Whether this connection may resume a session. Not when Mojang verified it for an account
     * waiting to become premium: only a password login links it, so the password is asked.
     */
    public boolean mayResume(SocketAddress key, String name) {
        return premium == null || !premium.awaitsPassword(key, name);
    }

    /** Message shown on reaching the world, or {@code null}. */
    public static String messageKey(Outcome outcome) {
        return switch (outcome) {
            case PREMIUM -> "premium.logged-in";
            case PREMIUM_REGISTERED -> "premium.registered";
            case BEDROCK -> "bedrock.logged-in";
            case BEDROCK_REGISTERED -> "bedrock.registered";
            default -> null;
        };
    }

    public static String describe(Outcome outcome) {
        return switch (outcome) {
            case PREMIUM -> "logged in as premium";
            case PREMIUM_REGISTERED -> "registered as premium";
            case BEDROCK -> "logged in as a Bedrock player";
            case BEDROCK_REGISTERED -> "registered as a Bedrock player";
            case NETWORK -> "joined, logged in on the network";
            default -> outcome.name();
        };
    }

    /**
     * After a password login on this connection, links what it proved: an account waiting to
     * become premium, if Mojang verified this connection, or a Bedrock player confirmed by
     * Floodgate. Never fails: problems are logged and the player stays logged in.
     *
     * @return completes with the message for the player, or {@code null}
     */
    public CompletableFuture<String> afterPasswordLogin(SocketAddress key, String name, UUID uniqueId) {
        CompletableFuture<String> link;
        if (premium != null) {
            link = premium.afterPasswordLogin(key, name, uniqueId);
        } else {
            link = CompletableFuture.completedFuture(null);
        }
        return link.thenCompose(message -> {
            if (message != null || !bedrockAutoLogin || !bedrock.isBedrock(uniqueId)) {
                return CompletableFuture.completedFuture(message);
            }
            return service.linkBedrock(name, uniqueId).thenApply(linked -> {
                if (linked) {
                    logger.info("{} is now linked to their Bedrock player and joins without a password", name);
                    return "bedrock.linked";
                }
                return null;
            });
        }).exceptionally(failure -> {
            logger.error("Could not link the account {} after its login", name, failure);
            return null;
        });
    }
}