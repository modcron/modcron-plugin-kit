// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A service's error answers in its own words, the failure's kind and the kit's additions kept. */
class ErrorWordsTest {
  StandIn service;
  final List<Duration> waits = new CopyOnWriteArrayList<>();
  final List<String> lines = new CopyOnWriteArrayList<>();

  /** Telegram's way: "Telegram answered 403: <description>" when the answer has one. */
  static final BiFunction<Integer, String, String> WORDS =
      (status, answer) -> {
        Matcher m = Pattern.compile("\"description\"\\s*:\\s*\"([^\"]*)\"").matcher(answer);
        return m.find() ? "Example answered " + status + ": " + m.group(1) : null;
      };

  static String body(String description) {
    return "{\"ok\":false,\"description\":\"" + description + "\"}";
  }

  @BeforeEach
  void up() throws Exception {
    service = new StandIn();
  }

  @AfterEach
  void down() {
    service.close();
  }

  KitHttp.Builder client() {
    return KitHttp.builder(HttpClient.newBuilder(), service.base())
        .service("Example")
        .waits(waits::add)
        .log(new KitHttpTest.Lines(lines))
        .errorWords(WORDS);
  }

  @Test
  void aRefusalIsInTheServicesWordsAndKeepsItsKind() {
    service.then(Reply.of(403, body("Forbidden: bot was blocked by the user")));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.getMessage())
                    .isEqualTo("Example answered 403: Forbidden: bot was blocked by the user");
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.SIGN_IN_REFUSED);
                assertThat(e.status()).isEqualTo(403);
                assertThat(e.mayHaveBeenCarriedOut()).isFalse();
                assertThat(e.answer()).contains("\"description\"");
              });
    }
  }

  @Test
  void aSendThatMayHaveArrivedStillSaysSo() {
    service.then(Reply.of(502, body("Bad Gateway")));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.getMessage())
                    .isEqualTo("Example answered 502: Bad Gateway" + KitHttp.NOT_REPEATED);
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.UNAVAILABLE);
                assertThat(e.mayHaveBeenCarriedOut()).isTrue();
              });
    }
    assertThat(service.asked()).hasSize(1);
  }

  @Test
  void triesAndTheirLogLinesUseTheWordsToo() {
    service.otherwise(Reply.of(503, body("Service Unavailable: restarting")));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/items")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e ->
                  assertThat(e.getMessage())
                      .isEqualTo("Example answered 503: Service Unavailable: restarting (5 tries)"));
    }
    assertThat(lines)
        .anyMatch(
            l ->
                l.startsWith("Example answered 503: Service Unavailable: restarting; waiting 1 second")
                    && l.endsWith("(try 2 of 5)"));
  }

  @Test
  void aThrottleKeepsItsWaitAndSaysIt() {
    service.then(Reply.of(429, body("Too Many Requests: retry after 300"), "Retry-After", "300"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.getMessage())
                    .isEqualTo(
                        "Example answered 429: Too Many Requests: retry after 300; it asked us to"
                            + " wait 5 minutes, longer than a call waits (60 seconds)");
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.THROTTLED);
                assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(300));
              });
    }
    service.otherwise(Reply.of(429, body("Too Many Requests: retry after 2"), "Retry-After", "2"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/items")))
          .hasMessage(
              "Example answered 429: Too Many Requests: retry after 2 (still after 5 tries); it"
                  + " asked us to wait 2 seconds");
    }
  }

  @Test
  void simulatedItSaysWhatARealRunWouldDo() {
    service.then(Reply.of(429, body("Too Many Requests: retry after 30"), "Retry-After", "30"));
    try (KitHttp http = client().simulating(true).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .hasMessage(
              "Example answered 429: Too Many Requests: retry after 30; it asked us to wait 30"
                  + " seconds; a real run would wait and try again");
    }
  }

  @Test
  void withoutWordsOrWithAReaderThatThrowsTheKitsOwnStay() {
    service.then(Reply.of(400, "no such thing"), Reply.of(400, body("x")));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/a")))
          .hasMessage("Example answered 400 Bad Request: no such thing");
    }
    try (KitHttp http =
        client()
            .errorWords(
                (status, answer) -> {
                  throw new IllegalStateException("cannot read");
                })
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/a")))
          .hasMessage("Example answered 400 Bad Request: " + body("x"));
    }
  }

  @Test
  void aSecretInTheWordsIsBlanked() {
    service.then(Reply.of(400, body("Bad Request: token tok-123456 is wrong")));
    try (KitHttp http = client().secret("tok-123456").build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/a")))
          .hasMessage("Example answered 400: Bad Request: token ***** is wrong");
    }
    service.then(Reply.of(400, "{}"));
    try (KitHttp http =
        client().secret("tok-123456").errorWords((st, a) -> "it said tok-123456").build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/a"))).hasMessage("it said *****");
    }
  }
}
