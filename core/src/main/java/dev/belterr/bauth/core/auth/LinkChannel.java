package dev.belterr.bauth.core.auth;

import dev.belterr.bauth.core.account.TwoFactor;

/** Where codes can be sent: a linked email or a linked Discord account. */
public enum LinkChannel {
    EMAIL,
    DISCORD;

    public TwoFactor asTwoFactor() {
        return this == EMAIL ? TwoFactor.EMAIL : TwoFactor.DISCORD;
    }
}
