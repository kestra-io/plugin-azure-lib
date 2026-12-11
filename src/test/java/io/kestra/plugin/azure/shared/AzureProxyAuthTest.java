package io.kestra.plugin.azure.shared;

import com.azure.core.credential.TokenRequestContext;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.policy.RequestRetryCondition;
import com.azure.core.util.Configuration;
import com.azure.core.util.Context;
import com.microsoft.azure.batch.BatchClient;
import com.microsoft.azure.batch.protocol.models.BatchErrorException;
import com.sun.net.httpserver.HttpServer;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.azure.shared.batch.BatchService;
import io.kestra.plugin.azure.shared.storage.blob.services.BlobService;
import jakarta.inject.Inject;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@KestraTest
class AzureProxyAuthTest {
    private static final String USER = "proxy-user";
    private static final String PASSWORD = "proxy-pass";

    @Inject
    RunContextFactory runContextFactory;

    @ParameterizedTest
    @ValueSource(strings = {"http", "https"})
    void blobClientSendsBasicCredentialsOnTheFirstConnect(String scheme) throws Exception {
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
            var client = BlobService.client(
                Property.ofValue(scheme + "://account.blob.core.windows.net"),
                null,
                Property.ofValue("account"),
                Property.ofValue("dGVzdC1rZXk="),
                null,
                proxyConfiguration(proxy, PASSWORD),
                runContextFactory.of()
            );

            var start = System.nanoTime();
            if ("http".equals(scheme)) {
                // the request must complete through the tunnel: cancelling at the CONNECT would race with it
                assertTrue(proxy.executor.submit(() -> client.getBlobContainerClient("container").exists()).get(15, TimeUnit.SECONDS));
            } else {
                proxy.awaitAuthenticated(() -> client.getBlobContainerClient("container").exists());
            }
            var elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertTrue(elapsed.compareTo(Duration.ofSeconds(15)) < 0, "took " + elapsed);
            proxy.assertPreemptive("CONNECT account.blob.core.windows.net:" + ("http".equals(scheme) ? "80" : "443"));
            if ("http".equals(scheme)) {
                // the plain-http request reached the service through the tunnel
                proxy.awaitTunneled();
                assertTrue(proxy.tunneledRequests.getFirst().startsWith("GET /container"), proxy.tunneledRequests.toString());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "localhost"})
    void managedIdentityEndpointsBypassTheProxy(String host) throws Exception {
        var local = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        local.createContext("/", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        local.start();
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
            var client = AzureProxyService.httpClient(new AzureProxyService.ResolvedProxy(Proxy.Type.HTTP, "127.0.0.1", proxy.port(), USER, PASSWORD));

            var direct = client.send(new HttpRequest(HttpMethod.GET, "http://" + host + ":" + local.getAddress().getPort() + "/metadata/identity")).block(Duration.ofSeconds(15));
            assertEquals(204, direct.getStatusCode());
            assertTrue(proxy.allRequests.isEmpty(), "the managed-identity endpoint went through the proxy: " + proxy.allRequests);

            // any other host still goes through it
            proxy.awaitAuthenticated(() -> client.send(new HttpRequest(HttpMethod.GET, "http://account.blob.core.windows.net/")).block(Duration.ofSeconds(15)));
            proxy.assertPreemptive("CONNECT account.blob.core.windows.net:80");
        } finally {
            local.stop(0);
        }
    }

