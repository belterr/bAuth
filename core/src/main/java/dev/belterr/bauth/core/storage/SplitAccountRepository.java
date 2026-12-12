package dev.belterr.bauth.core.storage;

import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.account.AccountRepository;
import dev.belterr.bauth.core.account.PremiumMode;
import dev.belterr.bauth.core.limbo.LimboSnapshot;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Accounts in one store and limbo snapshots in another: accounts in a shared database, snapshots
 * in the local SQLite file of the server whose player data they belong to.
 *
 * <p>With a shared database, a snapshot written by one server must never be restored by another,
 * and the local file keeps the guarantee that a committed snapshot survives a power loss.
 */
public final class SplitAccountRepository implements AccountRepository {

    private final AccountRepository accounts;
    private final SqliteAccountRepository limbo;

    public SplitAccountRepository(AccountRepository accounts, SqliteAccountRepository limbo) {
        this.accounts = accounts;
        this.limbo = limbo;
    }

    @Override
    public Optional<Account> findByName(String name) {
        return accounts.findByName(name);
    }

    @Override
    public Optional<Account> findByPremiumId(UUID premiumId) {
        return accounts.findByPremiumId(premiumId);
    }

    @Override
    public boolean insert(Account account) {
        return accounts.insert(account);
    }

    @Override
    public int insertAll(List<Account> list) {
        return accounts.insertAll(list);
    }

    @Override
    public int countByRegistrationIp(String ip) {
        return accounts.countByRegistrationIp(ip);
    }

    @Override
    public List<String> names() {
        return accounts.names();
    }

    @Override
    public List<String> namesByLastIp(String ip) {
        return accounts.namesByLastIp(ip);
    }

    @Override
    public boolean insertLimboIfAbsent(LimboSnapshot snapshot) {
        return limbo.insertLimboIfAbsent(snapshot);
    }

    @Override
    public Optional<LimboSnapshot> findLimbo(UUID uniqueId) {
        return limbo.findLimbo(uniqueId);
    }

    @Override
    public boolean deleteLimbo(UUID uniqueId) {
        return limbo.deleteLimbo(uniqueId);
    }

    @Override
    public void updatePassword(String name, String passwordHash) {
        accounts.updatePassword(name, passwordHash);
    }

    @Override
    public void updateName(String name) {
        accounts.updateName(name);
    }

    @Override
    public boolean rename(String oldName, String newName) {
        return accounts.rename(oldName, newName);
    }

    @Override
    public void updateUniqueId(String name, UUID uniqueId) {
        accounts.updateUniqueId(name, uniqueId);
    }

    /**
     * Accounts left in the local file, for example from before switching to a database server.
     * They are not used, so anyone could register those names in the shared database.
     */
    public int localAccountCount() {
        return limbo.count();
    }

    /**
     * Copies the accounts of the local file to the shared database, skipping names that already
     * exist there.
     *
     * @return how many were copied
     */
    public int copyLocalAccounts() {
        return accounts.insertAll(limbo.findAll());
    }

    @Override
    public void updateLastLogin(String name, String ip, Instant when) {
        accounts.updateLastLogin(name, ip, when);
    }

    @Override
    public void updatePremium(String name, PremiumMode mode, UUID premiumId) {
        accounts.updatePremium(name, mode, premiumId);
    }

    @Override
    public void updateBedrockId(String name, UUID bedrockId) {
        accounts.updateBedrockId(name, bedrockId);
    }

    @Override
    public void updateTwoFactor(String name, dev.belterr.bauth.core.account.TwoFactor twoFactor, String totpSecret,
            long totpStep) {
        accounts.updateTwoFactor(name, twoFactor, totpSecret, totpStep);
    }

    @Override
    public boolean useTotpStep(String name, long step) {
        return accounts.useTotpStep(name, step);
    }

    @Override
    public void updateEmail(String name, String email) {
        accounts.updateEmail(name, email);
    }

    @Override
    public void updateDiscordId(String name, String discordId) {
        accounts.updateDiscordId(name, discordId);
    }

    @Override
    public int countByEmail(String email) {
        return accounts.countByEmail(email);
    }

    @Override
    public int countByDiscordId(String discordId) {
        return accounts.countByDiscordId(discordId);
    }

    @Override
    public boolean delete(String name) {
        return accounts.delete(name);
    }

    @Override
    public void close() {
        try {
            accounts.close();
        } finally {
            limbo.close();
        }
    }
}
