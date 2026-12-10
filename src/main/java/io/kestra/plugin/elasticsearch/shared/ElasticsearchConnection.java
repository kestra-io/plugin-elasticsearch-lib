package io.kestra.plugin.elasticsearch.shared;

import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;

import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.TrustAllStrategy;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.Timeout;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest5_client.Rest5ClientOptions;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.RequestOptions;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * Shared Elasticsearch connection, consumed by both {@code plugin-elasticsearch} (OSS) and
 * {@code plugin-ee-elasticsearch} (EE). Any change here affects both plugins' {@code connection.*}
 * property surface — keep behaviour identical for both.
 */
@SuperBuilder
@NoArgsConstructor
@Getter
public class ElasticsearchConnection {
    private static final int DEFAULT_TARGET_SERVER_VERSION = 8;
    private static final int MAX_SUPPORTED_TARGET_SERVER_VERSION = 9;
    private static final String ACCEPT_HEADER = "Accept";
    private static final String CONTENT_TYPE_HEADER = "Content-Type";
    private static final String COMPATIBLE_MEDIA_TYPE = "application/vnd.elasticsearch+json; compatible-with=%d";

    @Schema(
        title = "Elasticsearch hosts",
        description = "List of HTTP(S) endpoints including scheme and port, e.g. `https://elasticsearch.com:9200`; at least one is required."
    )
    @PluginProperty(dynamic = true, group = "main")
    @NotNull
    @NotEmpty
    private List<String> hosts;

    @Schema(
        title = "Basic authentication",
        description = "Optional HTTP basic auth credentials rendered at runtime."
    )
    @PluginProperty(group = "advanced")
    private BasicAuth basicAuth;

    @Schema(
        title = "Custom HTTP headers",
        description = "Headers sent on every request in `Name: Value` format, e.g. `Authorization: Token XYZ`."
    )
    @PluginProperty(group = "advanced", secret = true)
    private Property<List<String>> headers;

    @Schema(
        title = "HTTP proxy",
        description = """
            Optional HTTP proxy through which every Elasticsearch request is sent. \
            The proxy is used only when `address` is set, and `type` must then be `HTTP` (it defaults to `DIRECT`; `SOCKS` is not supported). \
            `port` is required. When `username` and `password` are set they answer the proxy's `407` challenge only; \
            the cluster `basicAuth` credentials are never sent as proxy credentials (`Proxy-Authorization`). \
            Use `https://` hosts so the request is tunneled with `CONNECT` and the proxy cannot read the `Authorization` header; \
            with an `http://` host the proxy sees it in clear.""",
        example = """
            type: HTTP
            address: proxy.example.com
            port: 3128
            username: proxy-user
            password: "{{ secret('PROXY_PASSWORD') }}"
            """
    )
    @PluginProperty(group = "connection")
    private ProxyConfiguration proxy;

    @Schema(
        title = "Request path prefix",
        description = "Base path prepended to every Elasticsearch endpoint, e.g. `/my/path`. Use only when the cluster is served behind a proxy that requires a prefix; leave empty otherwise."
    )
    @PluginProperty(group = "advanced")
    private Property<String> pathPrefix;

    @Schema(
        title = "Fail on warning headers",
        description = "When true, any response containing Elasticsearch warning headers is treated as an error."
    )
    @PluginProperty(group = "advanced")
    private Property<Boolean> strictDeprecationMode;

    @Schema(
        title = "Trust all SSL certificates",
        description = "**WARNING — SECURITY RISK**: When enabled, disables BOTH TLS certificate validation " +
            "(`TrustAllStrategy`) AND hostname verification (`NoopHostnameVerifier`). This makes the connection " +
            "vulnerable to man-in-the-middle attacks and must never be used in production. " +
            "Prefer configuring a proper truststore for self-signed certificates instead."
    )
    @PluginProperty(group = "advanced")
    private Property<Boolean> trustAllSsl;

