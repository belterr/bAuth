package fr.xephi.authme.api.v3;

import dev.belterr.bauth.paper.compat.AuthMeBackend;
import fr.xephi.authme.AuthMe;
import fr.xephi.authme.events.LogoutEvent;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.entity.Player;

/**
 * AuthMe's API, answered by bAuth. Like AuthMe's, the methods that return a value wait for the
 * database on the calling thread.
 */
public class AuthMeApi {

    private static volatile AuthMeApi instance;

    private final AuthMe plugin;
    private final AuthMeBackend backend;

    AuthMeApi(AuthMe plugin, AuthMeBackend backend) {
        this.plugin = plugin;
        this.backend = backend;
    }

    static void install(AuthMeApi api) {
        instance = api;
    }

    /** The API, or {@code null} while the bridge is not enabled. */
    public static AuthMeApi getInstance() {
        return instance;
    }

    public AuthMe getPlugin() {
        return plugin;
    }

    public String getPluginVersion() {
        return AuthMe.getPluginVersion();
    }

    public boolean isAuthenticated(Player player) {
        return backend.isAuthenticated(player);
    }

    /** Citizens and similar plugins mark their NPCs with this metadata. */
    public boolean isNpc(Player player) {
        return player.hasMetadata("NPC");
    }

    /** Always {@code false}: bAuth has no names exempt from logging in. */
    public boolean isUnrestricted(Player player) {
        return false;
    }

    /** Always {@code null}: bAuth does not store where players logged out. */
    public Location getLastLocation(Player player) {
        return null;
    }

    public Optional<AuthMePlayer> getPlayerInfo(String playerName) {
        return backend.account(playerName).map(AuthMePlayerImpl::new);
    }

    public String getLastIp(String playerName) {
        return backend.account(playerName).map(AuthMeBackend.Info::lastIp).orElse(null);
    }

    public List<String> getNamesByIp(String address) {
        return backend.namesByLastIp(address).stream().map(name -> name.toLowerCase(Locale.ROOT)).toList();
    }

    /** @deprecated as in AuthMe: use {@link #getLastLoginTime}. */
    @Deprecated
    public Date getLastLogin(String playerName) {
        Instant last = getLastLoginTime(playerName);
        return last == null ? null : Date.from(last);
    }

    public Instant getLastLoginTime(String playerName) {
        return backend.account(playerName).map(AuthMeBackend.Info::lastLoginAt).orElse(null);
    }

    public boolean isRegistered(String playerName) {
        return backend.isRegistered(playerName);
    }

    public boolean checkPassword(String playerName, String passwordToCheck) {
        return backend.checkPassword(playerName, passwordToCheck);
    }

    public boolean registerPlayer(String playerName, String password) {
        return backend.register(playerName, password);
    }

    public void forceLogin(Player player) {
        backend.forceLogin(player);
    }

    /** Not supported: bAuth's proxy plugin vouches for logins itself. Does nothing. */
    public void forceLoginFromProxy(String playerName) {
        plugin.getSLF4JLogger().warn("forceLoginFromProxy({}) is not supported: use bAuth's network mode", playerName);
    }

    /** Ends the session and disconnects the player: bAuth has no logged-out state in the world. */
    public void forceLogout(Player player) {
        if (backend.isAuthenticated(player)) {
            player.getScheduler().run(plugin, task -> new LogoutEvent(player).callEvent(), null);
            backend.forceLogout(player);
        }
    }

    public void forceRegister(Player player, String password, boolean autoLogin) {
        backend.forceRegister(player, password, autoLogin);
    }

    public void forceRegister(Player player, String password) {
        forceRegister(player, password, true);
    }

    public void forceUnregister(Player player) {
        backend.unregister(player.getName());
    }

    public void forceUnregister(String name) {
        backend.unregister(name);
    }

    public void changePassword(String name, String newPassword) {
        backend.changePassword(name, newPassword);
    }

    /** Names in lowercase, as AuthMe stores them. */
    public List<String> getRegisteredNames() {
        return backend.names().stream().map(name -> name.toLowerCase(Locale.ROOT)).toList();
    }

    public List<String> getRegisteredRealNames() {
        return backend.names();
    }

    /** Always {@code "--"}: bAuth has no GeoIP database. */
    public String getCountryCode(String ip) {
        return "--";
    }

    /** Always {@code "N/A"}: bAuth has no GeoIP database. */
    public String getCountryName(String ip) {
        return "N/A";
    }
}
