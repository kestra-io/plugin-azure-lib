package io.kestra.plugin.azure.shared;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import reactor.netty.resources.ConnectionPoolMetrics;
import reactor.netty.resources.ConnectionProvider;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AzureProxyPoolTest {
    private static final class PoolCounter implements ConnectionProvider.MeterRegistrar {
        final AtomicInteger registered = new AtomicInteger();
        final AtomicInteger deregistered = new AtomicInteger();

        @Override
        public void registerMetrics(String poolName, String id, SocketAddress remoteAddress, ConnectionPoolMetrics metrics) {
            registered.incrementAndGet();
        }

        @Override
        public void deRegisterMetrics(String poolName, String id, SocketAddress remoteAddress) {
            deregistered.incrementAndGet();
        }
    }

    private static HttpServer loopback() throws Exception {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    // the loopback target bypasses the proxy (NON_PROXY_HOSTS) but the pool key still carries the proxy settings
    private static void get(HttpClient client, HttpServer server) {
        var response = client.send(new HttpRequest(HttpMethod.GET, "http://127.0.0.1:" + server.getAddress().getPort() + "/")).block(Duration.ofSeconds(15));
        assertEquals(204, response.getStatusCode());
        response.close();
    }

    @Test
    void buildingTheClientRepeatedlyReusesOnePool() throws Exception {
        var counter = new PoolCounter();
        var provider = ConnectionProvider.builder("test-reuse").metrics(true, () -> counter).build();
        var server = loopback();
        try {
            var proxy = new AzureProxyService.ResolvedProxy(Proxy.Type.HTTP, "127.0.0.1", 3128, "user", "secret");
            for (var i = 0; i < 5; i++) {
                get(AzureProxyService.httpClient(proxy, provider), server);
            }
            assertEquals(1, counter.registered.get());
        } finally {
            server.stop(0);
            provider.dispose();
        }
    }

    @Test
    void anIdlePoolIsDisposed() throws Exception {
        var counter = new PoolCounter();
        var provider = ConnectionProvider.builder("test-dispose")
            .maxIdleTime(Duration.ofMillis(200))
            .evictInBackground(Duration.ofMillis(100))
            .disposeInactivePoolsInBackground(Duration.ofMillis(100), Duration.ofMillis(200))
            .metrics(true, () -> counter)
            .build();
        var server = loopback();
        try {
            var proxy = new AzureProxyService.ResolvedProxy(Proxy.Type.HTTP, "127.0.0.1", 3128, "user", "secret");
            get(AzureProxyService.httpClient(proxy, provider), server);
            assertEquals(1, counter.registered.get());

            var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (counter.deregistered.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertTrue(counter.deregistered.get() >= 1, "the idle pool was never disposed");
        } finally {
            server.stop(0);
            provider.dispose();
        }
    }
}
