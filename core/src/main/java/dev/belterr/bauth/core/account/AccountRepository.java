package dev.belterr.bauth.core.account;

import dev.belterr.bauth.core.limbo.LimboSnapshot;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Account store.
 *
 * <p>Calls block. Callers must run them off the server threads.
 */
public interface AccountRepository extends AutoCloseable {

    Optional<Account> findByName(String name);

    /** The account linked to a Mojang premium account. */
    Optional<Account> findByPremiumId(UUID premiumId);

    /**
     * Saves a new account.
     *
     * @return {@code false} if an account with that name already existed
     */
    boolean insert(Account account);

    /**
     * Saves many new accounts in one transaction, skipping names that already exist.
     *
     * @return how many were saved
     */
    int insertAll(List<Account> accounts);

    /** Accounts registered from that IP. */
    int countByRegistrationIp(String ip);

    /** Every account's name, with the capitalization it was registered with. */
    List<String> names();

    /** Names of the accounts whose last login came from this IP. */
    List<String> namesByLastIp(String ip);

    /**
     * Stores a limbo snapshot only if that player has none yet: a second join without a session
     * has an already emptied inventory and must never overwrite the good copy.
     *
     * @return {@code true} if it was stored, {@code false} if one already existed
     */
    boolean insertLimboIfAbsent(LimboSnapshot snapshot);

    Optional<LimboSnapshot> findLimbo(UUID uniqueId);

    boolean deleteLimbo(UUID uniqueId);

    void updatePassword(String name, String passwordHash);

    /** Changes the stored capitalization of a name; the normalized name stays the same. */
    void updateName(String name);

    /**
     * Gives an account another name, keeping everything else (premium name changes).
     *
     * @return {@code false} if there is no account with the old name, or the new name already has one
     */
    boolean rename(String oldName, String newName);

    /** Changes the UUID the player of this account plays with. */
    void updateUniqueId(String name, UUID uniqueId);

    void updateLastLogin(String name, String ip, Instant when);

    /**
     * Changes the premium mode and the linked Mojang UUID ({@code null} to unlink).
     *
     * @throws dev.belterr.bauth.core.storage.StorageException also if that Mojang UUID is already linked
     *     to another account
     */
    void updatePremium(String name, PremiumMode mode, UUID premiumId);

    /** Links the account to a Bedrock player ({@code null} to unlink). */
    void updateBedrockId(String name, UUID bedrockId);

    /** Sets the second factor, with the encrypted TOTP secret and its last used step. */
    void updateTwoFactor(String name, TwoFactor twoFactor, String totpSecret, long totpStep);

    /**
     * Records a TOTP step as used, only if it is newer than the stored one.
     *
     * @return {@code false} if that step or a newer one was already used
     */
    boolean useTotpStep(String name, long step);

    /** Links an email, already in lowercase ({@code null} to unlink). */
    void updateEmail(String name, String email);

    /** Links a Discord user ID ({@code null} to unlink). */
    void updateDiscordId(String name, String discordId);

    int countByEmail(String email);

    int countByDiscordId(String discordId);

    /** @return {@code true} if an account was deleted */
    boolean delete(String name);

    @Override
    void close();
}