    @Schema(
        title = "Target Elasticsearch server major version",
        description = "Major version used for compatibility headers (`Accept` and `Content-Type`). Set to `8` for Elasticsearch 8 clusters or `9` for Elasticsearch 9 clusters."
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Integer> targetServerVersion = Property.ofValue(DEFAULT_TARGET_SERVER_VERSION);

    @Schema(
        title = "Connection timeout",
        description = "Maximum time to wait to establish the TCP connection to an Elasticsearch host. " +
            "When unset, the Elasticsearch client default applies (1 second). A value of `PT0S` means no timeout."
    )
    @PluginProperty(group = "advanced")
    private Property<Duration> connectTimeout;

    @Schema(
        title = "Response timeout",
        description = "Maximum time to wait for a response once the request has been sent. " +
            "When unset, the Elasticsearch client default applies (unbounded), so large bulk requests are not cut off. " +
            "A value of `PT0S` means no timeout. Set a bound (e.g. `PT60S`) to protect against a hung cluster."
    )
    @PluginProperty(group = "advanced")
    private Property<Duration> responseTimeout;

    @SuperBuilder
    @NoArgsConstructor
    @Getter
    public static class BasicAuth {
        @Schema(
            title = "Basic auth username",
            description = "Username for HTTP basic authentication."
        )
        @PluginProperty(group = "connection", secret = true)
        private Property<String> username;

        @Schema(
            title = "Basic auth password",
            description = "Password for HTTP basic authentication."
        )
        @PluginProperty(group = "connection", secret = true)
        private Property<String> password;
    }

    public Rest5Client client(RunContext runContext) throws IllegalVariableEvaluationException {
        var httpHosts = this.httpHosts(runContext);
        var builder = Rest5Client.builder(httpHosts);
        var defaultHeaders = this.headers != null ? this.defaultHeaders(runContext) : null;
        var proxyHost = this.proxyHost(runContext);
        if (proxyHost != null) {
            builder.setProxy(proxyHost);
        }
        var credentialsProvider = this.credentialsProvider(runContext, defaultHeaders, httpHosts, proxyHost);

        builder.setHttpClientConfigCallback(httpClientBuilder ->
        {
            httpClientBuilder.setUserAgent("Kestra/" + runContext.version());
            // first in the chain, so the retry, auth and redirect execs below only ever resend the repeatable buffered copy
            httpClientBuilder.addExecInterceptorFirst(BufferedEntityProducer.class.getSimpleName(), (request, entityProducer, scope, chain, callback) ->
                chain.proceed(request, entityProducer == null ? null : BufferedEntityProducer.of(entityProducer), scope, callback)
            );
            if (credentialsProvider != null) {
                httpClientBuilder.setDefaultCredentialsProvider(credentialsProvider);
            }
        });

        // connect timeout lives on ConnectionConfig (not RequestConfig#setConnectTimeout, deprecated since httpclient5 5.6)
        // left unset, the Rest5ClientBuilder native default applies (connect = 1s, response = unbounded) — no override here would be a silent behavior change
        var rConnectTimeout = runContext.render(this.connectTimeout).as(Duration.class);
        if (rConnectTimeout.isPresent()) {
            var connectTimeout = Timeout.of(rConnectTimeout.get());
            builder.setConnectionConfigCallback(connectionConfigBuilder -> connectionConfigBuilder
                .setConnectTimeout(connectTimeout));
        }

        var rResponseTimeout = runContext.render(this.responseTimeout).as(Duration.class);
        if (rResponseTimeout.isPresent()) {
            var responseTimeout = Timeout.of(rResponseTimeout.get());
            builder.setRequestConfigCallback(requestConfigBuilder -> requestConfigBuilder
                .setResponseTimeout(responseTimeout));
        }

        if (runContext.render(this.trustAllSsl).as(Boolean.class).orElse(false)) {
            runContext.logger().warn(
                "`trustAllSsl` is enabled: TLS certificate and hostname verification are disabled for this Elasticsearch connection. " +
                    "This makes the connection vulnerable to man-in-the-middle attacks and should only be used with self-signed certificates in non-production environments."
            );
            try {
                var sslContext = SSLContexts.custom()
                    .loadTrustMaterial(null, TrustAllStrategy.INSTANCE)
                    .build();

                // policy must be explicit: httpclient5 5.6+ resolves a null policy with a verifier to BOTH, which re-enables the JDK hostname check
                builder.setConnectionManagerCallback(
                    connectionManagerBuilder -> connectionManagerBuilder.setTlsStrategy(
                        new DefaultClientTlsStrategy(sslContext, HostnameVerificationPolicy.CLIENT, NoopHostnameVerifier.INSTANCE)
                    )
                );
            } catch (KeyManagementException | NoSuchAlgorithmException | KeyStoreException e) {
                throw new IllegalArgumentException(e);
            }
        }

        if (defaultHeaders != null) {
            builder.setDefaultHeaders(defaultHeaders);
        }

        if (runContext.render(this.pathPrefix).as(String.class).isPresent()) {
            builder.setPathPrefix(runContext.render(this.pathPrefix).as(String.class).get());
        }

        if (runContext.render(this.strictDeprecationMode).as(Boolean.class).isPresent()) {
            builder.setStrictDeprecationMode(runContext.render(this.strictDeprecationMode).as(Boolean.class).get());
        }

        return builder.build();
    }

    // returns null when no proxy is configured (absent or empty address)
    private HttpHost proxyHost(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.proxy == null) {
            return null;
        }

        var rAddress = runContext.render(this.proxy.getAddress()).as(String.class).orElse("");
        if (rAddress.isEmpty()) {
            return null;
        }

        // core's ProxyConfiguration#type defaults to DIRECT, and the HC5 async client only supports HTTP proxies
        var rType = runContext.render(this.proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (rType != Proxy.Type.HTTP) {
            throw new IllegalArgumentException("`proxy.type` must be HTTP when `proxy.address` is set");
        }

        var rPort = runContext.render(this.proxy.getPort()).as(Integer.class).orElse(null);
        if (rPort == null) {
            throw new IllegalArgumentException("`proxy.port` is required when `proxy.address` is set");
        }
        if (rPort < 1 || rPort > 65535) {
            throw new IllegalArgumentException("`proxy.port` must be between 1 and 65535");
        }

        return new HttpHost("http", rAddress, rPort);
    }

    private BasicCredentialsProvider credentialsProvider(RunContext runContext, Header[] defaultHeaders, HttpHost[] httpHosts, HttpHost proxyHost) throws IllegalVariableEvaluationException {
        var credentialsProvider = new BasicCredentialsProvider();
        var hasCredentials = false;

        if (proxyHost != null) {
            var rUsername = runContext.render(this.proxy.getUsername()).as(String.class).orElse(null);
            var rPassword = runContext.render(this.proxy.getPassword()).as(String.class).orElse(null);
            if ((rUsername == null) != (rPassword == null)) {
                throw new IllegalArgumentException("`proxy.username` and `proxy.password` must be set together");
            }
            if (rUsername != null) {
                credentialsProvider.setCredentials(
                    new AuthScope(proxyHost),
                    new UsernamePasswordCredentials(rUsername, rPassword.toCharArray())
                );
                hasCredentials = true;
            }
        }

        if (this.basicAuth != null && !this.hasAuthorizationHeader(defaultHeaders)) {
            var username = runContext.render(this.basicAuth.username).as(String.class).orElseThrow();
            var password = runContext.render(this.basicAuth.password).as(String.class).orElseThrow();
            var credentials = new UsernamePasswordCredentials(username, password.toCharArray());
            if (proxyHost == null) {
                credentialsProvider.setCredentials(new AuthScope(null, null, -1, null, null), credentials);
            } else {
                // never a wildcard behind a proxy: it would also answer the proxy's 407 with the cluster credentials
                for (var httpHost : httpHosts) {
                    credentialsProvider.setCredentials(new AuthScope(httpHost), credentials);
                }
            }
            hasCredentials = true;
        }

        return hasCredentials ? credentialsProvider : null;
    }

    private boolean hasAuthorizationHeader(Header[] defaultHeaders) {
        if (defaultHeaders == null) {
            return false;
        }

        for (var header : defaultHeaders) {
            if ("Authorization".equalsIgnoreCase(header.getName())) {
                return true;
            }
        }
        return false;
    }

    public ElasticsearchClient highLevelClient(RunContext runContext) throws IllegalVariableEvaluationException {
        // validated before allocating the low-level client: it only needs runContext + targetServerVersion,
        // so an out-of-range version fails fast instead of leaking a started async client (IO reactor + pool)
        var compatibleMediaType = this.compatibleMediaType(runContext);
        var lowLevelClient = client(runContext);

        Rest5ClientTransport transport;
        try {
            var transportOptionsBuilder = new Rest5ClientOptions.Builder(RequestOptions.DEFAULT.toBuilder());
            transportOptionsBuilder.setHeader(ACCEPT_HEADER, compatibleMediaType);
            transportOptionsBuilder.setHeader(CONTENT_TYPE_HEADER, compatibleMediaType);
            var transportOptions = transportOptionsBuilder.build();
            transport = new Rest5ClientTransport(lowLevelClient, new JacksonJsonpMapper(), transportOptions);
        } catch (RuntimeException e) {
            try {
                lowLevelClient.close();
            } catch (IOException closeException) {
                e.addSuppressed(closeException);
            }
            throw e;
        }

        return new ElasticsearchClient(transport);
    }

    private HttpHost[] httpHosts(RunContext runContext) throws IllegalVariableEvaluationException {
        return runContext.render(this.hosts)
            .stream()
            .map(s ->
            {
                var uri = URI.create(s);
                if (uri.getScheme() == null || uri.getHost() == null) {
                    throw new IllegalArgumentException("Invalid Elasticsearch host `" + s + "`, expected a URI with a scheme, e.g. `https://host:9200`");
                }
                return new HttpHost(uri.getScheme(), uri.getHost(), uri.getPort());
            })
            .toArray(HttpHost[]::new);
    }

    private Header[] defaultHeaders(RunContext runContext) throws IllegalVariableEvaluationException {
        return runContext.render(this.headers).asList(String.class)
            .stream()
            .map(header ->
            {
                var nameAndValue = header.split(":", 2);
                if (nameAndValue.length != 2) {
                    throw new IllegalArgumentException("Invalid header format, expected `Name: Value` but got `" + header + "`");
                }
                return new BasicHeader(nameAndValue[0].trim(), nameAndValue[1].trim());
            })
            .toArray(Header[]::new);
    }

    String compatibleMediaType(RunContext runContext) throws IllegalVariableEvaluationException {
        var rTargetServerVersion = runContext.render(this.targetServerVersion).as(Integer.class).orElse(DEFAULT_TARGET_SERVER_VERSION);
        if (rTargetServerVersion < DEFAULT_TARGET_SERVER_VERSION || rTargetServerVersion > MAX_SUPPORTED_TARGET_SERVER_VERSION) {
            throw new IllegalArgumentException("`targetServerVersion` must be 8 or 9");
        }

        return COMPATIBLE_MEDIA_TYPE.formatted(rTargetServerVersion);
    }
}
