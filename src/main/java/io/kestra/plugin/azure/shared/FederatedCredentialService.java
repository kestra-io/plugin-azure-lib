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

public final class FederatedCredentialService {
    private FederatedCredentialService() {
    }

    public static TokenCredential credential(
        RunContext runContext,
        Property<String> federatedToken,
        String tenantId,
        String clientId,
        Optional<HttpClient> httpClient
    ) {
        if (StringUtils.isBlank(tenantId) || StringUtils.isBlank(clientId)) {
            throw new IllegalArgumentException("federatedToken requires both tenantId and clientId to be set.");
        }

        var builder = new ClientAssertionCredentialBuilder()
            .tenantId(tenantId)
            .clientId(clientId)
            .clientAssertion(() -> freshToken(runContext, federatedToken));
        httpClient.ifPresent(c -> builder.httpClient(c).retryPolicy(AzureProxyService.credentialRetryPolicy()));
        return builder.build();
    }

    // Bypasses the render cache: an oidcToken() token lives minutes while a task may run for hours.
    static String freshToken(RunContext runContext, Property<String> federatedToken) {
        try {
            return runContext.render(federatedToken).skipCache().as(String.class)
                .filter(StringUtils::isNotBlank)
                .orElseThrow(() -> new KestraRuntimeException(
                    "federatedToken rendered to an empty value while refreshing the access token: check that the federatedToken expression, e.g. `oidcToken(...)`, returns a token on this instance."
                ));
        } catch (IllegalVariableEvaluationException e) {
            throw new KestraRuntimeException("Cannot render federatedToken while refreshing the access token: " + e.getMessage(), e);
        }
    }
}
