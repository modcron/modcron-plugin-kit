// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A service that says how long to wait in its error answer, not (only) in Retry-After. */
class RetryAfterFromAnswerTest {
  StandIn service;
  final List<Duration> waits = new CopyOnWriteArrayList<>();

  /** Reads {"parameters":{"retry_after":n}}, as Telegram writes it. */
  static final Function<String, Optional<Duration>> FROM_BODY =
      answer -> {
        Matcher m = Pattern.compile("\"retry_after\"\\s*:\\s*(\\d+)").matcher(answer);
        return m.find() ? Optional.of(Duration.ofSeconds(Long.parseLong(m.group(1)))) : Optional.empty();
      };

  static String body(int seconds) {
    return "{\"ok\":false,\"error_code\":429,\"parameters\":{\"retry_after\":" + seconds + "}}";
  }

  @BeforeEach
  void up() throws Exception {
    service = new StandIn();
  }

  @AfterEach
  void down() {
    service.close();
  }

  KitHttp client(Function<String, Optional<Duration>> from) {
    return KitHttp.builder(HttpClient.newBuilder(), service.base())
        .service("Example")
        .waits(waits::add)
        .retryAfterFrom(from)
        .build();
  }

  @Test
  void aWaitInTheAnswerIsWaitedWhenThereIsNoRetryAfter() throws Exception {
    service.then(Reply.of(429, body(7)), Reply.of(200, "{}"));
    try (KitHttp http = client(FROM_BODY);
        KitAnswer a = http.send(KitRequest.post("/send"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(waits).containsExactly(Duration.ofSeconds(7));
    assertThat(service.asked()).hasSize(2);
  }

  @Test
  void retryAfterWinsWhenBothAreThere() throws Exception {
    service.then(Reply.of(429, body(7), "Retry-After", "3"), Reply.of(200, "{}"));
    try (KitHttp http = client(FROM_BODY);
        KitAnswer a = http.send(KitRequest.get("/items"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(waits).containsExactly(Duration.ofSeconds(3));
  }

  @Test
  void aLongerWaitInTheAnswerIsNotWaitedButReported() {
    service.then(Reply.of(429, body(300)));
    try (KitHttp http = client(FROM_BODY)) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.THROTTLED);
                assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(300));
                assertThat(e.getMessage()).contains("asked us to wait 5 minutes");
              });
    }
    assertThat(waits).isEmpty();
  }

  @Test
  void aGatewayAnswersWaitIsReadToo() throws Exception {
    service.then(Reply.of(503, body(2)), Reply.of(200, "{}"));
    try (KitHttp http = client(FROM_BODY);
        KitAnswer a = http.send(KitRequest.get("/items"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(waits).containsExactly(Duration.ofSeconds(2));
  }

  @Test
  void aReaderThatFindsNothingOrThrowsLeavesTheKitsOwnWaits() throws Exception {
    service.then(Reply.of(429, "not json"), Reply.of(429, "{}"), Reply.of(200, "{}"));
    Function<String, Optional<Duration>> fussy =
        answer -> {
          if (answer.startsWith("not")) {
            throw new IllegalArgumentException("not JSON");
          }
          return Optional.empty();
        };
    try (KitHttp http = client(fussy);
        KitAnswer a = http.send(KitRequest.get("/items"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(waits).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));
  }

  @Test
  void withoutAReaderTheAnswerIsNotRead() throws Exception {
    service.then(Reply.of(429, body(7)), Reply.of(200, "{}"));
    try (KitHttp http = client(null);
        KitAnswer a = http.send(KitRequest.get("/items"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(waits).containsExactly(Duration.ofSeconds(1));
  }
}
