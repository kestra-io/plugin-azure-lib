package io.kestra.plugin.azure.shared;

import com.azure.core.http.HttpClient;
import com.azure.core.http.ProxyOptions;
import com.azure.core.http.netty.NettyAsyncHttpClientBuilder;
import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.runners.RunContext;
import okhttp3.Authenticator;
import okhttp3.Credentials;
import org.apache.commons.lang3.StringUtils;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.Optional;

/**
 * Converts a Kestra {@link ProxyConfiguration} to the proxy settings of the Azure SDK (Netty) and of the legacy Azure Batch SDK (OkHttp).
 * The deprecated {@code CredentialBuilderBase.proxyOptions(..)} is not used because it drops the proxy credentials.
 */
public final class AzureProxyService {
    private static final String PROXY_AUTHORIZATION = "Proxy-Authorization";

    private AzureProxyService() {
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

        var host = runContext.render(proxy.getAddress()).as(String.class).orElse(null);
        if (StringUtils.isBlank(host)) {
            return Optional.empty();
        }

        var type = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (type == Proxy.Type.DIRECT) {
            throw new IllegalArgumentException("proxy.type must be HTTP or SOCKS when proxy.address is set, but it is DIRECT (the default): set `type: HTTP` or `type: SOCKS`");
        }

        var port = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set"));

        var username = runContext.render(proxy.getUsername()).as(String.class).orElse(null);
        var password = runContext.render(proxy.getPassword()).as(String.class).orElse(null);
        var resolved = new ResolvedProxy(type, host, port, username, password);

        if (StringUtils.isNotEmpty(username) != StringUtils.isNotEmpty(password)) {
            runContext.logger().warn("proxy.username and proxy.password must be set together, no proxy credentials will be sent");
        }
        runContext.logger().info("Using proxy {}", resolved);
        return Optional.of(resolved);
    }

    public static Optional<HttpClient> httpClient(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        return resolve(runContext, proxy).map(AzureProxyService::httpClient);
    }

    public static HttpClient httpClient(ResolvedProxy proxy) {
        var type = proxy.type() == Proxy.Type.SOCKS ? ProxyOptions.Type.SOCKS5 : ProxyOptions.Type.HTTP;
        var options = new ProxyOptions(type, new InetSocketAddress(proxy.host(), proxy.port()));
        if (proxy.hasCredentials()) {
            options.setCredentials(proxy.username(), proxy.password());
        }
        return new NettyAsyncHttpClientBuilder().proxy(options).build();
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
}
