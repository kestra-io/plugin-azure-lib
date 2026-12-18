package io.kestra.plugin.azure.shared;

import com.azure.identity.ClientAssertionCredential;
import com.azure.identity.ClientSecretCredential;
import com.azure.identity.DefaultAzureCredential;
import io.kestra.core.exceptions.KestraRuntimeException;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import jakarta.inject.Inject;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@KestraTest
class FederatedCredentialTest {
    @Inject
    RunContextFactory runContextFactory;

    @Test
    void federatedTokenSelectsClientAssertionCredential() throws Exception {
        var task = TestConnection.builder()
            .tenantId(Property.ofValue("tenant"))
            .clientId(Property.ofValue("client"))
            .federatedToken(Property.ofValue("token"))
            .build();

        assertInstanceOf(ClientAssertionCredential.class, task.credentials(runContextFactory.of()));
    }

    @Test
    void clientSecretWinsOverFederatedToken() throws Exception {
        var task = TestConnection.builder()
            .tenantId(Property.ofValue("tenant"))
            .clientId(Property.ofValue("client"))
            .clientSecret(Property.ofValue("secret"))
            .federatedToken(Property.ofValue("token"))
            .build();

        assertInstanceOf(ClientSecretCredential.class, task.credentials(runContextFactory.of()));
    }

    @Test
    void noFederatedTokenFallsBackToDefaultCredential() throws Exception {
        var task = TestConnection.builder().tenantId(Property.ofValue("tenant")).build();

        assertInstanceOf(DefaultAzureCredential.class, task.credentials(runContextFactory.of()));
    }

    @Test
    void federatedTokenWithoutClientIdFails() {
        var task = TestConnection.builder()
            .tenantId(Property.ofValue("tenant"))
            .federatedToken(Property.ofValue("token"))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> task.credentials(runContextFactory.of()));
        assertTrue(e.getMessage().contains("tenantId and clientId"));
    }

    @Test
    void tokenIsRenderedAgainOnEveryCall() {
        var runContext = runContextFactory.of();
        var token = Property.<String>ofExpression("{{ uuid() }}");

        assertNotEquals(
            FederatedCredentialService.freshToken(runContext, token),
            FederatedCredentialService.freshToken(runContext, token)
        );
    }

    @Test
    void blankTokenFails() {
        var e = assertThrows(KestraRuntimeException.class, () ->
            FederatedCredentialService.freshToken(runContextFactory.of(), Property.ofValue(" ")));
        assertTrue(e.getMessage().contains("empty value"));
    }

    @SuperBuilder
    @ToString
    @EqualsAndHashCode
    @NoArgsConstructor
    public static class TestConnection extends AbstractAzureIdentityConnection {
    }
}
