package fm;

import fm.role.Administration;
import fm.role.Identity;
import fm.role.Management;
import fm.role.Reading;
import fm.role.Streaming;
import fm.role.Writing;
import fm.internal.HttpFlexemarkets;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;


/**
 * A connection to Flexemarkets.
 *
 * <p>An interface rather than a class, so that anything built on this SDK can
 * be tested without a server. That is not a hypothetical: the first consumer to
 * try — a trading robot moved onto this SDK — could compile against it and not
 * test against it, because {@code connect()} opens a real socket and there was
 * no seam to substitute. A published SDK that cannot be faked pushes every one
 * of its consumers towards integration tests they will not write.
 *
 * <p>Obtain one with {@link #connect}. The returned object owns a connection
 * and must be closed.
 *
 * <p><b>Returned collections are immutable.</b> Callers who need to modify one
 * should copy it. This holds for every implementation, including test fakes, so
 * a mutation bug surfaces in a unit test rather than against a live server.
 *
 * <p><b>A composition, not a list.</b> Everything this can do belongs to one of
 * {@link Identity}, {@link Reading}, {@link Writing}, {@link Management},
 * {@link Administration} or {@link Streaming}, and every one of those methods
 * is abstract. So holding this type means all of it works — which is what it
 * did not mean before, when half the interface was a default that threw and a
 * caller had no way to tell which half.
 *
 * <p>Declare the narrowest role that does the job. A settlement report takes
 * {@code Reading}; a study takes {@code Reading} and {@code Management}; only
 * something that genuinely needs everything takes {@code Flexemarkets}. The
 * signature then says what the code can do to a live marketplace, and a fake
 * only has to model the roles it is standing in for.
 */
