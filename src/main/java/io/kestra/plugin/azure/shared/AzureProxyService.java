package io.kestra.plugin.azure.shared;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.netty.NettyAsyncHttpClientBuilder;
import com.azure.core.http.policy.ExponentialBackoff;
import com.azure.core.http.policy.RequestRetryCondition;
import com.azure.core.http.policy.RetryPolicy;
import com.azure.core.http.policy.RetryStrategy;
import com.azure.core.util.Configuration;
import com.azure.core.util.Context;
import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.runners.RunContext;
import io.netty.handler.proxy.ProxyConnectException;
import okhttp3.Authenticator;
import okhttp3.Credentials;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Mono;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.transport.ProxyProvider;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.Optional;

/**
 * Converts a Kestra {@link ProxyConfiguration} to the proxy settings of the Azure SDK (Netty) and of the legacy Azure Batch SDK (OkHttp).
 * The deprecated {@code CredentialBuilderBase.proxyOptions(..)} is not used because it drops the proxy credentials.
 */
public final class AzureProxyService {
    private static final String PROXY_AUTHORIZATION = "Proxy-Authorization";

    /**
     * Hosts that never go through the proxy: the managed-identity token endpoints are only reachable from the machine itself
     * (IMDS at 169.254.169.254, App Service / Arc at localhost). Reactor Netty matches this regex against the host string of the target address,
     * which is the literal as written in the URL, so IP literals and {@code localhost} match without any DNS lookup.
     */
    static final String NON_PROXY_HOSTS = "169\\.254\\.169\\.254|localhost|127\\.0\\.0\\.1|\\[?::1\\]?|0:0:0:0:0:0:0:1";

    private AzureProxyService() {
    }

    /**
     * Dedicated pool for proxied clients: the global {@code HttpResources} never disposes its pools, which are keyed by proxy settings including the password.
     */
    private static final class ProxyConnectionProvider {
        private static final ConnectionProvider INSTANCE = proxyPoolBuilder("kestra-azure-proxy", Duration.ofSeconds(60), Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(5)).build();
    }

    /**
     * Single place for the pool settings, so tests exercise the production configuration with shorter timings.
     */
    static ConnectionProvider.Builder proxyPoolBuilder(String name, Duration maxIdle, Duration evictEvery, Duration inactiveCheck, Duration inactiveAfter) {
        return ConnectionProvider.builder(name)
            // same limit as the global HttpResources provider used before (the builder default is much lower)
            .maxConnections(500)
            .maxIdleTime(maxIdle)
            // without it idle connections are only evicted on the next acquire, so a pool that is never used again would never become empty
            .evictInBackground(evictEvery)
            .disposeInactivePoolsInBackground(inactiveCheck, inactiveAfter);
    }

    public record ResolvedProxy(Proxy.Type type, String host, int port, String username, String password) {
        public boolean hasCredentials() {
            return StringUtils.isNotEmpty(username) && StringUtils.isNotEmpty(password);
        }

        @Override
        public String toString() {
            return type + " " + host + ":" + port;
        }
    }

    /**
     * Renders the configuration, or returns empty when there is no proxy to apply (no configuration or no address).
     */
    public static Optional<ResolvedProxy> resolve(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return Optional.empty();
        }

        var rHost = StringUtils.strip(runContext.render(proxy.getAddress()).as(String.class).orElse(null));
        if (StringUtils.isBlank(rHost)) {
            return Optional.empty();
        }
        validateAddress(rHost);

        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (rType == Proxy.Type.DIRECT) {
            throw new IllegalArgumentException("proxy.type must be HTTP or SOCKS when proxy.address is set, but it is DIRECT (the default): set `type: HTTP` or `type: SOCKS`");
        }

        var rPort = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set"));

        var rUsername = runContext.render(proxy.getUsername()).as(String.class).orElse(null);
        var rPassword = runContext.render(proxy.getPassword()).as(String.class).orElse(null);
        var resolved = new ResolvedProxy(rType, rHost, rPort, rUsername, rPassword);

