package io.kestra.plugin.azure.shared;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import jakarta.inject.Inject;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.policy.RequestRetryCondition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.net.InetSocketAddress;
import java.io.IOException;
import java.net.Proxy;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@KestraTest
class AzureProxyServiceTest {
    @Inject
    RunContextFactory runContextFactory;

    @Test
    void noProxyOrNoAddressMeansNoProxy() throws Exception {
        var runContext = runContextFactory.of();
        assertTrue(AzureProxyService.resolve(runContext, null).isEmpty());
        assertTrue(AzureProxyService.resolve(runContext, ProxyConfiguration.builder().build()).isEmpty());
        assertTrue(AzureProxyService.httpClient(runContext, null).isEmpty());
    }

    @Test
    void addressWithDefaultDirectTypeFails() {
        var proxy = ProxyConfiguration.builder().address(Property.ofValue("proxy.test")).port(Property.ofValue(3128)).build();
        var error = assertThrows(IllegalArgumentException.class, () -> AzureProxyService.resolve(runContextFactory.of(), proxy));
        assertTrue(error.getMessage().contains("proxy.type must be HTTP or SOCKS"));
    }

    @Test
    void addressWithoutPortFails() {
        var proxy = ProxyConfiguration.builder().type(Property.ofValue(Proxy.Type.HTTP)).address(Property.ofValue("proxy.test")).build();
        var error = assertThrows(IllegalArgumentException.class, () -> AzureProxyService.resolve(runContextFactory.of(), proxy));
        assertTrue(error.getMessage().contains("proxy.port is required"));
    }

    @Test
    void rendersTemplatedValuesAndNeverPrintsCredentials() throws Exception {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofExpression("{{ host }}"))
            .port(Property.ofExpression("{{ port }}"))
            .username(Property.ofExpression("{{ user }}"))
            .password(Property.ofExpression("{{ pass }}"))
            .build();
        var resolved = AzureProxyService.resolve(runContextFactory.of(Map.of("host", "proxy.test", "port", 3128, "user", "bob", "pass", "s3cr3t")), proxy).orElseThrow();

        assertEquals(new AzureProxyService.ResolvedProxy(Proxy.Type.HTTP, "proxy.test", 3128, "bob", "s3cr3t"), resolved);
        assertTrue(resolved.hasCredentials());
        assertFalse(resolved.toString().contains("s3cr3t"));
        assertFalse(resolved.toString().contains("bob"));
        assertEquals(new InetSocketAddress("proxy.test", 3128), AzureProxyService.okHttpProxy(resolved).address());
        assertTrue(AzureProxyService.okHttpAuthenticator(resolved).isPresent());
    }

    @Test
    void socksWithCredentialsIsRejectedForBatchOnly() {
        var socks = new AzureProxyService.ResolvedProxy(Proxy.Type.SOCKS, "proxy.test", 1080, "bob", "pwd");
        assertThrows(IllegalArgumentException.class, () -> AzureProxyService.okHttpProxy(socks));
        // the Azure SDK supports SOCKS5 with credentials
        AzureProxyService.httpClient(socks);

        var anonymous = new AzureProxyService.ResolvedProxy(Proxy.Type.SOCKS, "proxy.test", 1080, null, null);
        assertEquals(Proxy.Type.SOCKS, AzureProxyService.okHttpProxy(anonymous).type());
        assertTrue(AzureProxyService.okHttpAuthenticator(anonymous).isEmpty());
    }

    private static ProxyConfiguration proxyAt(String address) {
        return ProxyConfiguration.builder().type(Property.ofValue(Proxy.Type.HTTP)).address(Property.ofValue(address)).port(Property.ofValue(3128)).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user:secret@proxy.corp", "http://proxy.corp", "proxy.corp/path", "proxy corp"})
    void addressWithCredentialsOrUrlPartsIsRejectedWithoutEchoingIt(String address) {
        var error = assertThrows(IllegalArgumentException.class, () -> AzureProxyService.resolve(runContextFactory.of(), proxyAt(address)));
        assertEquals("proxy.address must be a host name or IP only: set the credentials in proxy.username and proxy.password", error.getMessage());
        assertFalse(error.getMessage().contains(address));
        assertFalse(error.getMessage().contains("secret"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy.corp", "proxy-1.corp.example.com", "10.0.0.1", "::1", "[::1]", " proxy.corp "})
    void hostNamesAndIpLiteralsAreAccepted(String address) throws Exception {
        var resolved = AzureProxyService.resolve(runContextFactory.of(), proxyAt(address)).orElseThrow();
        assertEquals(address.strip(), resolved.host());
        assertEquals(3128, AzureProxyService.okHttpProxy(resolved).address() instanceof InetSocketAddress a ? a.getPort() : -1);
    }

    @Test
    void credentialRetryStrategyKeepsRetryingTransientErrorsButNotRefusedProxyPassword() {
        var strategy = new AzureProxyService.ProxyAuthAwareRetryStrategy();
        var refused = proxyRefusal();

        assertTrue(strategy.shouldRetryCondition(condition(null, new IOException("reset"), 0, List.of())));
        var unavailable = Mockito.mock(HttpResponse.class);
        Mockito.when(unavailable.getStatusCode()).thenReturn(503);
        assertTrue(strategy.shouldRetryCondition(condition(unavailable, null, 0, List.of())));

        assertFalse(strategy.shouldRetryCondition(condition(null, refused, 0, List.of())));
        assertFalse(strategy.shouldRetryCondition(condition(null, new RuntimeException("wrapped", new IOException("io", refused)), 0, List.of())));
    }

    // the azure-core constructor is not public
    private static RequestRetryCondition condition(HttpResponse response, Throwable error, int tryCount, List<Throwable> suppressed) {
        try {
            var ctor = RequestRetryCondition.class.getDeclaredConstructor(HttpResponse.class, Throwable.class, int.class, List.class);
            ctor.setAccessible(true);
            return ctor.newInstance(response, error, tryCount, suppressed);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Throwable proxyRefusal() {
        var proxy = new AzureProxyService.ResolvedProxy(Proxy.Type.HTTP, "proxy.test", 3128, "bob", "pwd");
        try {
            var ctor = AzureProxyService.ProxyAuthenticationException.class.getDeclaredConstructor(AzureProxyService.ResolvedProxy.class);
            ctor.setAccessible(true);
            return ctor.newInstance(proxy);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
