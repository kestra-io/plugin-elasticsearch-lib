package io.kestra.plugin.elasticsearch.shared;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.io.ByteArrayInputStream;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.runners.RunContextFactory;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Regression coverage for `trustAllSsl: true` still verifying the hostname against the certificate on httpclient5 5.6+
 * (a null hostname-verification policy with a verifier resolves to BOTH there). The server certificate is self-signed
 * and only valid for DNS:localhost, so reaching it through the 127.0.0.1 IP literal must only work when trustAllSsl is on.
 * The test classpath is pinned to httpclient5 5.6.x in build.gradle so this is actually exercised.
 */
@KestraTest
class TrustAllSslRegressionTest {
    private static HttpsServer server;
    private static int port;

    @Inject
    private RunContextFactory runContextFactory;

    @BeforeAll
    static void beforeAll() throws Exception {
        var keyPairGenerator = KeyPairGenerator.getInstance("RSA");
        keyPairGenerator.initialize(2048);
        var keyPair = keyPairGenerator.generateKeyPair();
        var certificate = selfSignedCertificate(keyPair, "localhost");

        var keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("server", keyPair.getPrivate(), new char[0], new java.security.cert.Certificate[]{certificate});
        var keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, new char[0]);
        var sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManagerFactory.getKeyManagers(), null, null);

        server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(sslContext));
        server.createContext("/", exchange ->
        {
            exchange.getResponseHeaders().set("X-Elastic-Product", "Elasticsearch");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    static void afterAll() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void shouldConnectWhenHostNameIsInCertificate() throws Exception {
        assertThat(ping("https://localhost:" + port, true), is(true));
    }

    @Test
    void shouldConnectWhenHostIsNotInCertificate() throws Exception {
        assertThat(ping("https://127.0.0.1:" + port, true), is(true));
    }

    @Test
    void shouldStillRejectUntrustedCertificateWithoutTrustAllSsl() {
        var exception = assertThrows(Exception.class, () -> ping("https://127.0.0.1:" + port, false));

        Throwable cause = exception;
        while (cause != null && !(cause instanceof javax.net.ssl.SSLException)) {
            cause = cause.getCause();
        }
        assertThat("expected a TLS handshake failure but got " + exception, cause != null, is(true));
    }

    private boolean ping(String host, boolean trustAllSsl) throws Exception {
        var runContext = runContextFactory.of();
        var connection = ElasticsearchConnection.builder()
            .hosts(List.of(host))
            .trustAllSsl(trustAllSsl ? io.kestra.core.models.property.Property.ofValue(true) : null)
            .build();

        try (ElasticsearchClient client = connection.highLevelClient(runContext)) {
            return client.ping().value();
        }
    }

    // Minimal DER-encoded X.509 v3 self-signed certificate (JDK only, nothing checked in).
    private static X509Certificate selfSignedCertificate(KeyPair keyPair, String dnsName) throws Exception {
        var sha256WithRsa = der(0x30, der(0x06, new byte[]{0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B}), der(0x05, new byte[0]));
        var name = der(0x30, der(0x31, der(0x30,
            der(0x06, new byte[]{0x55, 0x04, 0x03}),
            der(0x0C, dnsName.getBytes(StandardCharsets.UTF_8)))));
        var format = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'");
        var now = ZonedDateTime.now(ZoneOffset.UTC);
        var validity = der(0x30,
            der(0x17, now.minusDays(1).format(format).getBytes(StandardCharsets.US_ASCII)),
            der(0x17, now.plusDays(1).format(format).getBytes(StandardCharsets.US_ASCII)));
        var subjectAltName = der(0x30, der(0x30,
            der(0x06, new byte[]{0x55, 0x1D, 0x11}),
            der(0x04, der(0x30, der(0x82, dnsName.getBytes(StandardCharsets.US_ASCII))))));
        var tbs = der(0x30,
            der(0xA0, der(0x02, new byte[]{0x02})),
            der(0x02, BigInteger.valueOf(System.nanoTime()).toByteArray()),
            sha256WithRsa,
            name,
            validity,
            name,
            keyPair.getPublic().getEncoded(),
            der(0xA3, subjectAltName));

        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keyPair.getPrivate());
        signature.update(tbs);
        var signed = signature.sign();
        var bitString = new byte[signed.length + 1];
        System.arraycopy(signed, 0, bitString, 1, signed.length);

        var encoded = der(0x30, tbs, sha256WithRsa, der(0x03, bitString));
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(encoded));
    }

    private static byte[] der(int tag, byte[]... contents) {
        var body = new ByteArrayOutputStream();
        for (var content : contents) {
            body.writeBytes(content);
        }
        var length = body.size();
        var out = new ByteArrayOutputStream();
        out.write(tag);
        if (length < 0x80) {
            out.write(length);
        } else if (length < 0x100) {
            out.write(0x81);
            out.write(length);
        } else {
            out.write(0x82);
            out.write(length >> 8);
            out.write(length & 0xFF);
        }
        out.writeBytes(body.toByteArray());
        return out.toByteArray();
    }
}
