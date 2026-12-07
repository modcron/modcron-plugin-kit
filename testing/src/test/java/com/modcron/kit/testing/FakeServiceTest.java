// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.testing.FakeService.Answer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The stand-in service itself: scripts, overrides, what it saw, its clock, and its proxy. */
class FakeServiceTest {
  FakeService fake;
  HttpClient client;

  @BeforeEach
  void up() throws IOException {
    fake = FakeService.start();
    client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();
  }

  @AfterEach
  void down() {
    client.shutdownNow();
    fake.close();
  }

  HttpResponse<String> get(String pathAndQuery) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(fake.base() + pathAndQuery)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void itAnswersByMethodAndPathAndRecordsEverythingItGot() throws Exception {
    fake.on("GET", "/items", seen -> Answer.json("{\"q\":\"" + seen.q("after") + "\"}"));
    fake.on("post", "/items", seen -> Answer.status(201, "made " + seen.text()));

    HttpResponse<String> got = get("/items?after=a%20b&x");
    assertThat(got.statusCode()).isEqualTo(200);
    assertThat(got.headers().firstValue("Content-Type")).hasValue("application/json");
    assertThat(got.body()).isEqualTo("{\"q\":\"a b\"}");

    HttpResponse<String> made =
        client.send(
            HttpRequest.newBuilder(URI.create(fake.base() + "/items"))
                .header("X-Key", "k1")
                .POST(HttpRequest.BodyPublishers.ofString("{\"n\":1}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(made.statusCode()).isEqualTo(201);
    assertThat(made.body()).isEqualTo("made {\"n\":1}");

    assertThat(fake.seen()).hasSize(2);
    var first = fake.seen().getFirst();
    assertThat(first.method()).isEqualTo("GET");
    assertThat(first.path()).isEqualTo("/items");
    assertThat(first.query()).containsEntry("after", "a b").containsEntry("x", "");
    var post = fake.seen("POST", "/items").getFirst();
    assertThat(post.header("x-key")).isEqualTo("k1");
    assertThat(post.text()).isEqualTo("{\"n\":1}");
    assertThat(fake.trail()).containsExactly("GET /items {after=a b, x=}", "POST /items");
  }

  @Test
  void aRequestNoScriptAnswersGets404NamingIt() throws Exception {
    HttpResponse<String> got = get("/nothing?x=1");
    assertThat(got.statusCode()).isEqualTo(404);
    assertThat(got.body()).isEqualTo("The fake has no script for GET /nothing");
    assertThat(fake.seen()).hasSize(1);
  }

  @Test
  void aScriptThatFailsGives500WithItsWords() throws Exception {
    fake.on(
        "GET",
        "/broken",
        seen -> {
          throw new IllegalStateException("no such item");
        });
    HttpResponse<String> got = get("/broken");
    assertThat(got.statusCode()).isEqualTo(500);
    assertThat(got.body()).contains("The fake's script failed").contains("no such item");
  }

  @Test
  void anOverrideAnswersUntilClearedThenTheScriptAgain() throws Exception {
    fake.on("GET", "/items", seen -> Answer.json("{}"));
    fake.override("GET", "/items", seen -> Answer.status(503, "down").header("Retry-After", "7"));
    HttpResponse<String> down = get("/items");
    assertThat(down.statusCode()).isEqualTo(503);
    assertThat(down.headers().firstValue("Retry-After")).hasValue("7");
    fake.clearOverrides();
    assertThat(get("/items").statusCode()).isEqualTo(200);
  }

  @Test
  void aHeldBackAnswerGoesOutOnlyWhenTheClockHasMovedFarEnough() throws Exception {
    fake.on("GET", "/slow", seen -> Answer.json("{\"late\":true}").after(Duration.ofSeconds(30)));
    CompletableFuture<HttpResponse<String>> got =
        client.sendAsync(
            HttpRequest.newBuilder(URI.create(fake.base() + "/slow")).build(),
            HttpResponse.BodyHandlers.ofString());
    awaitSeen(1);
    fake.clock().advance(Duration.ofSeconds(29));
    Thread.sleep(300);
    assertThat(got).isNotDone();
    fake.clock().advance(Duration.ofSeconds(1));
    assertThat(got.get(5, TimeUnit.SECONDS).body()).isEqualTo("{\"late\":true}");
  }

  @Test
  void aDroppedAnswerClosesTheConnectionWithNoAnswer() {
    fake.on("GET", "/gone", seen -> Answer.dropped());
    assertThatThrownBy(() -> get("/gone")).isInstanceOf(IOException.class);
    // the JDK's client itself sends a GET again on a dropped connection, a few times
    assertThat(fake.seen()).isNotEmpty().allMatch(s -> s.path().equals("/gone"));
  }

  @Test
  void aSilentServiceLetsTheCallersTimeLimitPass() throws Exception {
    fake.on("GET", "/silent", seen -> Answer.silent());
    long began = System.nanoTime();
    assertThatThrownBy(() ->
            client.send(
                HttpRequest.newBuilder(URI.create(fake.base() + "/silent"))
                    .timeout(Duration.ofMillis(500))
                    .build(),
                HttpResponse.BodyHandlers.ofString()))
        .isInstanceOf(HttpTimeoutException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofSeconds(5));
  }

  @Test
  void aSilentAnswerIsLetGoWhenTheFakeCloses() throws Exception {
    fake.on("GET", "/silent", seen -> Answer.silent());
    CompletableFuture<HttpResponse<String>> got =
        client.sendAsync(
            HttpRequest.newBuilder(URI.create(fake.base() + "/silent")).build(),
            HttpResponse.BodyHandlers.ofString());
    awaitSeen(1);
    fake.close();
    assertThatThrownBy(() -> got.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IOException.class);
  }

  @Test
  void aGeneratedAnswerHasExactlyItsSizeAndNoLength() throws Exception {
    long size = 3L * 1024 * 1024 + 7;
    fake.on("GET", "/big", seen -> Answer.generated("{\"text\":\"", size, "\"}"));
    HttpResponse<InputStream> got =
        client.send(
            HttpRequest.newBuilder(URI.create(fake.base() + "/big")).build(),
            HttpResponse.BodyHandlers.ofInputStream());
    assertThat(got.headers().firstValue("Content-Length")).isEmpty();
    byte[] head = new byte[9];
    long total;
    byte last = 0;
    try (InputStream in = got.body()) {
      total = in.readNBytes(head, 0, head.length);
      byte[] buf = new byte[64 * 1024];
      for (int n; (n = in.read(buf)) > 0; ) {
        total += n;
        last = buf[n - 1];
      }
    }
    assertThat(total).isEqualTo(size);
    assertThat(new String(head, StandardCharsets.UTF_8)).isEqualTo("{\"text\":\"");
    assertThat((char) last).isEqualTo('}');
  }

  @Test
  void throughItsProxyTheFakeIsReachedUnderANameOnlyTheProxyKnows() throws Exception {
    fake.on("GET", "/items", seen -> Answer.json("{\"via\":\"proxy\"}"));
    var proxy = fake.proxy();
    assertThat(fake.proxy()).isSameAs(proxy);
    HttpClient viaProxy =
        HttpClient.newBuilder()
            .proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", proxy.port())))
            .build();
    try {
      String address = fake.baseThroughProxy("api.example.test") + "/items";
      HttpResponse<String> got =
          viaProxy.send(
              HttpRequest.newBuilder(URI.create(address)).build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(got.body()).isEqualTo("{\"via\":\"proxy\"}");
      assertThat(proxy.asked())
          .anySatisfy(a -> assertThat(a.target()).contains("api.example.test:" + fake.port()));
    } finally {
      viaProxy.shutdownNow();
    }
  }

  void awaitSeen(int n) throws InterruptedException {
    long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (fake.seen().size() < n) {
      if (System.nanoTime() > end) {
        throw new AssertionError("The fake saw " + fake.trail());
      }
      Thread.sleep(10);
    }
  }
}
