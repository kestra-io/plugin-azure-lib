package io.kestra.plugin.azure.shared;

import com.azure.core.credential.TokenRequestContext;
import com.microsoft.azure.batch.BatchClient;
import com.microsoft.azure.batch.protocol.models.BatchErrorException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.azure.shared.batch.BatchService;
import io.kestra.plugin.azure.shared.storage.blob.services.BlobService;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@MicronautTest
class AzureProxyAuthTest {
    private static final String USER = "proxy-user";
    private static final String PASSWORD = "proxy-pass";

    @Inject
    RunContextFactory runContextFactory;

    @Test
    void blobClientSendsBasicCredentialsToTheProxy() throws Exception {
        try (var proxy = new FakeProxy(USER, PASSWORD)) {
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
            assertEquals("CONNECT account.blob.core.windows.net:443", proxy.authenticatedRequests.getFirst());
        }
    }

    @Test
    void tokenCallGoesThroughTheProxyWithCredentials() throws Exception {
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

            proxy.awaitAuthenticated(() -> credential.getTokenSync(new TokenRequestContext().addScopes("https://management.azure.com/.default")));
            assertTrue(proxy.authenticatedRequests.getFirst().startsWith("CONNECT login.microsoftonline.com:443"));
        }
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
     * Answers 407 until it receives the expected Basic Proxy-Authorization, then records the request and fails it (CONNECT) or answers an empty list.
     */
    private static final class FakeProxy implements Closeable {
        private final ServerSocket server;
        private final String expectedHeader;
        private final List<String> allRequests = new CopyOnWriteArrayList<>();
        private final List<String> authenticatedRequests = new CopyOnWriteArrayList<>();
        private final CountDownLatch authenticated = new CountDownLatch(1);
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

        private void serve(Socket socket) {
            try (socket) {
                socket.setSoTimeout(10_000);
                var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                var out = socket.getOutputStream();
                String requestLine;
                while ((requestLine = reader.readLine()) != null && !requestLine.isEmpty()) {
                    var authorization = "";
                    String header;
                    while ((header = reader.readLine()) != null && !header.isEmpty()) {
                        if (header.regionMatches(true, 0, "Proxy-Authorization:", 0, 20)) {
                            authorization = header.substring(20).trim();
                        }
                    }
                    allRequests.add(requestLine);

                    if (!expectedHeader.equals(authorization)) {
                        out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        continue;
                    }

                    authenticatedRequests.add(requestLine.substring(0, requestLine.lastIndexOf(' ')));
                    authenticated.countDown();
                    if (requestLine.startsWith("CONNECT")) {
                        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        return;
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