    @Test
    void explicitProxyWinsOverTheGlobalProxyConfiguration() throws Exception {
        var global = Configuration.getGlobalConfiguration();
        var previous = new HashMap<String, String>();
        List.of("java.net.useSystemProxies", "HTTP_PROXY", "HTTPS_PROXY").forEach(name -> previous.put(name, String.valueOf(global.get(name))));
        try (var proxy = new FakeProxy(USER, PASSWORD); var decoy = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            var decoyUrl = "http://other:secret@127.0.0.1:" + decoy.getLocalPort();
            global.put("java.net.useSystemProxies", "true");
            global.put("HTTP_PROXY", decoyUrl);
            global.put("HTTPS_PROXY", decoyUrl);
            var accepted = new AtomicInteger();
            var acceptor = proxy.executor.submit(() -> {
                while (!decoy.isClosed()) {
                    decoy.accept().close();
                    accepted.incrementAndGet();
                }
                return null;
            });

            var client = BlobService.client(
                Property.ofValue("https://account.blob.core.windows.net"),
                null,
                Property.ofValue("account"),
                Property.ofValue("dGVzdC1rZXk="),
                null,
                proxyConfiguration(proxy, PASSWORD),
                runContextFactory.of()
            );
            proxy.awaitAuthenticated(() -> client.getBlobContainerClient("container").exists());

            proxy.assertPreemptive("CONNECT account.blob.core.windows.net:443");
            assertEquals(0, accepted.get(), "the global proxy must not be used");
            acceptor.cancel(true);
        } finally {
            previous.forEach((name, value) -> {
                if ("null".equals(value)) {
                    global.remove(name);
                } else {
                    global.put(name, value);
                }
            });
        }
    }

    @Test
    void tokenCallSendsBasicCredentialsOnTheFirstConnect() throws Exception {
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
            var task = ProxiedTask.builder()
                .id("proxied")
                .type(ProxiedTask.class.getName())
                .tenantId(Property.ofValue("tenant"))
                .clientId(Property.ofValue("client"))
                .clientSecret(Property.ofValue("secret"))
                .proxy(proxyConfiguration(proxy, PASSWORD))
                .build();
            var credential = task.credentials(runContextFactory.of());

            var start = System.nanoTime();
            proxy.awaitAuthenticated(() -> credential.getTokenSync(new TokenRequestContext().addScopes("https://management.azure.com/.default")));
            var elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertTrue(elapsed.compareTo(Duration.ofSeconds(15)) < 0, "took " + elapsed);
            proxy.assertPreemptive("CONNECT login.microsoftonline.com:443");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http", "https"})
    void blobClientWithWrongPasswordFailsFastNamingTheProxy(String scheme) throws Exception {
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
            var client = BlobService.client(
                Property.ofValue(scheme + "://account.blob.core.windows.net"),
                null,
                Property.ofValue("account"),
                Property.ofValue("dGVzdC1rZXk="),
                null,
                proxyConfiguration(proxy, "wrong"),
                runContextFactory.of()
            );

            var start = System.nanoTime();
            var error = assertThrows(RuntimeException.class, () -> client.getBlobContainerClient("container").exists());
            var elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertTrue(elapsed.compareTo(Duration.ofSeconds(15)) < 0, "took " + elapsed);
            assertRefusedWithoutSdkRetries(proxy);
            assertTrue(proxy.authenticatedRequests.isEmpty());
            assertProxyAuthenticationFailure(error, proxy);
        }
    }

