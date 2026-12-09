package fm;

import java.io.IOException;

/**
 * Where a connection's refresh token is kept, for a caller that keeps it
 * outside the process: a sign-in saved in a file, shared by every run of a
 * command-line tool.
 *
 * <p>fm-server takes a refresh token once and answers with the next; one
 * presented twice ends every token renewed from it. A connection given only a
 * refresh token holds the next one in memory, so a second process starting
 * from the same saved token would end the sign-in. With this the caller does
 * the three steps together, under whatever lock its storage needs: read the
 * kept refresh token, {@linkplain Exchange#renew exchange} it, and save the one
 * the server hands back.
 *
 * <p>The connection calls {@link #renew} when it connects and each time its
 * access token runs out. The caller must call {@code exchange.renew} exactly
 * once in it.
 *
 * <pre>{@code
 * Flexemarkets fm = Flexemarkets.connectKept(exchange -> {
 *     try (var held = loginFile.lock()) {
 *         loginFile.saveRefreshToken(exchange.renew(loginFile.refreshToken()));
 *     }
 * }, endpoint, "my tool");
 * }</pre>
 */
@FunctionalInterface
public interface RefreshTokens {

    /**
     * Renew the sign-in: read the kept refresh token, pass it to
     * {@code exchange}, and keep the one it returns in its place.
     *
     * @param exchange presents a refresh token to the server, once
     * @throws IOException if the kept token cannot be read or the next saved
     */
    void renew(Exchange exchange) throws IOException;

    /** Presents a refresh token to the server. */
    @FunctionalInterface
    interface Exchange {

        /**
         * Present {@code refreshToken}, spending it, and answer the refresh
         * token to present next time.
         *
         * @param refreshToken the kept refresh token
         * @return the next refresh token, to keep in its place
         * @throws IOException never from the SDK: declared so a caller's
         *                     lambda can let its own storage's through
         */
        String renew(String refreshToken) throws IOException;
    }
}
