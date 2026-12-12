package dev.belterr.bauth.core.auth;

import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.account.AccountRepository;
import dev.belterr.bauth.core.account.PremiumMode;
import dev.belterr.bauth.core.account.TwoFactor;
import dev.belterr.bauth.core.limbo.LimboSnapshot;
import dev.belterr.bauth.core.monitor.Timings;
import dev.belterr.bauth.core.security.AttemptLimiter;
import dev.belterr.bauth.core.security.LegacyHashes;
import dev.belterr.bauth.core.storage.SplitAccountRepository;
import dev.belterr.bauth.core.security.PasswordHasher;
import dev.belterr.bauth.core.security.SecretBox;
import dev.belterr.bauth.core.security.SentCodes;
import dev.belterr.bauth.core.security.Totp;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Authentication use cases.
 *
 * <p>No method blocks the caller. Queries run on a dedicated database thread and hashes on a
 * small bounded pool, because each Argon2 hash allocates several megabytes.
 */
public final class AuthService implements AutoCloseable {

    private static final int HASH_THREADS = 2;
    private static final int HASH_QUEUE = 64;
    /** Code attempts per account, whatever the IP: knowing the password must not allow trying every code. */
    private static final int CODE_ATTEMPTS = 10;
    private static final Duration CODE_WINDOW = Duration.ofMinutes(10);
    private static final Duration TOTP_SETUP_TIME = Duration.ofMinutes(10);

    private final AccountRepository accounts;
    private final PasswordHasher hasher;
    private final AuthSettings settings;
    private final AttemptLimiter limiter;
    private final Clock clock;
    private final ThreadPoolExecutor database;
    private final ThreadPoolExecutor hashing;
    private final Timings timings = new Timings(System::nanoTime);
    /** Hashing tasks refused because the pool's queue was full. */
    private final java.util.concurrent.atomic.AtomicLong hashingRefused = new java.util.concurrent.atomic.AtomicLong();
    /** {@code null} if secrets cannot be stored: second factors that need one are unavailable. */
    private final SecretBox secrets;
    private final SecureRandom random = new SecureRandom();
    private final AttemptLimiter codeLimiter;
    /** TOTP secrets shown to a player and not yet confirmed, by normalized name. */
    private final Map<String, TotpSetup> totpSetups = new ConcurrentHashMap<>();
    private final SentCodes sentCodes = new SentCodes(random);
    /** Codes sent per IP for linking and recovery, so nobody can flood an inbox from one place. */
    private final AttemptLimiter sendLimiter;
    private volatile CodeSender codeSender;
    private volatile DomainNames domainNames;
    private volatile int maxAccountsPerEmail = 1;
    private volatile int maxAccountsPerDiscord = 1;

    public AuthService(AccountRepository accounts, PasswordHasher hasher, AuthSettings settings) {
        this(accounts, hasher, settings, null);
    }

    public AuthService(AccountRepository accounts, PasswordHasher hasher, AuthSettings settings, SecretBox secrets) {
        this(accounts, hasher, settings,
                new AttemptLimiter(settings.attemptsPerMinute(), Duration.ofMinutes(1)),
                Clock.systemUTC(), secrets);
    }

    public AuthService(
            AccountRepository accounts,
            PasswordHasher hasher,
            AuthSettings settings,
            AttemptLimiter limiter,
            Clock clock) {
        this(accounts, hasher, settings, limiter, clock, null);
    }

