package dev.belterr.bauth.core.auth;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Names by join address: a player who joins through one of the premium addresses must be verified
 * by Mojang and keeps their name (plus the premium tag, if any); everyone else joins as offline,
 * with the offline tag added to the name they typed. So an offline player can never take the name
 * of a premium one: "Notch" through the offline address is "Notch+".
 *
 * <p>The address is the one the client says it typed (the handshake's host), which the client
 * chooses freely. That is safe because every join ends verified by Mojang or tagged as offline.
 *
 * @param premiumHosts patterns of premium addresses, matched against the whole address in lowercase
 * @param premiumTag added to premium names; may be empty
 * @param offlineTag added to offline names; never empty
 * @param prefix whether the tags go before the name instead of after it
 */
public record DomainNames(List<Pattern> premiumHosts, String premiumTag, String offlineTag, boolean prefix) {

    /** Mojang names are at most 16 characters, and the server refuses longer ones. */
    public static final int MAX_NAME = 16;
    private static final Pattern PREMIUM_TAG = Pattern.compile("[A-Za-z0-9_]{0,4}");
    /** One character Mojang names never have, so no premium name can look like an offline one. */
    private static final Pattern OFFLINE_TAG = Pattern.compile("(?=.*[+-])[A-Za-z0-9_+-]{1,4}");

    public DomainNames {
        premiumHosts = List.copyOf(premiumHosts);
        if (premiumHosts.isEmpty()) {
            throw new IllegalArgumentException("the list of premium addresses is empty");
        }
        if (!PREMIUM_TAG.matcher(premiumTag).matches()) {
            throw new IllegalArgumentException("the premium tag must be up to 4 letters, digits or _");
        }
        if (!OFFLINE_TAG.matcher(offlineTag).matches()) {
            throw new IllegalArgumentException(
                    "the offline tag must be 1 to 4 letters, digits, _, + or -, with at least one + or -");
        }
    }

    /**
     * The address as compared: up to the first NUL (Forge and others add data after it), without
     * a final dot, in lowercase.
     */
    public static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        int nul = host.indexOf('\0');
        String cut = nul >= 0 ? host.substring(0, nul) : host;
        if (cut.endsWith(".")) {
            cut = cut.substring(0, cut.length() - 1);
        }
        return cut.toLowerCase(Locale.ROOT);
    }

    public boolean isPremiumHost(String host) {
        String normalized = normalizeHost(host);
        return premiumHosts.stream().anyMatch(pattern -> pattern.matcher(normalized).matches());
    }

    /** The name a player joins with, or {@code null} if it would be longer than 16 characters. */
    public String joinName(String typed, boolean premium) {
        String tag = premium ? premiumTag : offlineTag;
        String name = prefix ? tag + typed : typed + tag;
        return name.length() > MAX_NAME ? null : name;
    }

    /**
     * The name without its tag, to check it against the name rules. A name without either tag is
     * returned as it is.
     */
    public String typedName(String joinName) {
        for (String tag : new String[] {offlineTag, premiumTag}) {
            if (tag.isEmpty() || joinName.length() <= tag.length()) {
                continue;
            }
            if (prefix && joinName.startsWith(tag)) {
                return joinName.substring(tag.length());
            }
            if (!prefix && joinName.endsWith(tag)) {
                return joinName.substring(0, joinName.length() - tag.length());
            }
        }
        return joinName;
    }
}
