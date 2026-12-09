package io.kestra.plugin.azure.shared;

import com.azure.core.util.Configuration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.HashMap;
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

    @Test
    void globalTimeoutOverridesAreKeptAndAbsentOnesAreLeftToTheSdk() {
        var global = Configuration.getGlobalConfiguration();
        var names = List.of(
            Configuration.PROPERTY_AZURE_REQUEST_CONNECT_TIMEOUT,
            Configuration.PROPERTY_AZURE_REQUEST_READ_TIMEOUT
        );
        var previous = new HashMap<String, String>();
        names.forEach(name -> previous.put(name, global.get(name)));
        try {
            global.remove(Configuration.PROPERTY_AZURE_REQUEST_CONNECT_TIMEOUT);
            global.put(Configuration.PROPERTY_AZURE_REQUEST_READ_TIMEOUT, "1234");

            var timeouts = AzureProxyService.globalTimeouts();

            assertEquals(Map.of(Configuration.PROPERTY_AZURE_REQUEST_READ_TIMEOUT, Duration.ofMillis(1234)), timeouts);
        } finally {
            previous.forEach((name, value) -> {
                if (value == null) {
                    global.remove(name);
                } else {
                    global.put(name, value);
                }
            });
        }
    }
}