    public AuthService(
            AccountRepository accounts,
            PasswordHasher hasher,
            AuthSettings settings,
            AttemptLimiter limiter,
            Clock clock,
            SecretBox secrets) {
        this.accounts = accounts;
        this.secrets = secrets;
        this.codeLimiter = new AttemptLimiter(CODE_ATTEMPTS, CODE_WINDOW, () -> clock.millis() * 1_000_000L);
        this.sendLimiter = new AttemptLimiter(settings.codesPerIp(), Duration.ofMinutes(10), () -> clock.millis() * 1_000_000L);
        this.hasher = hasher;
        this.settings = settings;
        this.limiter = limiter;
        this.clock = clock;
        this.database = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(), daemon("bAuth-DB"));
        this.hashing = new ThreadPoolExecutor(
                HASH_THREADS, HASH_THREADS, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(HASH_QUEUE), daemon("bAuth-Hash"));
    }

    public AuthSettings settings() {
        return settings;
    }

    /**
     * Checks whether a Java player name matches the configured pattern. With names by join
     * address, the pattern applies to the name the player typed, without the tag.
     */
    public boolean isValidName(String name) {
        DomainNames names = domainNames;
        return settings.namePattern().matcher(names == null ? name : names.typedName(name)).matches();
    }

    /** Turns on names by join address; see {@link DomainNames}. */
    public void configureDomainNames(DomainNames names) {
        this.domainNames = names;
    }

    /** {@code null} unless names by join address are on. */
    public DomainNames domainNames() {
        return domainNames;
    }

    /** What happened to a verified premium name that joined through a premium address. */
    public enum PremiumRegistration {
        /** A new premium account without a password. */
        REGISTERED,
        /** The name got an account in the meantime: that account decides. */
        TAKEN,
        /** That Mojang account is already linked to another name. */
        LINKED_ELSEWHERE,
        TOO_MANY_ACCOUNTS
    }

    /**
     * Names by join address: Mojang verified {@code premiumId} for a name without an account,
     * joining through a premium address. Creates a premium account without a password (it cannot
     * log in with one), with the UUID the server gave the player. The login is recorded by
     * {@link #finishAutoLogin}, after the second factor if it is needed.
     */
    public CompletableFuture<PremiumRegistration> registerPremium(String name, UUID uniqueId, UUID premiumId, String ip) {
        return onDatabase(() -> {
            if (accounts.findByName(name).isPresent()) {
                return PremiumRegistration.TAKEN;
            }
            if (accounts.findByPremiumId(premiumId).isPresent()) {
                return PremiumRegistration.LINKED_ELSEWHERE;
            }
            if (overIpLimit(ip)) {
                return PremiumRegistration.TOO_MANY_ACCOUNTS;
            }
            var now = clock.instant();
            Account account = new Account(0, uniqueId, name, Account.NO_PASSWORD, ip, now, ip, now,
                    PremiumMode.PREMIUM, premiumId, null);
            return accounts.insert(account) ? PremiumRegistration.REGISTERED : PremiumRegistration.TAKEN;
        });
    }

    /**
     * A premium account whose owner changed their name on Mojang, renamed to the new one.
     *
     * @param oldName the name the account had, with its capitalization
     * @param account the account, now under the new name
     */
    public record Renamed(String oldName, Account account) { }

    /**
     * Mojang verified {@code premiumId} joining with {@code newName}, written exactly as Mojang
     * writes it, and that name has no account (or only another capitalization of it, on the same
     * account). If {@code premiumId} is linked to a premium account, that account takes the new
     * name: the player changed their name on Mojang. Accounts waiting to become premium or that
     * turned it off are not renamed, as they cannot log in without a password anyway.
     *
     * @return the renamed account, or empty if nothing was renamed
     */
    public CompletableFuture<Optional<Renamed>> followNameChange(String newName, UUID premiumId) {
        return onDatabase(() -> {
            Optional<Account> linked = accounts.findByPremiumId(premiumId);
            if (linked.isEmpty() || linked.get().premiumMode() != PremiumMode.PREMIUM
                    || linked.get().name().equals(newName)) {
                return Optional.<Renamed>empty();
            }
            Account account = linked.get();
            if (!accounts.rename(account.name(), newName)) {
                return Optional.<Renamed>empty();
            }
            return accounts.findByName(newName).map(renamed -> new Renamed(account.name(), renamed));
        });
    }

    public CompletableFuture<Optional<Account>> find(String name) {
        return onDatabase(() -> accounts.findByName(name));
    }

    public CompletableFuture<AuthResult> register(
            String name, UUID uniqueId, String password, String confirmation, String ip) {
        AuthResult invalid = checkNewPassword(password, confirmation);
        if (invalid != null) {
            return CompletableFuture.completedFuture(invalid);
        }
        if (!limiter.tryAcquire(ip)) {
            return CompletableFuture.completedFuture(AuthResult.THROTTLED);
        }
        return measured(Timings.Metric.REGISTER, () -> find(name).thenCompose(existing -> {
            if (existing.isPresent()) {
                return CompletableFuture.completedFuture(AuthResult.ALREADY_REGISTERED);
            }
            return onHashing(() -> hasher.hash(password)).thenCompose(hash -> {
                if (hash == null) {
                    return CompletableFuture.completedFuture(AuthResult.THROTTLED);
                }
                var now = clock.instant();
                Account account = new Account(0, uniqueId, name, hash, ip, now, ip, now);
                // Count and insert in the same task: there is a single database thread, so two
                // simultaneous registrations from the same IP cannot both pass the limit.
                return onDatabase(() -> {
                    if (overIpLimit(ip)) {
                        return AuthResult.TOO_MANY_ACCOUNTS;
                    }
                    return accounts.insert(account) ? AuthResult.SUCCESS : AuthResult.ALREADY_REGISTERED;
                });
            });
        }));
    }

    /**
     * Passwordless entry with a valid session: checks that the account still exists and
     * updates the last login.
     *
     * @return {@code false} if the account no longer exists
     */
    public CompletableFuture<Boolean> resume(String name, String ip) {
        return onDatabase(() -> {
            if (accounts.findByName(name).isEmpty()) {
                return false;
            }
            accounts.updateLastLogin(name, ip, clock.instant());
            return true;
        });
    }

    /** Database thread only. */
    private boolean overIpLimit(String ip) {
        int max = settings.maxAccountsPerIp();
        return max > 0 && ip != null && !settings.ipLimitExempt().contains(ip)
                && accounts.countByRegistrationIp(ip) >= max;
    }

    /** @return {@code true} if stored, {@code false} if that player already had a snapshot */
    public CompletableFuture<Boolean> saveLimbo(LimboSnapshot snapshot) {
        return onDatabase(() -> accounts.insertLimboIfAbsent(snapshot));
    }

    public CompletableFuture<Optional<LimboSnapshot>> findLimbo(UUID uniqueId) {
        return onDatabase(() -> accounts.findLimbo(uniqueId));
    }

    public CompletableFuture<Boolean> deleteLimbo(UUID uniqueId) {
        return onDatabase(() -> accounts.deleteLimbo(uniqueId));
    }

    public CompletableFuture<AuthResult> login(String name, String password, String ip) {
        if (password == null || password.length() > settings.maxPasswordLength()) {
            return CompletableFuture.completedFuture(AuthResult.WRONG_PASSWORD);
        }
        if (!limiter.tryAcquire(ip)) {
            return CompletableFuture.completedFuture(AuthResult.THROTTLED);
        }
        return measured(Timings.Metric.LOGIN, () -> find(name).thenCompose(existing -> {
            if (existing.isEmpty()) {
                return CompletableFuture.completedFuture(AuthResult.NOT_REGISTERED);
            }
            return verify(password, existing.get().passwordHash()).thenCompose(check -> {
                if (check == null) {
                    return CompletableFuture.completedFuture(AuthResult.THROTTLED);
                }
                if (!check.matches) {
                    return CompletableFuture.completedFuture(AuthResult.WRONG_PASSWORD);
                }
                Account account = existing.get();
                return onDatabase(() -> {
                    if (check.upgradedHash != null) {
                        accounts.updatePassword(name, check.upgradedHash);
                    }
                    if (needsCode(account, ip)) {
                        return AuthResult.NEEDS_CODE; // Recorded as a login only after the code.
                    }
                    if (adoptsCase(account, name)) {
                        // An imported account whose real capitalization was unknown takes the
                        // one of the player who just proved they know its password.
                        accounts.updateName(name);
                    }
                    accounts.updateLastLogin(name, ip, clock.instant());
                    return AuthResult.SUCCESS;
                });
            });
        }));
    }

    public CompletableFuture<AuthResult> changePassword(
            String name, String current, String next, String confirmation, String ip) {
        AuthResult invalid = checkNewPassword(next, confirmation);
        if (invalid != null) {
            return CompletableFuture.completedFuture(invalid);
        }
        if (current == null || current.length() > settings.maxPasswordLength()) {
            return CompletableFuture.completedFuture(AuthResult.WRONG_PASSWORD);
        }
        if (!limiter.tryAcquire(ip)) {
            return CompletableFuture.completedFuture(AuthResult.THROTTLED);
        }
        return find(name).thenCompose(existing -> {
            if (existing.isEmpty()) {
                return CompletableFuture.completedFuture(AuthResult.NOT_REGISTERED);
            }
            String stored = existing.get().passwordHash();
            return onHashing(() -> hasher.verify(current, stored) ? hasher.hash(next) : "")
                    .thenCompose(hash -> {
                        if (hash == null) {
                            return CompletableFuture.completedFuture(AuthResult.THROTTLED);
                        }
                        if (hash.isEmpty()) {
                            return CompletableFuture.completedFuture(AuthResult.WRONG_PASSWORD);
                        }
                        return onDatabase(() -> {
                            accounts.updatePassword(name, hash);
                            return AuthResult.SUCCESS;
                        });
                    });
        });
    }

    /** Changes the password without asking for the current one. Admin use only. */
    public CompletableFuture<AuthResult> setPassword(String name, String password) {
        AuthResult invalid = checkNewPassword(password, password);
        if (invalid != null) {
            return CompletableFuture.completedFuture(invalid);
        }
        return find(name).thenCompose(existing -> {
            if (existing.isEmpty()) {
                return CompletableFuture.completedFuture(AuthResult.NOT_REGISTERED);
            }
            return onHashing(() -> hasher.hash(password)).thenCompose(hash -> {
                if (hash == null) {
                    return CompletableFuture.completedFuture(AuthResult.THROTTLED);
                }
                return onDatabase(() -> {
                    accounts.updatePassword(name, hash);
                    return AuthResult.SUCCESS;
                });
            });
        });
    }

    /**
     * Saves imported accounts in one transaction. Names that already have an account are skipped,
     * never overwritten.
     *
     * @return how many were saved
     */
    public CompletableFuture<Integer> importAccounts(java.util.List<Account> imported) {
        return onDatabase(() -> accounts.insertAll(imported));
    }

    /**
     * Whether a player joining with {@code name} may use this account. With different case the
     * offline UUID would differ: it would be another player with the same account.
     *
     * <p>The exception is an imported account whose capitalization is unknown: stored in lowercase
     * and still with the other plugin's hash, so it has never logged in through bAuth. Any
     * capitalization may try its password, and the first successful login fixes it.
     */
    public static boolean nameMatches(Account account, String name) {
        return account.name().equals(name) || adoptsCase(account, name);
    }

    private static boolean adoptsCase(Account account, String name) {
        return !account.name().equals(name)
                && account.name().equalsIgnoreCase(name)
                && account.name().equals(Account.normalize(account.name()))
                && LegacyHashes.isRecognized(account.passwordHash());
    }

    /**
     * Accounts in the local SQLite file while the accounts live in a database server, or 0 if they
     * already live in the local file.
     */
    public CompletableFuture<Integer> localAccountCount() {
        return onDatabase(() -> accounts instanceof SplitAccountRepository split ? split.localAccountCount() : 0);
    }

    /**
     * Copies the accounts of the local SQLite file to the database server, skipping names that
     * already exist there. Completes with -1 if the accounts already live in the local file.
     */
    public CompletableFuture<Integer> copyLocalAccounts() {
        return onDatabase(() -> accounts instanceof SplitAccountRepository split ? split.copyLocalAccounts() : -1);
    }

    /**
     * A client that Mojang verified as {@code premiumId} is joining with this name. Completes with
     * {@code SUCCESS} if it may log in without a password: the account is premium, linked to that
     * Mojang account, and registered with exactly this capitalization.
     *
     * <p>An account still waiting to become premium answers {@code NOT_PREMIUM}: Mojang's
     * verification proves who owns the name on Mojang, not who owns this account, so the player
     * must also log in with the password; see {@link #linkPremium}.
     */
    public CompletableFuture<PremiumResult> confirmPremium(String name, UUID premiumId, String ip) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return PremiumResult.NOT_REGISTERED;
            }
            Account account = found.get();
            if (account.premiumMode() != PremiumMode.PREMIUM || !account.name().equals(name)) {
                return PremiumResult.NOT_PREMIUM;
            }
            if (!premiumId.equals(account.premiumId())) {
                // The name now belongs to another Mojang account.
                return PremiumResult.OTHER_ACCOUNT;
            }
            // The login is recorded by finishAutoLogin, after the second factor if it is needed.
            return PremiumResult.SUCCESS;
        });
    }

    /**
     * Finishes {@code /premium}: on a connection that Mojang verified as {@code premiumId}, the
     * player also logged in with the account's password. Only then is the account linked.
     *
     * @param uniqueId the UUID the player is playing with. A premium account plays with its stored
     *     UUID from then on, and an imported account may have another one stored (AuthMe's), which
     *     would leave the player's data behind: the one in use replaces it.
     */
    public CompletableFuture<PremiumResult> linkPremium(String name, UUID premiumId, UUID uniqueId) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return PremiumResult.NOT_REGISTERED;
            }
            Account account = found.get();
            if (account.premiumMode() != PremiumMode.PENDING || !account.name().equals(name)) {
                return PremiumResult.NOT_PREMIUM;
            }
            Optional<Account> other = accounts.findByPremiumId(premiumId);
            if (other.isPresent() && other.get().id() != account.id()) {
                return PremiumResult.LINKED_ELSEWHERE;
            }
            if (!uniqueId.equals(account.uniqueId())) {
                accounts.updateUniqueId(name, uniqueId);
            }
            accounts.updatePremium(name, PremiumMode.PREMIUM, premiumId);
            return PremiumResult.SUCCESS;
        });
    }
    /**
     * The player asked to become premium. The account only waits for the next join, which Mojang
     * must verify; see {@link PremiumMode#PENDING}.
     */
    public CompletableFuture<PremiumResult> requestPremium(String name) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return PremiumResult.NOT_REGISTERED;
            }
            if (found.get().premiumMode() != PremiumMode.OFFLINE) {
                return PremiumResult.UNCHANGED;
            }
            if (!found.get().hasPassword()) {
                // Becoming premium needs one password login; this account could never finish it.
                return PremiumResult.NO_PASSWORD;
            }
            accounts.updatePremium(name, PremiumMode.PENDING, found.get().premiumId());
            return PremiumResult.SUCCESS;
        });
    }

    /** The verification of an account waiting to become premium did not succeed: back to offline. */
    public CompletableFuture<PremiumResult> cancelPendingPremium(String name) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return PremiumResult.NOT_REGISTERED;
            }
            if (found.get().premiumMode() != PremiumMode.PENDING) {
                return PremiumResult.UNCHANGED;
            }
            accounts.updatePremium(name, PremiumMode.OFFLINE, found.get().premiumId());
            return PremiumResult.SUCCESS;
        });
    }

    /**
     * Turns premium off: the name joins with its password again and the Mojang link is removed.
     * Refused if the account has no password, because nobody could log in to it any more.
     */
    public CompletableFuture<PremiumResult> setOffline(String name) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return PremiumResult.NOT_REGISTERED;
            }
            Account account = found.get();
            if (account.premiumMode() == PremiumMode.OFFLINE && account.premiumId() == null) {
                return PremiumResult.UNCHANGED;
            }
            if (!account.hasPassword()) {
                return PremiumResult.NO_PASSWORD;
            }
            accounts.updatePremium(name, PremiumMode.OFFLINE, null);
            return PremiumResult.SUCCESS;
        });
    }

    /**
     * A player that Floodgate confirmed as Bedrock, with Floodgate UUID {@code bedrockId}, is
     * joining with this name. Logs them in only if the account is linked to that Bedrock player;
     * creates a passwordless linked account if the name is free.
     */
    public CompletableFuture<BedrockResult> bedrockLogin(String name, UUID bedrockId, String ip) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            var now = clock.instant();
            if (found.isEmpty()) {
                if (overIpLimit(ip)) {
                    return BedrockResult.TOO_MANY_ACCOUNTS;
                }
                Account account = new Account(0, bedrockId, name, Account.NO_PASSWORD, ip, now, ip, now,
                        PremiumMode.OFFLINE, null, bedrockId);
                // If another connection registered the name in the meantime, its owner decides.
                return accounts.insert(account) ? BedrockResult.REGISTERED : BedrockResult.NEEDS_PASSWORD;
            }
            if (bedrockId.equals(found.get().bedrockId())) {
                // The login is recorded by finishAutoLogin, after the second factor if it is needed.
                return BedrockResult.LOGGED_IN;
            }
            return BedrockResult.NEEDS_PASSWORD;
        });
    }

    /**
     * Links the account to a Bedrock player who just proved they know its password, so that player
     * joins without it from now on.
     */
    public CompletableFuture<Boolean> linkBedrock(String name, UUID bedrockId) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty() || bedrockId.equals(found.get().bedrockId())) {
                return false;
            }
            accounts.updateBedrockId(name, bedrockId);
            return true;
        });
    }

    /**
     * Ends a login without a password (premium or Bedrock): records it, or answers
     * {@code NEEDS_CODE} if the account's second factor is needed first.
     */
    public CompletableFuture<AuthResult> finishAutoLogin(String name, String ip) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return AuthResult.NOT_REGISTERED;
            }
            if (needsCode(found.get(), ip)) {
                return AuthResult.NEEDS_CODE;
            }
            accounts.updateLastLogin(name, ip, clock.instant());
            return AuthResult.SUCCESS;
        });
    }

    /**
     * A login forced by another plugin (AuthMe's {@code forceLogin}): records it if the account
     * exists. No second factor: the plugin vouches for the player.
     *
     * @return whether the account exists
     */
    public CompletableFuture<Boolean> forcedLogin(String name, String ip) {
        return onDatabase(() -> {
            if (accounts.findByName(name).isEmpty()) {
                return false;
            }
            accounts.updateLastLogin(name, ip, clock.instant());
            return true;
        });
    }

    /**
     * Whether a login from {@code ip} needs the second factor: the account has one, and the IP is
     * not the one of its last complete login (or the setting asks for it every time).
     */
    private boolean needsCode(Account account, String ip) {
        return account.twoFactor() != TwoFactor.NONE
                && (settings.twoFactorAlways() || ip == null || !ip.equals(account.lastIp()));
    }

    /**
     * Second step of a login that answered {@code NEEDS_CODE}. On success the login is recorded.
     * A code is accepted only once.
     */
    public CompletableFuture<AuthResult> verifyCode(String name, String code, String ip) {
        if (!limiter.tryAcquire(ip) || !codeLimiter.tryAcquire(Account.normalize(name))) {
            return CompletableFuture.completedFuture(AuthResult.THROTTLED);
        }
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return AuthResult.NOT_REGISTERED;
            }
            Account account = found.get();
            CodeCheck check = switch (account.twoFactor()) {
                case NONE -> CodeCheck.OK; // An admin turned it off in the meantime.
                case TOTP -> checkTotp(account, code);
                case EMAIL, DISCORD -> sentCodes.use(name, CodePurpose.LOGIN, code, clock.instant()).isPresent()
                        ? CodeCheck.OK : CodeCheck.WRONG;
            };
            return switch (check) {
                case OK -> {
                    accounts.updateLastLogin(name, ip, clock.instant());
                    yield AuthResult.SUCCESS;
                }
                case WRONG -> AuthResult.WRONG_CODE;
                case UNAVAILABLE -> AuthResult.CODE_UNAVAILABLE;
            };
        });
    }

    /** Database thread only. Marks the code's step as used if it is right. */
    private CodeCheck checkTotp(Account account, String code) {
        String secret;
        try {
            if (secrets == null) {
                return CodeCheck.UNAVAILABLE;
            }
            secret = secrets.decrypt(account.totpSecret());
        } catch (IllegalArgumentException e) {
            return CodeCheck.UNAVAILABLE;
        }
        long step = Totp.match(secret, code, clock.instant(), account.totpStep());
        if (step < 0 || !accounts.useTotpStep(account.name(), step)) {
            return CodeCheck.WRONG;
        }
        return CodeCheck.OK;
    }

    /**
     * Starts turning on an authenticator app: creates a secret for the player to add to the app. It
     * is saved only when {@link #confirmTotp} receives a code made with it.
     */
    public CompletableFuture<TotpStart> startTotp(String name) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return new TotpStart(TwoFactorResult.NOT_REGISTERED, null);
            }
            if (found.get().twoFactor() != TwoFactor.NONE) {
                return new TotpStart(TwoFactorResult.ALREADY_ON, null);
            }
            if (secrets == null) {
                return new TotpStart(TwoFactorResult.UNAVAILABLE, null);
            }
            String secret = Totp.newSecret(random);
            totpSetups.put(Account.normalize(name), new TotpSetup(secret, clock.instant().plus(TOTP_SETUP_TIME)));
            return new TotpStart(TwoFactorResult.SUCCESS, secret);
        });
    }

    /** Finishes {@link #startTotp}: the code proves the app has the secret. */
    public CompletableFuture<TwoFactorResult> confirmTotp(String name, String code) {
        String key = Account.normalize(name);
        if (!codeLimiter.tryAcquire(key)) {
            return CompletableFuture.completedFuture(TwoFactorResult.THROTTLED);
        }
        return onDatabase(() -> {
            TotpSetup setup = totpSetups.get(key);
            if (setup == null || !clock.instant().isBefore(setup.expires())) {
                totpSetups.remove(key);
                return TwoFactorResult.NO_SETUP;
            }
            long step = Totp.match(setup.secret(), code, clock.instant(), -1);
            if (step < 0) {
                return TwoFactorResult.WRONG_CODE;
            }
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return TwoFactorResult.NOT_REGISTERED;
            }
            if (found.get().twoFactor() != TwoFactor.NONE) {
                return TwoFactorResult.ALREADY_ON;
            }
            accounts.updateTwoFactor(name, TwoFactor.TOTP, secrets.encrypt(setup.secret()), step);
            totpSetups.remove(key);
            return TwoFactorResult.SUCCESS;
        });
    }

    /** Turns the second factor off; a valid code from it is needed. */
    public CompletableFuture<TwoFactorResult> disableTwoFactor(String name, String code) {
        if (!codeLimiter.tryAcquire(Account.normalize(name))) {
            return CompletableFuture.completedFuture(TwoFactorResult.THROTTLED);
        }
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return TwoFactorResult.NOT_REGISTERED;
            }
            Account account = found.get();
            if (account.twoFactor() == TwoFactor.NONE) {
                return TwoFactorResult.NOT_ON;
            }
            CodeCheck check = switch (account.twoFactor()) {
                case TOTP -> checkTotp(account, code);
                case EMAIL, DISCORD -> sentCodes.use(name, CodePurpose.DISABLE, code, clock.instant()).isPresent()
                        ? CodeCheck.OK : CodeCheck.WRONG;
                case NONE -> CodeCheck.UNAVAILABLE;
            };
            return switch (check) {
                case OK -> {
                    accounts.updateTwoFactor(name, TwoFactor.NONE, null, 0);
                    yield TwoFactorResult.SUCCESS;
                }
                case WRONG -> TwoFactorResult.WRONG_CODE;
                case UNAVAILABLE -> TwoFactorResult.UNAVAILABLE;
            };
        });
    }

    /** Turns the second factor off without a code. Admin use only, for a lost device. */
    public CompletableFuture<TwoFactorResult> adminDisableTwoFactor(String name) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return TwoFactorResult.NOT_REGISTERED;
            }
            if (found.get().twoFactor() == TwoFactor.NONE) {
                return TwoFactorResult.NOT_ON;
            }
            accounts.updateTwoFactor(name, TwoFactor.NONE, null, 0);
            return TwoFactorResult.SUCCESS;
        });
    }

    /**
     * Turns on codes by email or Discord.
     *
     * @param sender {@code null} when neither is configured
     */
    public void configureLinks(CodeSender sender, int maxPerEmail, int maxPerDiscord) {
        this.codeSender = sender;
        this.maxAccountsPerEmail = Math.max(1, maxPerEmail);
        this.maxAccountsPerDiscord = Math.max(1, maxPerDiscord);
    }

    public boolean canSend(LinkChannel channel) {
        CodeSender sender = codeSender;
        return sender != null && sender.supports(channel);
    }

    /**
     * An email address in lowercase, or {@code null} if it is not a plausible one. Line breaks and
     * other control characters are never accepted: the address goes into a mail header.
     */
    public static String normalizeEmail(String text) {
        if (text == null) {
            return null;
        }
        String email = text.strip().toLowerCase(java.util.Locale.ROOT);
        if (email.length() < 3 || email.length() > 254 || !email.matches("[^@\\s\\p{Cntrl}<>,;\"]+@[^@\\s\\p{Cntrl}<>,;\"]+\\.[^@\\s\\p{Cntrl}<>,;\"]+")) {
            return null;
        }
        return email;
    }

    /** A Discord user ID (a snowflake: digits only), or {@code null}. */
    public static String normalizeDiscordId(String text) {
        if (text == null) {
            return null;
        }
        String id = text.strip();
        return id.matches("[0-9]{15,21}") ? id : null;
    }

    private static String linked(Account account, LinkChannel channel) {
        return channel == LinkChannel.EMAIL ? account.email() : account.discordId();
    }

    /** Database thread only. */
    private int countLinked(LinkChannel channel, String target) {
        return channel == LinkChannel.EMAIL ? accounts.countByEmail(target) : accounts.countByDiscordId(target);
    }

    /** Database thread only. */
    private void setLink(String name, LinkChannel channel, String target) {
        if (channel == LinkChannel.EMAIL) {
            accounts.updateEmail(name, target);
        } else {
            accounts.updateDiscordId(name, target);
        }
    }

    /** Creates a code and sends it. Fails closed: a code that was not delivered is forgotten. */
    private CompletableFuture<LinkResult> deliver(String name, CodePurpose purpose, LinkChannel channel, String target) {
        CodeSender sender = codeSender;
        if (sender == null || !sender.supports(channel)) {
            return CompletableFuture.completedFuture(LinkResult.UNAVAILABLE);
        }
        Instant now = clock.instant();
        Optional<String> code = sentCodes.issue(name, purpose, channel, target, now);
        if (code.isEmpty()) {
            return CompletableFuture.completedFuture(
                    sentCodes.pending(name, purpose, now).isPresent() ? LinkResult.ALREADY_SENT : LinkResult.THROTTLED);
        }
        CompletableFuture<Void> sent;
        try {
            sent = sender.send(channel, target, name, code.get(), purpose);
        } catch (RuntimeException e) {
            sent = CompletableFuture.failedFuture(e);
        }
        return sent.handle((ignored, failure) -> {
            if (failure != null) {
                sentCodes.discard(name, purpose);
                return LinkResult.UNAVAILABLE;
            }
            return LinkResult.SENT;
        });
    }

    /**
     * Checks the password without logging in, before a change that needs it (for example adding
     * a way to recover the account).
     */
    public CompletableFuture<AuthResult> checkPassword(String name, String password, String ip) {
        if (password == null || password.length() > settings.maxPasswordLength()) {
            return CompletableFuture.completedFuture(AuthResult.WRONG_PASSWORD);
        }
        if (!limiter.tryAcquire(ip)) {
            return CompletableFuture.completedFuture(AuthResult.THROTTLED);
        }
        return find(name).thenCompose(existing -> {
            if (existing.isEmpty()) {
                return CompletableFuture.completedFuture(AuthResult.NOT_REGISTERED);
            }
            return verify(password, existing.get().passwordHash()).thenApply(check -> {
                if (check == null) {
                    return AuthResult.THROTTLED;
                }
                return check.matches ? AuthResult.SUCCESS : AuthResult.WRONG_PASSWORD;
            });
        });
    }

    /**
     * Starts linking an email or a Discord account: sends a code there. {@link #confirmLink} with
     * that code links it. The caller must have checked the password first.
     *
     * @param target an email address or a Discord user ID
     */
    public CompletableFuture<LinkResult> startLink(String name, LinkChannel channel, String target, String ip) {
        String clean = channel == LinkChannel.EMAIL ? normalizeEmail(target) : normalizeDiscordId(target);
        if (clean == null) {
            return CompletableFuture.completedFuture(LinkResult.INVALID_TARGET);
        }
        if (!canSend(channel)) {
            return CompletableFuture.completedFuture(LinkResult.UNAVAILABLE);
        }
        if (!sendLimiter.tryAcquire(ip)) {
            return CompletableFuture.completedFuture(LinkResult.THROTTLED);
        }
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return CompletableFuture.completedFuture(LinkResult.NOT_REGISTERED);
            }
            if (linked(found.get(), channel) != null) {
                return CompletableFuture.completedFuture(LinkResult.ALREADY_LINKED);
            }
            if (countLinked(channel, clean) >= (channel == LinkChannel.EMAIL ? maxAccountsPerEmail : maxAccountsPerDiscord)) {
                return CompletableFuture.completedFuture(LinkResult.TOO_MANY_ACCOUNTS);
            }
            return deliver(name, CodePurpose.LINK, channel, clean);
        }).thenCompose(result -> result);
    }

    /** Finishes {@link #startLink}. Completes with the channel linked, or the reason it was not. */
    public CompletableFuture<Linking> confirmLink(String name, String code) {
        if (!codeLimiter.tryAcquire(Account.normalize(name))) {
            return CompletableFuture.completedFuture(new Linking(LinkResult.THROTTLED, null));
        }
        return onDatabase(() -> {
            Instant now = clock.instant();
            boolean waiting = sentCodes.pending(name, CodePurpose.LINK, now).isPresent();
            Optional<SentCodes.Code> used = sentCodes.use(name, CodePurpose.LINK, code, now);
            if (used.isEmpty()) {
                return new Linking(waiting ? LinkResult.WRONG_CODE : LinkResult.NO_CODE, null);
            }
            LinkChannel channel = used.get().channel();
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return new Linking(LinkResult.NOT_REGISTERED, channel);
            }
            if (linked(found.get(), channel) != null) {
                return new Linking(LinkResult.ALREADY_LINKED, channel);
            }
            // Counted again: another account may have linked it in the meantime.
            int max = channel == LinkChannel.EMAIL ? maxAccountsPerEmail : maxAccountsPerDiscord;
            if (countLinked(channel, used.get().target()) >= max) {
                return new Linking(LinkResult.TOO_MANY_ACCOUNTS, channel);
            }
            setLink(name, channel, used.get().target());
            return new Linking(LinkResult.SUCCESS, channel);
        });
    }

    /**
     * Starts removing a link: sends a code to it, which {@link #confirmUnlink} needs. The caller
     * must have checked the password first.
     */
    public CompletableFuture<LinkResult> startUnlink(String name, LinkChannel channel, String ip) {
        if (!sendLimiter.tryAcquire(ip)) {
            return CompletableFuture.completedFuture(LinkResult.THROTTLED);
        }
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return CompletableFuture.completedFuture(LinkResult.NOT_REGISTERED);
            }
            String target = linked(found.get(), channel);
            if (target == null) {
                return CompletableFuture.completedFuture(LinkResult.NOT_LINKED);
            }
            return deliver(name, CodePurpose.UNLINK, channel, target);
        }).thenCompose(result -> result);
    }

    /** Finishes {@link #startUnlink}. A second factor that used that link is turned off too. */
    public CompletableFuture<Linking> confirmUnlink(String name, String code) {
        if (!codeLimiter.tryAcquire(Account.normalize(name))) {
            return CompletableFuture.completedFuture(new Linking(LinkResult.THROTTLED, null));
        }
        return onDatabase(() -> {
            Instant now = clock.instant();
            boolean waiting = sentCodes.pending(name, CodePurpose.UNLINK, now).isPresent();
            Optional<SentCodes.Code> used = sentCodes.use(name, CodePurpose.UNLINK, code, now);
            if (used.isEmpty()) {
                return new Linking(waiting ? LinkResult.WRONG_CODE : LinkResult.NO_CODE, null);
            }
            LinkChannel channel = used.get().channel();
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return new Linking(LinkResult.NOT_REGISTERED, channel);
            }
            setLink(name, channel, null);
            if (found.get().twoFactor() == channel.asTwoFactor()) {
                accounts.updateTwoFactor(name, TwoFactor.NONE, null, 0);
            }
            return new Linking(LinkResult.SUCCESS, channel);
        });
    }

    /**
     * Removes a link without a code. Admin use only, for a player who lost access to that email or
     * Discord account. A second factor that used it is turned off too, and codes already sent there
     * stop working.
     */
    public CompletableFuture<AdminUnlink> adminUnlink(String name, LinkChannel channel) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return new AdminUnlink(LinkResult.NOT_REGISTERED, false);
            }
            if (linked(found.get(), channel) == null) {
                return new AdminUnlink(LinkResult.NOT_LINKED, false);
            }
            setLink(name, channel, null);
            boolean factorOff = found.get().twoFactor() == channel.asTwoFactor();
            if (factorOff) {
                accounts.updateTwoFactor(name, TwoFactor.NONE, null, 0);
            }
            Instant now = clock.instant();
            for (CodePurpose purpose : CodePurpose.values()) {
                if (sentCodes.pending(name, purpose, now).filter(code -> code.channel() == channel).isPresent()) {
                    sentCodes.discard(name, purpose);
                }
            }
            return new AdminUnlink(LinkResult.SUCCESS, factorOff);
        });
    }

    /** Uses a linked email or Discord account as the second factor. */
    public CompletableFuture<LinkResult> useForTwoFactor(String name, LinkChannel channel) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return LinkResult.NOT_REGISTERED;
            }
            if (linked(found.get(), channel) == null) {
                return LinkResult.NOT_LINKED;
            }
            if (found.get().twoFactor() != TwoFactor.NONE) {
                return LinkResult.FACTOR_IN_USE;
            }
            if (!canSend(channel)) {
                return LinkResult.UNAVAILABLE;
            }
            accounts.updateTwoFactor(name, channel.asTwoFactor(), null, 0);
            return LinkResult.SUCCESS;
        });
    }

    /**
     * Before asking for the second factor's code: if it is sent by email or Discord, sends it,
     * unless one sent earlier is still valid. Completes with {@code SUCCESS} and no channel for an
     * authenticator app, which needs nothing sent.
     */
    public CompletableFuture<Delivery> sendLoginCode(String name) {
        return sendFactorCode(name, CodePurpose.LOGIN);
    }

    /** Sends the code {@link #disableTwoFactor} needs when the second factor is email or Discord. */
    public CompletableFuture<Delivery> sendDisableCode(String name) {
        return sendFactorCode(name, CodePurpose.DISABLE);
    }

    private CompletableFuture<Delivery> sendFactorCode(String name, CodePurpose purpose) {
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return CompletableFuture.completedFuture(new Delivery(LinkResult.NOT_REGISTERED, null));
            }
            Account account = found.get();
            LinkChannel channel = switch (account.twoFactor()) {
                case EMAIL -> LinkChannel.EMAIL;
                case DISCORD -> LinkChannel.DISCORD;
                case TOTP, NONE -> null;
            };
            if (channel == null) {
                return CompletableFuture.completedFuture(new Delivery(
                        account.twoFactor() == TwoFactor.NONE ? LinkResult.NOT_LINKED : LinkResult.SUCCESS, null));
            }
            if (sentCodes.pending(name, purpose, clock.instant()).isPresent()) {
                return CompletableFuture.completedFuture(new Delivery(LinkResult.ALREADY_SENT, channel));
            }
            String target = linked(account, channel);
            if (target == null) {
                return CompletableFuture.completedFuture(new Delivery(LinkResult.UNAVAILABLE, channel));
            }
            return deliver(name, purpose, channel, target).thenApply(result -> new Delivery(result, channel));
        }).thenCompose(result -> result);
    }

    /**
     * For a player who forgot the password: sends a recovery code to the account's second factor
     * channel, or else to its email, or else to its Discord account. Never says where.
     */
    public CompletableFuture<Delivery> startRecovery(String name, String ip) {
        Optional<SentCodes.Code> waiting = sentCodes.pending(name, CodePurpose.RECOVER, clock.instant());
        if (waiting.isPresent()) {
            // Asking again while a code is valid sends nothing, so it does not count for the IP.
            return CompletableFuture.completedFuture(new Delivery(LinkResult.ALREADY_SENT, waiting.get().channel()));
        }
        if (!sendLimiter.tryAcquire(ip)) {
            return CompletableFuture.completedFuture(new Delivery(LinkResult.THROTTLED, null));
        }
        return onDatabase(() -> {
            Optional<Account> found = accounts.findByName(name);
            if (found.isEmpty()) {
                return CompletableFuture.completedFuture(new Delivery(LinkResult.NOT_REGISTERED, null));
            }
            LinkChannel channel = recoveryChannel(found.get());
            if (channel == null) {
                return CompletableFuture.completedFuture(new Delivery(LinkResult.NOT_LINKED, null));
            }
            return deliver(name, CodePurpose.RECOVER, channel, linked(found.get(), channel))
                    .thenApply(result -> new Delivery(result, channel));
        }).thenCompose(result -> result);
    }

    /** Where a recovery code would go, or {@code null} if the account cannot be recovered. */
    public LinkChannel recoveryChannel(Account account) {
        LinkChannel factor = switch (account.twoFactor()) {
            case EMAIL -> LinkChannel.EMAIL;
            case DISCORD -> LinkChannel.DISCORD;
            default -> null;
        };
        if (factor != null && linked(account, factor) != null && canSend(factor)) {
            return factor;
        }
        for (LinkChannel channel : LinkChannel.values()) {
            if (linked(account, channel) != null && canSend(channel)) {
                return channel;
            }
        }
        return null;
    }

    /**
     * Finishes {@link #startRecovery}: sets the new password. The login is complete unless the
     * account's second factor is something else than where the code was sent (for example an
     * authenticator app): then it answers {@code NEEDS_CODE}.
     */
    public CompletableFuture<AuthResult> finishRecovery(
            String name, String code, String password, String confirmation, String ip) {
        AuthResult invalid = checkNewPassword(password, confirmation);
        if (invalid != null) {
            return CompletableFuture.completedFuture(invalid);
        }
        if (!limiter.tryAcquire(ip) || !codeLimiter.tryAcquire(Account.normalize(name))) {
            return CompletableFuture.completedFuture(AuthResult.THROTTLED);
        }
        return onDatabase(() -> sentCodes.use(name, CodePurpose.RECOVER, code, clock.instant())).thenCompose(used -> {
            if (used.isEmpty()) {
                return CompletableFuture.completedFuture(AuthResult.WRONG_CODE);
            }
            return onHashing(() -> hasher.hash(password)).thenCompose(hash -> {
                if (hash == null) {
                    return CompletableFuture.completedFuture(AuthResult.THROTTLED);
                }
                return onDatabase(() -> {
                    Optional<Account> found = accounts.findByName(name);
                    if (found.isEmpty()) {
                        return AuthResult.NOT_REGISTERED;
                    }
                    Account account = found.get();
                    // A code sent to a link that is gone since (an admin removed it, maybe on
                    // another server of the network) no longer proves anything.
                    if (!used.get().target().equals(linked(account, used.get().channel()))) {
                        return AuthResult.WRONG_CODE;
                    }
                    accounts.updatePassword(name, hash);
                    boolean factorProved = account.twoFactor() == used.get().channel().asTwoFactor();
                    if (!factorProved && needsCode(account, ip)) {
                        return AuthResult.NEEDS_CODE;
                    }
                    accounts.updateLastLogin(name, ip, clock.instant());
                    return AuthResult.SUCCESS;
                });
            });
        });
    }

    /** Every account's name, with its registered capitalization. */
    public CompletableFuture<java.util.List<String>> names() {
        return onDatabase(accounts::names);
    }

    /** Names of the accounts whose last login came from this IP. */
    public CompletableFuture<java.util.List<String>> namesByLastIp(String ip) {
        return onDatabase(() -> accounts.namesByLastIp(ip));
    }

    /**
     * Creates an account for another plugin or an admin: the password rules and the name pattern
     * apply, but not the per-IP limits, which are about players registering themselves.
     *
     * @param ip the player's IP, or {@code null} for an account created without a player
     */
    public CompletableFuture<AuthResult> adminRegister(String name, UUID uniqueId, String password, String ip) {
        if (!isValidName(name)) {
            return CompletableFuture.completedFuture(AuthResult.NOT_REGISTERED);
        }
        AuthResult invalid = checkNewPassword(password, password);
        if (invalid != null) {
            return CompletableFuture.completedFuture(invalid);
        }
        return find(name).thenCompose(existing -> {
            if (existing.isPresent()) {
                return CompletableFuture.completedFuture(AuthResult.ALREADY_REGISTERED);
            }
            return onHashing(() -> hasher.hash(password)).thenCompose(hash -> {
                if (hash == null) {
                    return CompletableFuture.completedFuture(AuthResult.THROTTLED);
                }
                var now = clock.instant();
                Account account = new Account(0, uniqueId, name, hash, ip, now, ip, null);
                return onDatabase(() -> accounts.insert(account) ? AuthResult.SUCCESS : AuthResult.ALREADY_REGISTERED);
            });
        });
    }

    /**
     * Checks a password for another plugin: no login is recorded and no IP is charged, since the
     * caller is a plugin on this server, not a player guessing.
     */
    public CompletableFuture<Boolean> verifyPassword(String name, String password) {
        if (password == null || password.length() > settings.maxPasswordLength()) {
            return CompletableFuture.completedFuture(false);
        }
        return find(name).thenCompose(existing -> existing.isEmpty()
                ? CompletableFuture.completedFuture(false)
                : verify(password, existing.get().passwordHash()).thenApply(check -> check != null && check.matches));
    }

    /** Deletes the account. Returns the account that was deleted, or empty if there was none. */
    public CompletableFuture<Optional<Account>> unregisterAccount(String name) {
        return onDatabase(() -> {
            Optional<Account> account = accounts.findByName(name);
            return account.isPresent() && accounts.delete(name) ? account : Optional.<Account>empty();
        });
    }

    /** Frees the memory of expired attempts. Should be called periodically. */
    public void cleanUp() {
        limiter.cleanUp();
        codeLimiter.cleanUp();
        sendLimiter.cleanUp();
        sentCodes.cleanUp(clock.instant());
        Instant now = clock.instant();
        totpSetups.values().removeIf(setup -> !now.isBefore(setup.expires()));
    }

    /** Stops the threads and closes the database. Waits for running tasks to finish. */
    @Override
    public void close() {
        hashing.shutdown();
        database.shutdown();
        try {
            hashing.awaitTermination(5, TimeUnit.SECONDS);
            database.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        accounts.close();
    }

    private AuthResult checkNewPassword(String password, String confirmation) {
        if (password == null || password.length() < settings.minPasswordLength()) {
            return AuthResult.PASSWORD_TOO_SHORT;
        }
        if (password.length() > settings.maxPasswordLength()) {
            return AuthResult.PASSWORD_TOO_LONG;
        }
        if (!password.equals(confirmation)) {
            return AuthResult.PASSWORD_MISMATCH;
        }
        return null;
    }

    private CompletableFuture<Check> verify(String password, String storedHash) {
        return onHashing(() -> {
            if (!hasher.verify(password, storedHash)) {
                return new Check(false, null);
            }
            return new Check(true, hasher.needsRehash(storedHash) ? hasher.hash(password) : null);
        });
    }

    private <T> CompletableFuture<T> onDatabase(Supplier<T> task) {
        return CompletableFuture.supplyAsync(timed(task, Timings.Metric.DATABASE_WAIT, Timings.Metric.DATABASE_RUN), database);
    }

    /** Runs on the hashing pool. The result is {@code null} if the pool is saturated. */
    private <T> CompletableFuture<T> onHashing(Supplier<T> task) {
        try {
            return CompletableFuture.supplyAsync(timed(task, Timings.Metric.HASHING_WAIT, Timings.Metric.HASHING_RUN), hashing);
        } catch (RejectedExecutionException e) {
            hashingRefused.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Measures the time a task waited in its queue and the time it ran. */
    private <T> Supplier<T> timed(Supplier<T> task, Timings.Metric wait, Timings.Metric run) {
        long queued = timings.now();
        return () -> {
            long started = timings.now();
            timings.record(wait, started - queued);
            try {
                return task.get();
            } finally {
                timings.recordSince(run, started);
            }
        };
    }

    /** Records the time from now until {@code result} completes, whatever the outcome. */
    private <T> CompletableFuture<T> measured(Timings.Metric metric, Supplier<CompletableFuture<T>> operation) {
        long started = timings.now();
        // The returned future completes after the time is recorded.
        return operation.get().whenComplete((value, error) -> timings.recordSince(metric, started));
    }

    /** How long the main operations took; see {@code /bauth monitor}. */
    public Timings timings() {
        return timings;
    }

    /** Tasks waiting now, and hashing tasks refused since the start because the pool was full. */
    public Load load() {
        return new Load(database.getQueue().size(), hashing.getQueue().size(), hashingRefused.get());
    }

    public record Load(int databaseQueue, int hashingQueue, long hashingRefused) {
    }

    private static ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    private record Check(boolean matches, String upgradedHash) {
    }

    private enum CodeCheck {
        OK,
        WRONG,
        UNAVAILABLE
    }

    private record TotpSetup(String secret, Instant expires) {
    }

    /** @param channel where the code went; {@code null} when nothing is sent (an authenticator app) */
    public record Delivery(LinkResult result, LinkChannel channel) {
    }

    /** @param channel the channel that was linked or unlinked, when known */
    public record Linking(LinkResult result, LinkChannel channel) {
    }

    /** @param twoFactorOff whether the second factor used that link and was turned off with it */
    public record AdminUnlink(LinkResult result, boolean twoFactorOff) {
    }

    /** @param secret the new secret, in Base32, if {@code result} is {@code SUCCESS} */
    public record TotpStart(TwoFactorResult result, String secret) {
    }
}
