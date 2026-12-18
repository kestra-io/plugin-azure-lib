package io.kestra.plugin.azure.shared;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.util.Context;
import com.azure.identity.ClientAssertionCredential;
import com.azure.identity.ClientSecretCredential;
import com.azure.identity.DefaultAzureCredential;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;

import jakarta.inject.Inject;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import reactor.core.publisher.Mono;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.spy;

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
    void blankFederatedTokenFailsInsteadOfFallingBack() {
        var task = TestConnection.builder()
            .tenantId(Property.ofValue("tenant"))
            .clientId(Property.ofValue("client"))
            .federatedToken(Property.ofValue(" "))
            .build();

        var e = assertThrows(IllegalArgumentException.class, () -> task.credentials(runContextFactory.of()));
        assertTrue(e.getMessage().contains("empty value"));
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
    void exchangeRendersTheTokenAgainOnEachRefresh() throws Exception {
        try (var exchange = new TokenExchange()) {
            var credential = exchange.credential(runContextFactory.of(), Property.<String>ofExpression("{{ uuid() }}"));
            credential.getTokenSync(new TokenRequestContext().addScopes("scope-a/.default"));
            credential.getTokenSync(new TokenRequestContext().addScopes("scope-b/.default"));

            var assertions = exchange.clientAssertions();
            assertEquals(2, assertions.size());
            assertNotEquals(assertions.getFirst(), assertions.get(1));
        }
    }

    @Test
    void blankTokenOnRefreshFailsTheExchange() throws Exception {
        try (var exchange = new TokenExchange()) {
            var runContext = spy(runContextFactory.of());
            var token = Property.<String>ofExpression("{{ uuid() }}");
            var blank = runContextFactory.of().render(Property.ofValue(" "));
            doCallRealMethod().doCallRealMethod().doReturn(blank).when(runContext).render(token);

            var credential = exchange.credential(runContext, token);
            credential.getTokenSync(new TokenRequestContext().addScopes("scope-a/.default"));
            var e = assertThrows(RuntimeException.class, () -> credential.getTokenSync(new TokenRequestContext().addScopes("scope-b/.default")));

            assertTrue(rootMessages(e).contains("empty value"));
        }
    }

    private static String rootMessages(Throwable t) {
        var messages = new StringBuilder();
        for (var c = t; c != null; c = c.getCause()) {
            messages.append(c.getMessage()).append('\n');
        }
        return messages.toString();
    }

    // Stubs the Entra endpoints the credential talks to, with every request sent to a local server.
    private static final class TokenExchange implements AutoCloseable {
        private final WireMockServer wiremock = new WireMockServer(WireMockConfiguration.options().dynamicPort());

        TokenExchange() {
            wiremock.start();
            wiremock.stubFor(get(urlPathMatching("/common/discovery/instance"))
                .willReturn(okJson("{\"tenant_discovery_endpoint\":\"https://login.microsoftonline.com/tenant/v2.0/.well-known/openid-configuration\",\"metadata\":[]}")));
            wiremock.stubFor(get(urlPathMatching("/tenant/v2.0/.well-known/openid-configuration"))
                .willReturn(okJson("{\"token_endpoint\":\"https://login.microsoftonline.com/tenant/oauth2/v2.0/token\",\"authorization_endpoint\":\"https://login.microsoftonline.com/tenant/oauth2/v2.0/authorize\",\"issuer\":\"https://login.microsoftonline.com/tenant/v2.0\"}")));
            wiremock.stubFor(post(urlPathMatching("/tenant/oauth2/v2.0/token"))
                .willReturn(okJson("{\"token_type\":\"Bearer\",\"expires_in\":3600,\"access_token\":\"at\"}")));
        }

        TokenCredential credential(RunContext runContext, Property<String> token) throws Exception {
            return FederatedCredentialService.credential(runContext, token, "tenant", "client", Optional.of(new RedirectingHttpClient(wiremock.port())));
        }

        List<String> clientAssertions() {
            return wiremock.findAll(postRequestedFor(urlPathMatching("/tenant/oauth2/v2.0/token"))).stream()
                .map(r -> Arrays.stream(r.getBodyAsString().split("&"))
                    .filter(p -> p.startsWith("client_assertion="))
                    .findFirst().orElseThrow(() -> new AssertionError("client_assertion missing from the token request")))
                .toList();
        }

        @Override
        public void close() {
            wiremock.stop();
        }
    }

    // Sends every request to the local server, whatever the host the Azure SDK targets.
    private record RedirectingHttpClient(int port) implements HttpClient {
        @Override
        public Mono<HttpResponse> send(HttpRequest request) {
            return send(request, Context.NONE);
        }

        @Override
        public Mono<HttpResponse> send(HttpRequest request, Context context) {
            var original = request.getUrl();
            try {
                request.setUrl(new URI("http", null, "localhost", port, original.getPath(), original.getQuery(), null).toURL());
            } catch (MalformedURLException | URISyntaxException e) {
                throw new IllegalStateException(e);
            }
            return HttpClient.createDefault().send(request, context);
        }
    }

    @SuperBuilder
    @ToString
    @EqualsAndHashCode
    @NoArgsConstructor
    public static class TestConnection extends AbstractAzureIdentityConnection {
    }
}
