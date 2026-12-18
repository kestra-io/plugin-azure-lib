package io.kestra.plugin.azure.shared;

import com.azure.core.credential.TokenCredential;
import com.azure.core.http.HttpClient;
import com.azure.identity.ClientAssertionCredentialBuilder;
import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.exceptions.KestraRuntimeException;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import org.apache.commons.lang3.StringUtils;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

public final class FederatedCredentialService {
    public static final String FEDERATED_TOKEN_TITLE = "Federated OIDC token for workload identity federation";

    public static final String FEDERATED_TOKEN_DESCRIPTION = """
        OIDC token exchanged for an Entra access token (workload identity federation).
        Requires `tenantId` and `clientId`, and a federated credential on the app registration or managed identity with the audience `api://AzureADTokenExchange`.
        Used when no other explicit credential is set.
        In tasks, use `{{ oidcToken(audience='api://AzureADTokenExchange') }}` (Kestra Enterprise 2.1+): it is rendered again on each token refresh.
        `oidcToken()` does not work in triggers, which need a token rotated outside Kestra.
        """;

    private FederatedCredentialService() {
    }

    public static TokenCredential credential(
        RunContext runContext,
        Property<String> federatedToken,
        String tenantId,
        String clientId,
        Optional<HttpClient> httpClient
    ) throws IllegalVariableEvaluationException {
        if (StringUtils.isBlank(tenantId) || StringUtils.isBlank(clientId)) {
            throw new IllegalArgumentException("federatedToken requires both tenantId and clientId to be set.");
        }

        // Fail rather than fall back to the worker's default credentials.
        var rToken = runContext.render(federatedToken).skipCache().as(String.class)
            .filter(StringUtils::isNotBlank)
            .orElseThrow(() -> new IllegalArgumentException(
                "federatedToken is not set or rendered to an empty value: check that the federatedToken expression, e.g. `oidcToken(...)`, returns a token on this instance."
            ));

        // Reuse the token rendered for validation on the first exchange, re-render on later ones.
        var firstToken = new AtomicReference<>(rToken);
        var builder = new ClientAssertionCredentialBuilder()
            .tenantId(tenantId)
            .clientId(clientId)
            .clientAssertion(() -> {
                var rFirstToken = firstToken.getAndSet(null);
                return rFirstToken != null ? rFirstToken : freshToken(runContext, federatedToken);
            });
        httpClient.ifPresent(c -> builder.httpClient(c).retryPolicy(AzureProxyService.credentialRetryPolicy()));
        return builder.build();
    }

    public static void warnIfIgnored(RunContext runContext, Property<String> federatedToken, String winningCredential) {
        if (federatedToken != null) {
            runContext.logger().warn("federatedToken is ignored because {} is set.", winningCredential);
        }
    }

    // Bypasses the render cache: an oidcToken() token lives minutes while a task may run for hours.
    private static String freshToken(RunContext runContext, Property<String> federatedToken) {
        try {
            return runContext.render(federatedToken).skipCache().as(String.class)
                .filter(StringUtils::isNotBlank)
                .orElseThrow(() -> new KestraRuntimeException(
                    "federatedToken rendered to an empty value while refreshing the access token: check that the federatedToken expression, e.g. `oidcToken(...)`, returns a token on this instance."
                ));
        } catch (IllegalVariableEvaluationException e) {
            throw new KestraRuntimeException("Cannot render federatedToken while refreshing the access token: %s".formatted(e.getMessage()), e);
        }
    }
}