    @Test
    void tokenCallWithWrongPasswordFailsFastNamingTheProxy() throws Exception {
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
            var task = ProxiedTask.builder()
                .id("proxied")
                .type(ProxiedTask.class.getName())
                .tenantId(Property.ofValue("tenant"))
                .clientId(Property.ofValue("client"))
                .clientSecret(Property.ofValue("secret"))
                .proxy(proxyConfiguration(proxy, "wrong"))
                .build();
            var credential = task.credentials(runContextFactory.of());

            var start = System.nanoTime();
            var error = assertThrows(RuntimeException.class, () -> credential.getTokenSync(new TokenRequestContext().addScopes("https://management.azure.com/.default")));
            var elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertTrue(elapsed.compareTo(Duration.ofSeconds(3)) < 0, "took " + elapsed);
            assertRefusedWithoutSdkRetries(proxy);
            assertProxyAuthenticationFailure(error, proxy);
        }
    }

    // azure-core-http-netty itself replays a refused CONNECT once, without backoff; the SDK retry policies must not add more
    private static void assertRefusedWithoutSdkRetries(FakeProxy proxy) {
        assertTrue(proxy.allRequests.size() <= 2, proxy.allRequests.toString());
        assertTrue(proxy.allRequests.stream().allMatch(request -> request.startsWith("CONNECT")), proxy.allRequests.toString());
    }

    private static void assertProxyAuthenticationFailure(Throwable error, FakeProxy proxy) {
        var expected = "Proxy authentication failed (407) at 127.0.0.1:" + proxy.port() + ": check proxy.username and proxy.password";
        var messages = new ArrayList<String>();
        for (var cause = error; cause != null; cause = cause.getCause()) {
            messages.add(String.valueOf(cause.getMessage()));
        }
        assertTrue(messages.stream().anyMatch(expected::equals), messages.toString());
        assertTrue(messages.stream().noneMatch(message -> message.contains(PASSWORD) || message.contains("wrong")), "credentials leaked: " + messages);
    }

    @Test
    void credentialRetryStrategyKeepsRetryingTransientErrorsButNotRefusedProxyPassword() throws Exception {
        var strategy = new AzureProxyService.ProxyAuthAwareRetryStrategy();
        Throwable refused;
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
            var client = AzureProxyService.httpClient(new AzureProxyService.ResolvedProxy(Proxy.Type.HTTP, "127.0.0.1", proxy.port(), USER, "wrong"));
            refused = assertThrows(AzureProxyService.ProxyAuthenticationException.class, () -> client.sendSync(new HttpRequest(HttpMethod.GET, "http://account.blob.core.windows.net/"), Context.NONE));
        }

        var unavailable = Mockito.mock(HttpResponse.class);
        Mockito.when(unavailable.getStatusCode()).thenReturn(503);

        assertTrue(strategy.shouldRetryCondition(retryCondition(null, new IOException("reset"))));
        assertTrue(strategy.shouldRetryCondition(retryCondition(unavailable, null)));
        assertFalse(strategy.shouldRetryCondition(retryCondition(null, refused)));
        assertFalse(strategy.shouldRetryCondition(retryCondition(null, new RuntimeException("wrapped", new IOException("io", refused)))));
    }

    private static RequestRetryCondition retryCondition(HttpResponse response, Throwable error) {
        var condition = Mockito.mock(RequestRetryCondition.class);
        Mockito.when(condition.getResponse()).thenReturn(response);
        Mockito.when(condition.getThrowable()).thenReturn(error);
        return condition;
    }

    @Test
    void batchClientAnswersTheProxyChallengeAndReachesTheService() throws Exception {
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
            var client = batchClient(proxy, PASSWORD);

            var jobs = client.jobOperations().listJobs();

            assertTrue(jobs.isEmpty());
            assertEquals(2, proxy.allRequests.size(), "one challenge, then the authenticated request");
            assertTrue(proxy.authenticatedRequests.getFirst().startsWith("GET http://batch.example.test/jobs"));
        }
    }

    @Test
    void batchClientFailsWithoutLoopingOnWrongPassword() throws Exception {
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
            var client = batchClient(proxy, "wrong");

            var error = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(BatchErrorException.class, () -> client.jobOperations().listJobs()));

            assertEquals(407, error.response().code());
            assertEquals(2, proxy.allRequests.size());
            assertTrue(proxy.authenticatedRequests.isEmpty());
        }
    }

    private BatchClient batchClient(FakeProxy proxy, String password) throws Exception {
        return BatchService.client(
            Property.ofValue("http://batch.example.test"),
            Property.ofValue("test-account"),
            Property.ofValue("dGVzdC1rZXk="),
            proxyConfiguration(proxy, password),
            runContextFactory.of()
        );
    }

    private static ProxyConfiguration proxyConfiguration(FakeProxy proxy, String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(proxy.port()))
            .username(Property.ofValue(USER))
            .password(Property.ofValue(password))
            .build();
    }

    @SuperBuilder
    @NoArgsConstructor
    public static class ProxiedTask extends AbstractAzureIdentityConnection {
    }

    /**
     * Behaves like Squid: answers 407 (keeping the connection open) until it receives the expected Basic Proxy-Authorization, which CONNECT requires too.
     * An authenticated CONNECT to port 80 opens a tunnel to a plain-http service; port 443 ends the tunnel since TLS is not served. Other requests get an empty list.
     */
    private static final class FakeProxy implements Closeable {
        private final ServerSocket server;
        private final String expectedHeader;
        private final List<String> allRequests = new CopyOnWriteArrayList<>();
        private final List<String> authenticatedRequests = new CopyOnWriteArrayList<>();
        private final List<String> unauthenticatedConnects = new CopyOnWriteArrayList<>();
        private final List<String> tunneledRequests = new CopyOnWriteArrayList<>();
        private final CountDownLatch authenticated = new CountDownLatch(1);
        private final CountDownLatch tunneled = new CountDownLatch(1);
        private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
            var thread = new Thread(runnable, "fake-proxy");
            thread.setDaemon(true);
            return thread;
        });

        private FakeProxy(String user, String password) throws IOException {
            this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            this.expectedHeader = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
            executor.submit(() -> {
                while (!server.isClosed()) {
                    try {
                        var socket = server.accept();
                        executor.submit(() -> serve(socket));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        private int port() {
            return server.getLocalPort();
        }

        private void awaitAuthenticated(Callable<?> call) throws Exception {
            var future = executor.submit(call);
            try {
                assertTrue(authenticated.await(15, TimeUnit.SECONDS), "the proxy never received the authenticated request");
            } finally {
                future.cancel(true);
            }
        }

        private void awaitTunneled() throws InterruptedException {
            assertTrue(tunneled.await(5, TimeUnit.SECONDS), "no request came through the tunnel");
        }

        private void assertPreemptive(String connect) {
            assertTrue(unauthenticatedConnects.isEmpty(), "the proxy had to answer a 407: " + unauthenticatedConnects);
            assertEquals(connect, authenticatedRequests.getFirst());
            assertTrue(allRequests.getFirst().startsWith(connect), "the first request must be the authenticated CONNECT: " + allRequests);
        }

        private void serve(Socket socket) {
            try (socket) {
                socket.setSoTimeout(10_000);
                var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                var out = socket.getOutputStream();
                var tunnel = false;
                String requestLine;
                while ((requestLine = reader.readLine()) != null && !requestLine.isEmpty()) {
                    var authorization = "";
                    String header;
                    while ((header = reader.readLine()) != null && !header.isEmpty()) {
                        if (header.regionMatches(true, 0, "Proxy-Authorization:", 0, 20)) {
                            authorization = header.substring(20).trim();
                        }
                    }
                    if (tunnel) {
                        tunneledRequests.add(requestLine);
                        tunneled.countDown();
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        continue;
                    }
                    allRequests.add(requestLine);

                    if (!expectedHeader.equals(authorization)) {
                        if (requestLine.startsWith("CONNECT")) {
                            unauthenticatedConnects.add(requestLine);
                        }
                        // like Squid: the connection stays open after a 407
                        out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\nConnection: keep-alive\r\nContent-Length: 2\r\n\r\n{}".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        continue;
                    }

                    authenticatedRequests.add(requestLine.substring(0, requestLine.lastIndexOf(' ')));
                    authenticated.countDown();
                    if (requestLine.startsWith("CONNECT")) {
                        out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        // a TLS target cannot be served by this fake: the tunnel only proves the CONNECT
                        if (requestLine.contains(":443 ")) {
                            return;
                        }
                        tunnel = true;
                        continue;
                    }
                    var body = "{\"value\":[]}";
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                }
            } catch (IOException ignored) {
                // the client closed or timed out the connection
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
            executor.shutdownNow();
        }
    }
}