public interface Flexemarkets
        extends Identity, Reading, Writing, Management, Administration, Streaming, AutoCloseable {

    /**
     * Connect and authenticate. The caller owns the result and must close it.
     *
     * <p>The endpoint is {@linkplain Endpoints#resolve resolved} first -- a
     * bare marketplace id or a file holding one becomes the endpoint it
     * denotes -- and a registered {@link FlexemarketsProvider} is then offered
     * the result. Resolving first is what lets a provider's endpoint be
     * supplied the same ways any other can, including from a file; asking
     * about the argument as typed meant only a literal could ever be claimed.
     *
     * <p>Nothing is registered by default and the fallback is HTTP, so ordinary
     * use is unchanged -- including when a provider is present but does not
     * recognise the endpoint.
     *
     * @param credential        a password, a token, {@code refresh:} and a refresh
     *                          token, or a path to a credential file holding one
     * @param endpoint          a URL, a bare marketplace id, or a file holding
     *                          either; see {@link Endpoints#resolve}
     * @param clientDescription how this client identifies itself to the server,
     *                          and what appears against its connection
     * @return an open connection, which the caller must close
     * @throws IOException if the endpoint cannot be resolved or the connection
     *                     cannot be established
     */
    static Flexemarkets connect(String credential, String endpoint, String clientDescription)
            throws IOException {
        String resolved = Endpoints.resolve(endpoint);

        FlexemarketsProvider provider = Providers.forEndpoint(resolved);
        if (null != provider) {
            return provider.connect(credential, resolved, clientDescription);
        }
        return HttpFlexemarkets.open(credential, endpoint, clientDescription, false, null);
    }

    /**
     * Connect, choosing how {@link fm.role.Writing#sendLimit} and
     * {@link fm.role.Writing#sendCancel} send this client's orders for its whole
     * life: {@link OrderRoute#SOCKET}, as the plain connect does, or
     * {@link OrderRoute#REST}, batches over REST for a caller that cannot hold a
     * socket open.
     *
     * <p>A provider that claims the endpoint is handed the plain connect: the
     * route is a property of the HTTP client.
     *
     * @param credential        a password, a token, {@code refresh:} and a refresh
     *                          token, or a path to a credential file holding one
     * @param endpoint          a URL, a bare marketplace id, or a file holding
     *                          either; see {@link Endpoints#resolve}
     * @param clientDescription how this client identifies itself to the server
     * @param orderRoute        how sent orders go; null for the socket
     * @return an open connection, which the caller must close
     * @throws IOException if the endpoint cannot be resolved or the connection
     *                     cannot be established
     */
    static Flexemarkets connect(String credential, String endpoint, String clientDescription,
                                OrderRoute orderRoute) throws IOException {
        String resolved = Endpoints.resolve(endpoint);

        FlexemarketsProvider provider = Providers.forEndpoint(resolved);
        if (null != provider) {
            return provider.connect(credential, resolved, clientDescription);
        }
        return HttpFlexemarkets.open(credential, endpoint, clientDescription, false, null, orderRoute);
    }

    /**
     * Connect, tracing the exchange and/or acting as another account.
     *
     * <p>Both are operator concerns rather than programming ones, which is why
     * they are a separate overload and not options on every call: {@code
     * capture} writes each request and response to stdout while a human works
     * out what the server actually said, and {@code impersonateAccount} makes
     * an administrator's calls answer for that account instead of their own.
     * The server refuses impersonation for anyone else, so this is a request,
     * not a grant. Since fm-server 4.7 it also asks for the administrator's
     * password again, for a fifteen-minute token sent beside the account: the
     * connection gets one at connect and renews it as it runs, so impersonating
     * needs a credential file with a password, not a token. The token is asked
     * for writing as well as reading, which fm-server wants for a change made
     * as the account.
     *
     * <p>A provider that claims the endpoint is handed the plain connect: these
     * two are properties of the HTTP exchange, and a provider that does not
     * speak HTTP has nothing to apply them to.
     *
     * @param credential         a password, a token, {@code refresh:} and a refresh
     *                           token, or a path to a credential file holding one
     * @param endpoint           a URL, a bare marketplace id, or a file holding
     *                           either; see {@link Endpoints#resolve}
     * @param clientDescription  how this client identifies itself to the server
     * @param capture            whether to write each request and response to
     *                           stdout
     * @param impersonateAccount the account an administrator wishes to act as,
     *                           or null to act as themselves
     * @return an open connection, which the caller must close
     * @throws IOException if the endpoint cannot be resolved or the connection
     *                     cannot be established
     */
    static Flexemarkets connect(String credential, String endpoint, String clientDescription,
                                boolean capture, String impersonateAccount) throws IOException {
        String resolved = Endpoints.resolve(endpoint);

        FlexemarketsProvider provider = Providers.forEndpoint(resolved);
        if (null != provider) {
            return provider.connect(credential, resolved, clientDescription);
        }

        return HttpFlexemarkets.open(credential, endpoint, clientDescription,
                                     capture, impersonateAccount);
    }

    /**
     * Connect with a sign-in the caller keeps, renewing it through
     * {@code refreshTokens} -- at connect, and each time the access token runs
     * out -- so a refresh token saved outside the process is never presented
     * twice. See {@link RefreshTokens}.
     *
     * <p>Always over HTTP: a provider that claims the endpoint has no refresh
     * token to renew. A name of its own, not a {@code connect} overload:
     * {@code connect(null, endpoint, description)} would not know which it
     * meant.
     *
     * @param refreshTokens     where the refresh token is kept
     * @param endpoint          a URL, a bare marketplace id, or a file holding
     *                          either; see {@link Endpoints#resolve}
     * @param clientDescription how this client identifies itself to the server
     * @return an open connection, which the caller must close
     * @throws IOException if the endpoint cannot be resolved, the connection
     *                     cannot be established, or {@code refreshTokens} fails
     */
    static Flexemarkets connectKept(RefreshTokens refreshTokens, String endpoint, String clientDescription)
            throws IOException {
        return HttpFlexemarkets.open(refreshTokens, endpoint, clientDescription);
    }

    /**
     * {@link #connectKept(RefreshTokens, String, String)}, acting as another
     * account, as {@link #connect(String, String, String, boolean, String)}
     * does with a password.
     *
     * <p>fm-server issues an impersonation token only for the administrator's
     * password, asked again, and a kept sign-in holds none: so it is given
     * here. The connection keeps it in memory to ask for a token at connect
     * and again as each one lapses, and sends it nowhere but
     * {@code POST /api/v1/impersonation}. Refused at connect when an account
     * is named and the password is blank.
     *
     * @param refreshTokens      where the refresh token is kept
     * @param endpoint           a URL, a bare marketplace id, or a file holding
     *                           either; see {@link Endpoints#resolve}
     * @param clientDescription  how this client identifies itself to the server
     * @param impersonateAccount the account an administrator wishes to act as,
     *                           or null to act as themselves
     * @param password           the administrator's password, for the
     *                           impersonation token; may be null when
     *                           {@code impersonateAccount} is
     * @return an open connection, which the caller must close
     * @throws IOException if the endpoint cannot be resolved, the connection
     *                     cannot be established, or {@code refreshTokens} fails
     */
    static Flexemarkets connectKept(RefreshTokens refreshTokens, String endpoint, String clientDescription,
                                    String impersonateAccount, String password) throws IOException {
        return HttpFlexemarkets.open(refreshTokens, endpoint, clientDescription, impersonateAccount, password);
    }

    /** Releases the connection. Overridden to drop {@code AutoCloseable}'s checked exception. */
    @Override
    void close();
}
