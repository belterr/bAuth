package dev.belterr.bauth.core.auth;

import dev.belterr.bauth.core.account.Account;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Authenticated connections, in memory.
 *
 * <p>The key identifies a connection, not a player: two connections with the same name share the
 * offline UUID, so the UUID cannot tell them apart.
 */
public final class AuthSessions {

    private final Map<Object, String> nameByConnection = new ConcurrentHashMap<>();
    private final Map<String, Object> connectionByName = new ConcurrentHashMap<>();

    /**
     * Marks a connection as authenticated.
     *
     * @return {@code false} if another connection is already authenticated with that name
     */
    public synchronized boolean authenticate(Object connection, String name) {
        String normalized = Account.normalize(name);
        Object holder = connectionByName.get(normalized);
        if (holder != null && !holder.equals(connection)) {
            return false;
        }
        connectionByName.put(normalized, connection);
        nameByConnection.put(connection, normalized);
        return true;
    }

    public boolean isAuthenticated(Object connection) {
        return nameByConnection.containsKey(connection);
    }

    /** Whether that connection is authenticated with exactly that name. */
    public boolean isAuthenticated(Object connection, String name) {
        return Account.normalize(name).equals(nameByConnection.get(connection));
    }

    /** Whether any connection is authenticated with that name. */
    public boolean isNameAuthenticated(String name) {
        return connectionByName.containsKey(Account.normalize(name));
    }

    /** @return the normalized name the connection was authenticated with, or {@code null} */
    public synchronized String remove(Object connection) {
        String name = nameByConnection.remove(connection);
        if (name != null) {
            connectionByName.remove(name, connection);
        }
        return name;
    }

    /** Logs out whoever is authenticated with that name. */
    public synchronized void removeByName(String name) {
        Object connection = connectionByName.remove(Account.normalize(name));
        if (connection != null) {
            nameByConnection.remove(connection);
        }
    }
}
