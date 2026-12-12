package dev.belterr.bauth.core.auth;

import java.util.concurrent.CompletableFuture;

/** Delivers codes by email or Discord. Implemented by the platform. */
public interface CodeSender {

    boolean supports(LinkChannel channel);

    /**
     * Sends a code. Must not block the caller.
     *
     * @param target the email address or the Discord user ID
     * @return completes when the message was accepted; fails if it could not be sent
     */
    CompletableFuture<Void> send(LinkChannel channel, String target, String accountName, String code, CodePurpose purpose);
}
