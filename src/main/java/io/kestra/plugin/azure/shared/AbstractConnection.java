package io.kestra.plugin.azure.shared;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import io.kestra.core.models.annotations.PluginProperty;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractConnection extends Task implements AbstractConnectionInterface {
    @NotNull
    @Schema(
        title = "Service endpoint URL",
        description = "Base HTTPS endpoint of the target service."
    )
    @PluginProperty(group = "main")
    protected Property<String> endpoint;

    @Schema(
        title = "Proxy configuration",
        description = """
            Proxy used by the clients and credentials this plugin builds: the blob service client, the authentication token calls and the Batch client. Tasks that build their own service clients use it once they pass `proxyHttpClient(runContext)`. Unset by default, which means a direct connection.
            `type` must be `HTTP` or `SOCKS`: it defaults to `DIRECT`, which fails when an `address` is set.
            With `DefaultAzureCredential` and a managed identity, the calls to the identity endpoint also go through the proxy.""",
        example = """
            type: HTTP
            address: proxy.example.com
            port: 3128
            username: "{{ secret('PROXY_USERNAME') }}"
            password: "{{ secret('PROXY_PASSWORD') }}"
            """)
    @PluginProperty(group = "connection")
    protected ProxyConfiguration proxy;
}
