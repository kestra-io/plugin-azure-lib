package io.kestra.plugin.azure.shared;

import com.azure.core.credential.TokenCredential;
import com.azure.core.http.HttpClient;
import com.azure.identity.ClientCertificateCredential;
import com.azure.identity.ClientCertificateCredentialBuilder;
import com.azure.identity.ClientSecretCredential;
import com.azure.identity.ClientSecretCredentialBuilder;
import com.azure.identity.DefaultAzureCredentialBuilder;
import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import io.kestra.core.models.annotations.PluginProperty;

/**
 * Base class for Azure tasks that authenticate via Azure AD service principal or default credential chain.
 * For more information please refer to the <a href="https://learn.microsoft.com/en-us/java/api/overview/azure/identity-readme?view=azure-java-stable">Azure Identity documentation</a>
 */
@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractAzureIdentityConnection extends Task implements AzureIdentityConnectionInterface {
    @NotNull
    @Schema(title = "Azure AD tenant ID (GUID)")
    @PluginProperty(group = "main")
    protected Property<String> tenantId;

    @Schema(
        title = "Client ID of the Azure AD application",
        description = "Application (client) ID used for service principal authentication."
    )
    @PluginProperty(group = "connection")
    protected Property<String> clientId;

    @Schema(
        title = "Client secret for the Azure AD application",
        description = "Secret value associated with the client ID; store in a Kestra secret."
    )
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    protected Property<String> clientSecret;

    @Schema(
        title = "PEM-encoded certificate content for client authentication",
        description = "PEM text for certificate-based auth; alternative to clientSecret."
    )
    @PluginProperty(secret = true, group = "advanced")
    @ToString.Exclude
    protected Property<String> pemCertificate;

    @Schema(
        title = "Federated OIDC token for workload identity federation",
        description = "Short-lived token issued by an external identity provider, exchanged for an Entra access token. Requires tenantId and clientId, and a federated credential configured on the app registration. Rendered again on every token refresh, so an expression such as `oidcToken(...)` stays valid on long-running tasks. Used when neither clientSecret nor pemCertificate is set."
    )
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    protected Property<String> federatedToken;

    @Schema(
        title = "Proxy configuration",
        description = """
            Proxy used by the clients and credentials this plugin builds: the blob service client, the authentication token calls and the Batch client. Unset by default, which means a direct connection.
            `type` must be `HTTP` or `SOCKS`: it defaults to `DIRECT`, which fails when an `address` is set.
            `address` is the host name or IP only; put credentials in `username` and `password`.
            The managed-identity endpoints (`169.254.169.254` and `localhost`) are always reached directly, never through the proxy.""",
        example = """
            type: HTTP
            address: proxy.example.com
            port: 3128
            username: "{{ secret('PROXY_USERNAME') }}"
            password: "{{ secret('PROXY_PASSWORD') }}"
            """)
    @PluginProperty(group = "connection")
    protected ProxyConfiguration proxy;

    public TokenCredential credentials(RunContext runContext) throws IllegalVariableEvaluationException {
        final var tenantId = runContext.render(this.tenantId).as(String.class).orElse(null);
        final var clientId = runContext.render(this.clientId).as(String.class).orElse(null);
        final var httpClient = proxyHttpClient(runContext);

        // Create client/secret credentials
        final var clientSecret = runContext.render(this.clientSecret).as(String.class).orElse(null);
        if (StringUtils.isNotBlank(clientSecret)) {
            runContext.logger().info("Authentication is using Client Secret Credentials");
            return getClientSecretCredential(tenantId, clientId, clientSecret, httpClient);
        }

        // Create client/certificate credentials
        final var pemCertificate = runContext.render(this.pemCertificate).as(String.class).orElse(null);
        if (StringUtils.isNotBlank(pemCertificate)) {
            runContext.logger().info("Authentication is using Client Certificate Credentials");
            return getClientCertificateCredential(tenantId, clientId, pemCertificate, httpClient);
        }

        // Create federated token (workload identity) credentials
        if (runContext.render(this.federatedToken).as(String.class).filter(StringUtils::isNotBlank).isPresent()) {
            runContext.logger().info("Authentication is using Federated Token Credentials");
            return FederatedCredentialService.credential(runContext, this.federatedToken, tenantId, clientId, httpClient);
        }

        // Fall back to default Azure credential chain
        runContext.logger().info("Authentication is using Default Azure Credentials");
        var builder = new DefaultAzureCredentialBuilder().tenantId(tenantId);
        httpClient.ifPresent(builder::httpClient);
        return builder.build();
    }

    /**
     * The proxied HTTP client to pass to the service builders of subclasses, empty when no proxy is configured.
     */
    public Optional<HttpClient> proxyHttpClient(RunContext runContext) throws IllegalVariableEvaluationException {
        return AzureProxyService.httpClient(runContext, this.proxy);
    }

    private ClientCertificateCredential getClientCertificateCredential(String tenantId, String clientId, String pemCertificate, Optional<HttpClient> httpClient) {
        var builder = new ClientCertificateCredentialBuilder()
            .clientId(clientId)
            .tenantId(tenantId)
            .pemCertificate(new ByteArrayInputStream(StandardCharsets.UTF_8.encode(pemCertificate).array()));
        httpClient.ifPresent(c -> builder.httpClient(c).retryPolicy(AzureProxyService.credentialRetryPolicy()));
        return builder.build();
    }

    private ClientSecretCredential getClientSecretCredential(String tenantId, String clientId, String clientSecret, Optional<HttpClient> httpClient) {
        var builder = new ClientSecretCredentialBuilder()
            .clientId(clientId)
            .tenantId(tenantId)
            .clientSecret(clientSecret);
        httpClient.ifPresent(c -> builder.httpClient(c).retryPolicy(AzureProxyService.credentialRetryPolicy()));
        return builder.build();
    }
}
