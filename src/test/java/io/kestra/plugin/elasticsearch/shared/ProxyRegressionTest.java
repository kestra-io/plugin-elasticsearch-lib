package io.kestra.plugin.elasticsearch.shared;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.IndexRequest;
import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * In-process forward proxy (plain http, absolute-form request line) answering 407 until it receives the right
 * {@code Proxy-Authorization}. The CONNECT/https path is covered by QA in the consumer plugins.
 */
@KestraTest
class ProxyRegressionTest {
    private static final String PROXY_USER = "proxy-user";
    private static final String PROXY_PASSWORD = "proxy-secret";
    private static final String EXPECTED_PROXY_AUTH = "Basic " + Base64.getEncoder()
        .encodeToString((PROXY_USER + ":" + PROXY_PASSWORD).getBytes(StandardCharsets.UTF_8));
    private static final String CLUSTER_USER = "elastic";
    private static final String CLUSTER_PASSWORD = "changeme";
    private static final String CLUSTER_AUTH = "Basic " + Base64.getEncoder()
        .encodeToString((CLUSTER_USER + ":" + CLUSTER_PASSWORD).getBytes(StandardCharsets.UTF_8));

    private static HttpServer proxy;
    // the target host is never resolvable: only the proxy can answer
    private static final String TARGET_HOST = "http://elasticsearch.invalid:9200";
    private static final List<String> PROXY_AUTHORIZATIONS = new CopyOnWriteArrayList<>();
    private static final List<String> BODIES = new CopyOnWriteArrayList<>();

    @Inject
    private RunContextFactory runContextFactory;

    @BeforeAll
    static void beforeAll() throws Exception {
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange ->
        {
            var proxyAuthorization = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            PROXY_AUTHORIZATIONS.add(String.valueOf(proxyAuthorization));
            var requestBody = exchange.getRequestBody().readAllBytes();

            if (!EXPECTED_PROXY_AUTH.equals(proxyAuthorization)) {
                var payload = "proxy auth required".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Proxy-Authenticate", "Basic realm=\"proxy\"");
                exchange.sendResponseHeaders(407, payload.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(payload);
                }
                return;
            }

            BODIES.add(new String(requestBody, StandardCharsets.UTF_8));
            var payload = """
                {"_index":"proxy_regression","_id":"doc-1","_version":1,"result":"created","_shards":{"total":1,"successful":1,"failed":0},"_seq_no":0,"_primary_term":1}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(201, payload.length);
            try (var output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        proxy.start();
    }

    @AfterAll
    static void afterAll() {
        if (proxy != null) {
            proxy.stop(0);
        }
    }

    @BeforeEach
    void reset() {
        PROXY_AUTHORIZATIONS.clear();
        BODIES.clear();
    }

    private static ProxyConfiguration.ProxyConfigurationBuilder proxyConfig() {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(proxy.getAddress().getPort()));
    }

    private static ElasticsearchConnection.ElasticsearchConnectionBuilder<?, ?> connection(ProxyConfiguration proxyConfiguration) {
        return ElasticsearchConnection.builder()
            .hosts(List.of(TARGET_HOST))
            .proxy(proxyConfiguration);
    }

    private static IndexRequest<Map<String, String>> indexRequest() {
        return IndexRequest.of(builder -> builder.index("proxy_regression").id("doc-1").document(Map.of("name", "john")));
    }

    @Test
    void shouldAnswerProxyChallengeAndResendBody() throws Exception {
        var connection = connection(proxyConfig()
            .username(Property.ofValue(PROXY_USER))
            .password(Property.ofValue(PROXY_PASSWORD))
            .build()).build();

        try (var client = connection.highLevelClient(runContextFactory.of())) {
            assertThat(client.index(indexRequest()).id(), is("doc-1"));
        }

        assertThat(PROXY_AUTHORIZATIONS, hasItem(EXPECTED_PROXY_AUTH));
        assertThat(BODIES.size(), is(1));
        assertThat(BODIES.getFirst(), containsString("\"name\":\"john\""));
    }

    @Test
    void shouldNeverSendClusterCredentialsAsProxyAuthorization() throws Exception {
        var connection = connection(proxyConfig().build())
            .basicAuth(
                ElasticsearchConnection.BasicAuth.builder()
                    .username(Property.ofValue(CLUSTER_USER))
                    .password(Property.ofValue(CLUSTER_PASSWORD))
                    .build()
            )
            .build();

        try (var client = connection.highLevelClient(runContextFactory.of())) {
            assertThrows(Exception.class, () -> client.index(indexRequest()));
        }

        assertThat(PROXY_AUTHORIZATIONS, not(hasItem(CLUSTER_AUTH)));
        assertThat(BODIES.isEmpty(), is(true));
    }

    @Test
    void shouldRejectSocksProxy() {
        var connection = connection(proxyConfig().type(Property.ofValue(Proxy.Type.SOCKS)).build()).build();

        var exception = assertThrows(IllegalArgumentException.class, () -> connection.client(runContextFactory.of()));
        assertThat(exception.getMessage(), containsString("`proxy.type` must be HTTP"));
    }

    @Test
    void shouldRejectDefaultDirectTypeWithAddress() {
        var connection = connection(ProxyConfiguration.builder()
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(3128))
            .build()).build();

        var exception = assertThrows(IllegalArgumentException.class, () -> connection.client(runContextFactory.of()));
        assertThat(exception.getMessage(), containsString("`proxy.type` must be HTTP"));
    }

    @Test
    void shouldRejectMissingPort() {
        var connection = connection(ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .build()).build();

        var exception = assertThrows(IllegalArgumentException.class, () -> connection.client(runContextFactory.of()));
        assertThat(exception.getMessage(), containsString("`proxy.port` is required"));
    }

    @Test
    void shouldNotContactProxyWhenAddressIsEmpty() throws Exception {
        var connection = connection(ProxyConfiguration.builder().build()).build();

        try (var client = connection.highLevelClient(runContextFactory.of())) {
            // goes straight to the unresolvable host: a connection error, not a proxy 407
            var exception = assertThrows(Exception.class, () -> client.index(indexRequest()));
            // only a direct attempt fails DNS resolution; through the proxy the call would have got a 407 or 200
            var cause = (Throwable) exception;
            while (cause != null && !(cause instanceof java.net.UnknownHostException)) {
                cause = cause.getCause();
            }
            assertThat("expected an UnknownHostException in the cause chain of " + exception, cause, notNullValue());
        }

        assertThat(PROXY_AUTHORIZATIONS.isEmpty(), is(true));
    }
}
