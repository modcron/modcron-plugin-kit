// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A certificate that is not trusted, or is not for the address, is its own kind of failure, decided
 * from the cause's type, never tried again, and nothing was sent; any other handshake failure is
 * also "nothing was sent", for a POST too.
 */
class CertificateTest {
  HttpsServer https;
  KeyStore store;
  final AtomicInteger asked = new AtomicInteger();
  final CopyOnWriteArrayList<Duration> waits = new CopyOnWriteArrayList<>();
  Path dir;

  @BeforeEach
  void up() throws Exception {
    dir = Files.createTempDirectory("kit-cert");
    Path file = dir.resolve("server.p12");
    String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
    Process p =
        new ProcessBuilder(
                keytool, "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "san=dns:localhost", "-storetype", "PKCS12",
                "-keystore", file.toString(), "-storepass", "changeit")
            .redirectErrorStream(true)
            .start();
    p.getInputStream().readAllBytes();
    assertThat(p.waitFor()).isZero();
    store = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(file)) {
      store.load(in, "changeit".toCharArray());
    }
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(store, "changeit".toCharArray());
    SSLContext server = SSLContext.getInstance("TLS");
    server.init(kmf.getKeyManagers(), null, null);
    https = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    https.setHttpsConfigurator(new HttpsConfigurator(server));
    https.createContext(
        "/",
        x -> {
          asked.incrementAndGet();
          x.sendResponseHeaders(200, 2);
          try (var out = x.getResponseBody()) {
            out.write("{}".getBytes());
          }
        });
    https.start();
  }

  @AfterEach
  void down() {
    https.stop(0);
  }

  KitHttp client(String host, HttpClient.Builder builder) {
    return KitHttp.builder(builder, "https://" + host + ":" + https.getAddress().getPort())
        .service("Example")
        .waits(waits::add)
        .build();
  }

  /** A client builder that trusts exactly this server's certificate. */
  HttpClient.Builder trustingTheServer() throws Exception {
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tmf.init(store);
    SSLContext c = SSLContext.getInstance("TLS");
    c.init(null, tmf.getTrustManagers(), null);
    return HttpClient.newBuilder().sslContext(c);
  }

  @Test
  void aCertificateNoAuthorityVouchesForIsACertificateFailureNeverTriedAgain() {
    for (KitRequest r : new KitRequest[] {KitRequest.get("/x"), KitRequest.post("/x")}) {
      try (KitHttp http = client("localhost", HttpClient.newBuilder())) {
        assertThatThrownBy(() -> http.send(r))
            .isInstanceOfSatisfying(
                CallFailed.class,
                e -> {
                  assertThat(e.kind()).as(r.method()).isEqualTo(CallFailed.Kind.CERTIFICATE);
                  assertThat(e.kind().outage()).isFalse();
                  assertThat(e.mayHaveBeenCarriedOut()).isFalse();
                  assertThat(e.getMessage())
                      .startsWith("The certificate of Example is not trusted or does not match its address")
                      .endsWith("(nothing was sent)");
                });
      }
    }
    assertThat(asked.get()).isZero();
    assertThat(waits).as("never tried again, even a GET").isEmpty();
  }

  @Test
  void aTrustedCertificateForAnotherNameIsACertificateFailure() throws Exception {
    // trusts the certificate, but it is for "localhost" and the address is 127.0.0.1
    try (KitHttp http = client("127.0.0.1", trustingTheServer())) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.kind()).isEqualTo(CallFailed.Kind.CERTIFICATE));
    }
    assertThat(asked.get()).isZero();
    assertThat(waits).isEmpty();
  }

  @Test
  void aTrustedCertificateForTheRightNameWorks() throws Exception {
    try (KitHttp http = client("localhost", trustingTheServer());
        KitAnswer a = http.send(KitRequest.post("/x"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(asked.get()).isEqualTo(1);
  }

  @Test
  void aHandshakeThatFailsForAnotherReasonSaysNothingWasSentEvenForAPost() throws Exception {
    // TLS spoken to a server that answers plain HTTP: the handshake fails before any request byte
    try (StandIn plain = new StandIn();
        KitHttp http =
            KitHttp.builder(HttpClient.newBuilder(), "https://127.0.0.1:" + plain.base().replaceAll(".*:", ""))
                .service("Example")
                .waits(waits::add)
                .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/x")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.UNREACHABLE);
                assertThat(e.mayHaveBeenCarriedOut()).isFalse();
                assertThat(e.getMessage()).doesNotContain("may or may not");
              });
      assertThat(plain.asked()).as("no request was read").isEmpty();
    }
  }

  @Test
  void optionsIsSentAgainLikeAGet() {
    assertThat(KitRequest.method("OPTIONS", "/x").safeToRepeat()).isTrue();
    assertThat(KitHttp.safeToRepeat("options")).isTrue();
    assertThat(KitHttp.safeToRepeat("PUT")).isFalse();
  }
}