        if (StringUtils.isNotEmpty(rUsername) != StringUtils.isNotEmpty(rPassword)) {
            runContext.logger().warn("proxy.username and proxy.password must be set together, no proxy credentials will be sent");
        }
        runContext.logger().info("Using proxy {}", resolved);
        return Optional.of(resolved);
    }

    /**
     * Rejects anything but a bare host name or IP, so credentials typed in the address are never logged or echoed.
     * A single {@code :} is rejected as a {@code host:port} (an IPv6 literal always has at least two), the port belongs in {@code proxy.port}.
     * The messages must not repeat the value.
     */
    private static void validateAddress(String address) {
        if (StringUtils.containsAny(address, '@', '/') || StringUtils.containsWhitespace(address)) {
            throw new IllegalArgumentException("proxy.address must be a host name or IP only: set the credentials in proxy.username and proxy.password");
        }
        if (StringUtils.countMatches(address, ':') == 1) {
            throw new IllegalArgumentException("proxy.address must not contain a port: set it in proxy.port");
        }
    }

    /**
     * Retry policy for the Entra ID token calls: same backoff as the azure-identity default, except that a refused proxy password is not retried.
     * <p>
     * Use it on every {@code ClientSecretCredentialBuilder} / {@code ClientCertificateCredentialBuilder} that receives the proxied {@link HttpClient}.
     * Do not use it on a {@code DefaultAzureCredentialBuilder}, where it would replace the IMDS retry strategy.
     */
    public static RetryPolicy credentialRetryPolicy() {
        return new RetryPolicy(new ProxyAuthAwareRetryStrategy());
    }

    /**
     * Refuses to retry when a {@link ProxyAuthenticationException} is in the cause chain, and otherwise behaves exactly like a default {@link ExponentialBackoff}.
     * <p>
     * Meant for service clients whose own pipeline retries the token call, e.g.
     * {@code new RetryPolicy(new AzureProxyService.ProxyAuthAwareRetryStrategy(), "Retry-After", ChronoUnit.SECONDS)} for Azure Resource Manager.
     */
    public static final class ProxyAuthAwareRetryStrategy implements RetryStrategy {
        private final ExponentialBackoff delegate = new ExponentialBackoff();

        @Override
        public int getMaxRetries() {
            return delegate.getMaxRetries();
        }

        @Override
        public Duration calculateRetryDelay(int retryAttempts) {
            return delegate.calculateRetryDelay(retryAttempts);
        }

        @Override
        public Duration calculateRetryDelay(RequestRetryCondition condition) {
            return delegate.calculateRetryDelay(condition);
        }

        @Override
        public boolean shouldRetryCondition(RequestRetryCondition condition) {
            for (var cause = condition.getThrowable(); cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
                if (cause instanceof ProxyAuthenticationException) {
                    return false;
                }
            }
            return delegate.shouldRetryCondition(condition);
        }
    }

    public static Optional<HttpClient> httpClient(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        return resolve(runContext, proxy).map(AzureProxyService::httpClient);
    }

    /**
     * The proxy is configured on the Reactor Netty client rather than through {@code NettyAsyncHttpClientBuilder.proxy(ProxyOptions)}:
     * Netty's own proxy handler sends the Basic credentials on the first CONNECT, whereas the Azure handler waits for a 407
     * and then breaks plain-http targets and costs an extra round trip on every new connection.
     */
    public static HttpClient httpClient(ResolvedProxy proxy) {
        return httpClient(proxy, ProxyConnectionProvider.INSTANCE);
    }

    static HttpClient httpClient(ResolvedProxy proxy, ConnectionProvider connectionProvider) {
        var type = proxy.type() == Proxy.Type.SOCKS ? ProxyProvider.Proxy.SOCKS5 : ProxyProvider.Proxy.HTTP;
        var reactorClient = reactor.netty.http.client.HttpClient.create(connectionProvider)
            .proxy(spec -> {
                var builder = spec.type(type).host(proxy.host()).port(proxy.port()).nonProxyHosts(NON_PROXY_HOSTS);
                if (proxy.hasCredentials()) {
                    builder.username(proxy.username()).password(ignored -> proxy.password());
                }
            });
        // NONE disables the builder's global proxy lookup (HTTP(S)_PROXY, system properties) that would override the explicit proxy
        var azureClient = new NettyAsyncHttpClientBuilder(reactorClient).configuration(Configuration.NONE).build();
        return new ProxyAuthFailFastClient(azureClient, proxy);
    }

    public static Proxy okHttpProxy(ResolvedProxy proxy) {
        if (proxy.type() == Proxy.Type.SOCKS && proxy.hasCredentials()) {
            throw new IllegalArgumentException("Azure Batch does not support a SOCKS proxy with credentials: use an HTTP proxy or remove proxy.username and proxy.password");
        }
        return new Proxy(proxy.type(), new InetSocketAddress(proxy.host(), proxy.port()));
    }

    /**
     * Answers a 407 with Basic credentials, and gives up (returns {@code null}) when the request already carried them, so wrong credentials do not loop.
     */
    public static Optional<Authenticator> okHttpAuthenticator(ResolvedProxy proxy) {
        if (!proxy.hasCredentials()) {
            return Optional.empty();
        }
        var credentials = Credentials.basic(proxy.username(), proxy.password());
        return Optional.of((route, response) -> response.request().header(PROXY_AUTHORIZATION) != null ?
            null :
            response.request().newBuilder().header(PROXY_AUTHORIZATION, credentials).build());
    }

    /**
     * Raised when the proxy refuses the credentials; a refused password will not get better on a retry.
     * The storage pipeline does not retry it because it has no IOException cause, and the identity pipeline
     * because {@link #credentialRetryPolicy()} refuses it explicitly.
     */
    public static final class ProxyAuthenticationException extends RuntimeException {
        private ProxyAuthenticationException(ResolvedProxy proxy) {
            super("Proxy authentication failed (407) at " + proxy.host() + ":" + proxy.port() + ": check proxy.username and proxy.password");
        }
    }

    private static final class ProxyAuthFailFastClient implements HttpClient {
        private final HttpClient delegate;
        private final ResolvedProxy proxy;
        private volatile boolean refused;

        private ProxyAuthFailFastClient(HttpClient delegate, ResolvedProxy proxy) {
            this.delegate = delegate;
            this.proxy = proxy;
        }

        @Override
        public Mono<HttpResponse> send(HttpRequest request) {
            return refused ? Mono.error(new ProxyAuthenticationException(proxy)) : delegate.send(request).onErrorMap(this::translate);
        }

        @Override
        public Mono<HttpResponse> send(HttpRequest request, Context context) {
            return refused ? Mono.error(new ProxyAuthenticationException(proxy)) : delegate.send(request, context).onErrorMap(this::translate);
        }

        @Override
        public HttpResponse sendSync(HttpRequest request, Context context) {
            if (refused) {
                throw new ProxyAuthenticationException(proxy);
            }
            try {
                return delegate.sendSync(request, context);
            } catch (RuntimeException e) {
                throw (RuntimeException) translate(e);
            }
        }

        private Throwable translate(Throwable error) {
            for (var cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof ProxyConnectException && cause.getMessage() != null && cause.getMessage().contains("status: 407")) {
                    // the credentials are fixed for this client: later calls (e.g. MSAL's own retries) fail at once instead of hitting the proxy again
                    refused = true;
                    return new ProxyAuthenticationException(proxy);
                }
                if (cause.getCause() == cause) {
                    break;
                }
            }
            return error;
        }
    }
}
