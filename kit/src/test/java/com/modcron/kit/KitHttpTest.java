// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.MemoryLease;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

class KitHttpTest {
  StandIn service;
  final List<Duration> waits = new CopyOnWriteArrayList<>();
  final List<String> lines = new CopyOnWriteArrayList<>();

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
        .log(new Lines(lines));
  }

  @Test
  void aGetIsTriedAgainAfter503AndGetsTheAnswer() throws Exception {
    service.then(Reply.of(503, "busy"), Reply.of(200, "{\"ok\":true}"));
    try (KitHttp http = client().build();
        KitAnswer a = http.send(KitRequest.get("/items"))) {
      assertThat(a.json().path("ok").asBoolean()).isTrue();
    }
    assertThat(service.asked()).hasSize(2);
    assertThat(waits).containsExactly(Duration.ofSeconds(1));
    assertThat(lines).anyMatch(l -> l.contains("Example answered 503") && l.contains("try 2 of 5"));
  }

  @Test
  void aHeadThatSaysALengthIsAnsweredAtOnceWithNoBodyReadAndNoRetry() throws Exception {
    // a raw server: the JDK's own would write Content-Length: 0 for a HEAD
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    try (ServerSocket raw = new ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
      Thread t =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      while (true) {
                        try (var c = raw.accept()) {
                          var in = c.getInputStream();
                          int n = 0;
                          while (n < 4) { // to the blank line ending the request head
                            int b = in.read();
                            if (b < 0) break;
                            n = b == (n % 2 == 0 ? '\r' : '\n') ? n + 1 : 0;
                          }
                          calls.incrementAndGet();
                          c.getOutputStream()
                              .write(
                                  "HTTP/1.1 200 OK\r\nContent-Length: 10\r\nX-Tag: t1\r\n\r\n"
                                      .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                          c.getOutputStream().flush();
                        }
                      }
                    } catch (java.io.IOException e) {
                      // closed
                    }
                  });
      try (KitHttp http =
              KitHttp.builder(HttpClient.newBuilder(), "http://127.0.0.1:" + raw.getLocalPort())
                  .service("Example")
                  .waits(waits::add)
                  .log(new Lines(lines))
                  .build();
          KitAnswer a = http.send(KitRequest.head("/thing"))) {
        assertThat(a.status()).isEqualTo(200);
        assertThat(a.text()).isEmpty();
        assertThat(a.header("x-tag")).isEqualTo("t1");
      }
      assertThat(calls.get()).as("one call, no retry").isEqualTo(1);
      assertThat(waits).isEmpty();
      t.interrupt();
    }
  }

  @Test
  void a204And304AnswerAtOnceWithNoBodyReadAndNoRetry() throws Exception {
    for (int status : new int[] {204, 304}) {
      service.then(Reply.of(status, ""));
      int before = service.asked().size();
      try (KitHttp http = client().build();
          KitAnswer a = http.send(KitRequest.get("/thing"))) {
        assertThat(a.status()).isEqualTo(status);
        assertThat(a.text()).isEmpty();
      }
      assertThat(service.asked()).as(status + ": one call").hasSize(before + 1);
    }
    assertThat(waits).isEmpty();
  }

  @Test
  void aPostIsNeverSentAgainAfterA5xx() {
    for (int status : new int[] {500, 502, 503, 504}) {
      service.then(Reply.of(status, "oops"));
      try (KitHttp http = client().build()) {
        int before = service.asked().size();
        assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
            .isInstanceOfSatisfying(
                CallFailed.class,
                e -> {
                  assertThat(e.kind()).isEqualTo(CallFailed.Kind.UNAVAILABLE);
                  assertThat(e.mayHaveBeenCarriedOut()).isTrue();
                  assertThat(e.getMessage()).endsWith(KitHttp.NOT_REPEATED);
                });
        assertThat(service.asked()).hasSize(before + 1);
      }
    }
    assertThat(waits).isEmpty();
  }

  @Test
  void aPatchIsNeverSentAgainAfterALostConnection() {
    service.then(Reply.dropped());
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.patch("/item/1")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.NO_ANSWER);
                assertThat(e.mayHaveBeenCarriedOut()).isTrue();
                assertThat(e.getMessage()).contains("may or may not have been carried out");
              });
    }
    assertThat(service.asked()).hasSize(1);
  }

  @Test
  void aGetIsTriedAgainAfterALostConnection() throws Exception {
    service.then(Reply.dropped(), Reply.of(200, "{}"));
    try (KitHttp http = client().build();
        KitAnswer a = http.send(KitRequest.get("/items"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(service.asked()).hasSize(2);
  }

  @Test
  void aPostThatGetsNoAnswerInTimeIsNotSentAgainAndAGetIs() throws Exception {
    service.then(Reply.silent());
    try (KitHttp http = client().timeout(Duration.ofMillis(300)).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.NO_ANSWER);
                assertThat(e.getMessage()).startsWith("Example did not answer within 1 second");
                assertThat(e.mayHaveBeenCarriedOut()).isTrue();
              });
      assertThat(service.asked()).hasSize(1);
    }
    try (StandIn slow = new StandIn()) {
      slow.then(Reply.silent(), Reply.of(200, "{}"));
      try (KitHttp http =
              KitHttp.builder(HttpClient.newBuilder(), slow.base())
                  .waits(waits::add)
                  .timeout(Duration.ofMillis(300))
                  .build();
          KitAnswer a = http.send(KitRequest.get("/items"))) {
        assertThat(a.status()).isEqualTo(200);
      }
      assertThat(slow.asked()).hasSize(2);
    }
  }

  @Test
  void aPostThatNeverReachedTheServiceIsTriedAgain() throws Exception {
    int closed;
    try (ServerSocket s = new ServerSocket(0)) {
      closed = s.getLocalPort();
    }
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), "http://127.0.0.1:" + closed)
            .service("Example")
            .waits(waits::add)
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.UNREACHABLE);
                assertThat(e.mayHaveBeenCarriedOut()).isFalse();
                assertThat(e.getMessage())
                    .startsWith("Could not reach Example at 127.0.0.1:")
                    .contains("the connection was refused (nothing was sent)")
                    .doesNotContain("Exception");
              });
    }
    assertThat(waits)
        .containsExactly(
            Duration.ofSeconds(1),
            Duration.ofSeconds(2),
            Duration.ofSeconds(4),
            Duration.ofSeconds(8));
  }

  @Test
  void a429IsTriedAgainForAnyMethodAfterRetryAfter() throws Exception {
    service.then(Reply.of(429, "slow down", "Retry-After", "3"), Reply.of(201, "{}"));
    try (KitHttp http = client().build();
        KitAnswer a = http.send(KitRequest.post("/send"))) {
      assertThat(a.status()).isEqualTo(201);
    }
    assertThat(waits).containsExactly(Duration.ofSeconds(3));
    assertThat(service.asked()).hasSize(2);
  }

  @Test
  void theHookRunsBeforeEveryTryTheFirstAndEachOneSentAgain() throws Exception {
    service.then(Reply.of(429, "slow down", "Retry-After", "3"), Reply.of(200, "{}"));
    List<String> turns = new CopyOnWriteArrayList<>();
    try (KitHttp http =
            client()
                .beforeTry((r, attempt) -> turns.add(attempt + " " + r.path + " asked " + service.asked().size()))
                .build();
        KitAnswer a = http.send(KitRequest.get("/items"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    // each try took its turn before it was sent: the first with nothing asked yet, the second after
    // the 429 and its wait, with one asked
    assertThat(turns).containsExactly("1 /items asked 0", "2 /items asked 1");
  }

  @Test
  void aHookEndedByAStopEndsTheCallAsStopped() {
    try (KitHttp http =
        client()
            .beforeTry(
                (r, attempt) -> {
                  throw new InterruptedException("stopping");
                })
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.kind()).isEqualTo(CallFailed.Kind.STOPPED));
    }
    assertThat(service.asked()).isEmpty();
    Thread.interrupted(); // the stop's flag is the test thread's own: cleared
  }

  @Test
  void a429AsADateIsReadAgainstTheClock() throws Exception {
    Instant now = Instant.parse("2026-12-06T10:00:00Z");
    String date =
        DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(7).atZone(ZoneOffset.UTC));
    service.then(Reply.of(429, "", "Retry-After", date), Reply.of(200, "{}"));
    try (KitHttp http = client().clock(() -> now).build();
        KitAnswer a = http.send(KitRequest.get("/x"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(waits).containsExactly(Duration.ofSeconds(7));
  }

  @Test
  void throttlingGivesUpAfterFiveTriesWaitingLongerEachTime() {
    service.otherwise(Reply.of(429, "slow down"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.THROTTLED);
                assertThat(e.getMessage()).contains("after 5 tries");
              });
    }
    assertThat(service.asked()).hasSize(5);
    assertThat(waits)
        .containsExactly(
            Duration.ofSeconds(1),
            Duration.ofSeconds(2),
            Duration.ofSeconds(4),
            Duration.ofSeconds(8));
  }

  @Test
  void aWaitLongerThanAMinuteIsNotWaitedButSaid() {
    service.then(Reply.of(429, "", "Retry-After", "120"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.THROTTLED);
                assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(120));
                assertThat(e.getMessage()).contains("asked us to wait 2 minutes");
              });
    }
    assertThat(waits).isEmpty();
    assertThat(service.asked()).hasSize(1);
  }

  @Test
  void otherErrorsAreNotTriedAgainAndQuoteTheAnswer() {
    service.then(Reply.of(404, "{\"error\":\"no such chat\"}"), Reply.of(403, "nope"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/chat/1")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.REFUSED);
                assertThat(e.status()).isEqualTo(404);
                assertThat(e.getMessage())
                    .isEqualTo("Example answered 404 Not Found: {\"error\":\"no such chat\"}");
                assertThat(e.answer()).isEqualTo("{\"error\":\"no such chat\"}");
              });
      assertThatThrownBy(() -> http.send(KitRequest.get("/chat/1")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> assertThat(e.kind()).isEqualTo(CallFailed.Kind.SIGN_IN_REFUSED));
    }
    assertThat(service.asked()).hasSize(2);
  }

  @Test
  void a401AsksForAFreshTokenOnceForASafeCallOnly() throws Exception {
    List<String> refused = new ArrayList<>();
    String[] token = {"old-token"};
    Tokens tokens =
        new Tokens() {
          @Override
          public String token() {
            return token[0];
          }

          @Override
          public void refused(String t) {
            refused.add(t);
            token[0] = "new-token";
          }
        };
    service.then(Reply.of(401, ""), Reply.of(200, "{}"), Reply.of(401, ""));
    try (KitHttp http = client().bearer(tokens).build()) {
      try (KitAnswer a = http.send(KitRequest.get("/me"))) {
        assertThat(a.status()).isEqualTo(200);
      }
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> assertThat(e.kind()).isEqualTo(CallFailed.Kind.SIGN_IN_REFUSED));
    }
    assertThat(refused).containsExactly("old-token");
    assertThat(service.asked().stream().map(a -> a.header("Authorization")))
        .containsExactly("Bearer old-token", "Bearer new-token", "Bearer new-token");
  }

  @Test
  void anAnswerOverTheCapIsAnErrorInWordsWithOrWithoutALength() {
    service.then(Reply.of(200, "x".repeat(2000)), Reply.chunked(5000));
    try (KitHttp http = client().answerCap(1000).build()) {
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> http.send(KitRequest.get("/big")))
            .isInstanceOfSatisfying(
                CallFailed.class,
                e -> {
                  assertThat(e.kind()).isEqualTo(CallFailed.Kind.TOO_LARGE);
                  assertThat(e.getMessage())
                      .isEqualTo(
                          "The answer from Example is larger than 1000 bytes, the most this node"
                              + " reads");
                });
      }
    }
    assertThat(service.asked()).hasSize(2);
  }

  @Test
  void anAttachmentHasItsOwnCap() throws Exception {
    service.then(Reply.chunked(300_000), Reply.chunked(300_000));
    try (KitHttp http = client().answerCap(100_000).attachmentCap(1024 * 1024).build()) {
      try (KitAnswer a = http.send(KitRequest.get("/file").asAttachment())) {
        assertThat(a.size()).isEqualTo(300_000);
      }
      assertThatThrownBy(() -> http.send(KitRequest.get("/file")))
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.kind()).isEqualTo(CallFailed.Kind.TOO_LARGE));
    }
  }

  @Test
  void callsStayUnderTheBaseAddressAndNothingElseIsSent() throws Exception {
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), service.base() + "/v1/")
            .waits(waits::add)
            .build()) {
      for (String bad :
          List.of(
              "/../admin",
              "/a/%2e%2e/b",
              "/a/.%2E/b",
              "/a/..;x/b",
              "/a%2fb",
              "/a%5Cb",
              "/a\\b",
              "//evil.example/x",
              "/x#frag",
              "https://evil.example/v1/x",
              service.base() + "/v2/x",
              service.base() + "/v1x",
              "http://user:pw@127.0.0.1:" + service.port() + "/v1/x",
              "relative")) {
        assertThatThrownBy(() -> http.send(KitRequest.get(bad)))
            .as(bad)
            .isInstanceOfSatisfying(
                CallFailed.class,
                e -> assertThat(e.kind()).isEqualTo(CallFailed.Kind.NOT_ON_SERVICE));
      }
      assertThat(service.asked()).isEmpty();
      try (KitAnswer a =
          http.send(KitRequest.get(service.base() + "/v1/items?page=2").query("q", "a b/c"))) {
        assertThat(a.status()).isEqualTo(200);
      }
      try (KitAnswer a = http.send(KitRequest.get("/items").query("q", "x&y"))) {
        assertThat(a.status()).isEqualTo(200);
      }
    }
    assertThat(service.asked().stream().map(a -> a.path() + "?" + a.query()))
        .containsExactly("/v1/items?page=2&q=a%20b%2Fc", "/v1/items?q=x%26y");
  }

  @Test
  void aBaseAddressWithUserInfoIsRefused() {
    assertThatThrownBy(() -> BaseAddress.of("https://me:secret@api.example.com"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("secret");
    assertThatThrownBy(() -> BaseAddress.of("ftp://api.example.com"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(BaseAddress.staysUnder("/send?to=../x")).isTrue();
    assertThat(BaseAddress.staysUnder("/../x")).isFalse();
  }

  /**
   * The JDK's exception for a call that failed on the way may name the address, and with it a secret
   * in its path: it is not kept as the cause, where a stack in a log would show it.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"dropped", "unreachable"})
  void aCallThatFailsOnTheWayKeepsNoCause(String how) {
    String token = "123456:AAH-secret-token";
    String base = service.base();
    if (how.equals("dropped")) {
      service.then(Reply.dropped());
    } else {
      service.close();
    }
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), base + "/bot" + token)
            .service("Example")
            .secret(token)
            .waits(waits::add)
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e ->
                  assertThat(e.kind())
                      .isEqualTo(
                          how.equals("dropped")
                              ? CallFailed.Kind.NO_ANSWER
                              : CallFailed.Kind.UNREACHABLE))
          .hasNoCause()
          .hasMessageNotContaining(token);
    }
  }

  @Test
  void secretsAreBlankedInErrorsAnswersAndLogLines() {
    String token = "123456:AAH-secret-token";
    service.then(
        Reply.of(503, "busy"),
        Reply.of(400, "{\"description\":\"bad token " + token + "\",\"key\":\"api-key-9\"}"));
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), service.base() + "/bot" + token)
            .service("Example")
            .secret(token)
            .waits(waits::add)
            .log(new Lines(lines))
            .build()) {
      assertThatThrownBy(
              () -> http.send(KitRequest.get("/getMe").secretHeader("X-Key", "api-key-9")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.getMessage())
                    .doesNotContain(token)
                    .doesNotContain("api-key-9")
                    .contains("*****");
                assertThat(e.answer()).doesNotContain(token).doesNotContain("api-key-9");
                assertThat(e.getCause()).isNull();
              });
      assertThatThrownBy(() -> http.send(KitRequest.get("/../x")))
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.getMessage()).doesNotContain(token));
    }
    assertThat(lines).isNotEmpty().allMatch(l -> !l.contains(token));
  }

  @Test
  void aBasicSignInIsBlankedAsPasswordAndAsItsEncoding() {
    service.then(Reply.of(400, "echo Basic dXNlcjpzM2NyZXQtcHc= and s3cret-pw"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x").basic("user", "s3cret-pw")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e ->
                  assertThat(e.getMessage())
                      .doesNotContain("s3cret-pw")
                      .doesNotContain("dXNlcjpzM2NyZXQtcHc="));
    }
  }

  @Test
  void simulatedItTriesOnceAndSaysWhatARealRunWouldDo() throws Exception {
    service.then(Reply.of(429, "", "Retry-After", "30"), Reply.of(503, ""), Reply.of(503, ""));
    try (KitHttp http = client().simulating(true).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .hasMessage(
              "Example is throttling calls (429 Too Many Requests) and asked us to wait 30"
                  + " seconds; a real run would wait and try again");
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .hasMessage("Example answered 503 Service Unavailable; a real run would try again");
      assertThatThrownBy(() -> http.send(KitRequest.post("/x")))
          .hasMessage("Example answered 503 Service Unavailable" + KitHttp.NOT_REPEATED);
    }
    int closed;
    try (ServerSocket s = new ServerSocket(0)) {
      closed = s.getLocalPort();
    }
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), "http://127.0.0.1:" + closed)
            .service("Example")
            .simulating(true)
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .hasMessageStartingWith("Could not reach Example")
          .hasMessageEndingWith("(nothing was sent); a real run would try again");
    }
    assertThat(service.asked()).hasSize(3);
    assertThat(waits).isEmpty();
  }

  @Test
  void aStopEndsTheWaitBetweenTries() {
    service.otherwise(Reply.of(503, ""));
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), service.base())
            .waits(d -> {
              throw new InterruptedException("stopping");
            })
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.kind()).isEqualTo(CallFailed.Kind.STOPPED));
    }
    assertThat(Thread.interrupted()).isTrue();
    assertThat(service.asked()).hasSize(1);
  }

  @Test
  void theAnswerIsHeldUnderWorkingMemoryAndGivenBack() throws Exception {
    Ledger memory = new Ledger();
    service.then(Reply.of(200, "{\"a\":[1,2,3]}"), Reply.chunked(200_000));
    try (KitHttp http = client().memory(memory).build()) {
      try (KitAnswer a = http.send(KitRequest.get("/x"))) {
        assertThat(memory.held).isEqualTo(13 + 16);
        a.json();
        // what the parsed tree takes is the node's own tree, counted from the text itself
        assertThat(memory.held)
            .isEqualTo(13 + 16 + JsonTreeEstimate.parts("{\"a\":[1,2,3]}").orElseThrow().ownCopy());
      }
      assertThat(memory.held).isZero();
      try (KitAnswer a = http.send(KitRequest.get("/x"))) {
        assertThat(memory.held).isGreaterThanOrEqualTo(2 * 200_000L);
      }
      assertThat(memory.held).isZero();
    }
  }

  @Test
  void noWorkingMemoryIsARefusalAndTheConnectionIsLetGo() {
    service.otherwise(Reply.of(200, "{}"));
    NodeMemory none =
        new NodeMemory() {
          @Override
          public MemoryLease reserve(long bytes) {
            throw new Overloaded("No working memory now");
          }

          @Override
          public MemoryLease reserve(long bytes, Duration wait) {
            return reserve(bytes);
          }
        };
    try (KitHttp http = client().memory(none).build()) {
      for (int i = 0; i < 3; i++) {
        assertThatThrownBy(() -> http.send(KitRequest.get("/x"))).isInstanceOf(Overloaded.class);
      }
    }
    assertThat(service.asked()).hasSize(3);
  }

  @Test
  void aJsonBodyIsSentWithItsType() throws Exception {
    try (KitHttp http = client().header("User-Agent", "kit-test").build();
        KitAnswer a =
            http.send(
                KitRequest.post("/send")
                    .json(JsonNodeFactory.instance.objectNode().put("text", "hi")))) {
      assertThat(a.status()).isEqualTo(200);
    }
    StandIn.Asked asked = service.asked().getFirst();
    assertThat(asked.method()).isEqualTo("POST");
    assertThat(asked.header("Content-Type")).isEqualTo("application/json");
    assertThat(asked.header("User-Agent")).isEqualTo("kit-test");
    assertThat(asked.body()).isEqualTo("{\"text\":\"hi\"}");
  }

  @Test
  void anAnswerThatIsNotJsonSaysSo() throws Exception {
    service.then(Reply.of(200, "<html>", "Content-Type", "text/html"));
    try (KitHttp http = client().build();
        KitAnswer a = http.send(KitRequest.get("/x"))) {
      assertThatThrownBy(a::json)
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.kind()).isEqualTo(CallFailed.Kind.NOT_JSON))
          .hasMessage("The answer from Example is not JSON (text/html)");
    }
  }

  /**
   * Working memory with a share, as a server's: a reservation that fits is given, a larger one only
   * alone (nothing else held); a lease that grows is alone while it is the only one.
   */
  static final class Share implements NodeMemory {
    final long share;
    long held;
    long most;
    final List<Long> alone = new ArrayList<>();
    boolean waited;
    Duration waitedFor;

    Share(long share) {
      this.share = share;
    }

    @Override
    public long share() {
      return share;
    }

    void take(long bytes, long mine) {
      if (held + bytes <= share) {
        held += bytes;
      } else if (held == mine) {
        held += bytes;
        alone.add(bytes);
      } else {
        throw new Overloaded("No working memory for " + bytes + " bytes now");
      }
      most = Math.max(most, held);
    }

    @Override
    public MemoryLease reserve(long bytes) {
      take(bytes, 0);
      long[] mine = {bytes};
      return new MemoryLease() {
        @Override
        public long bytes() {
          return mine[0];
        }

        @Override
        public void grow(long more) {
          take(more, mine[0]);
          mine[0] += more;
        }

        @Override
        public com.modcron.node.Attachment attachment(String name, String type, byte[] b) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
          held -= mine[0];
          mine[0] = 0;
        }
      };
    }

    @Override
    public MemoryLease reserve(long bytes, Duration wait) {
      waited = true;
      waitedFor = wait;
      return reserve(bytes);
    }
  }

  @Test
  void anAnswerOfUnknownLengthLargerThanTheShareIsReadUnderOneLeaseThatGrows() throws Exception {
    long size = 3L * 1024 * 1024;
    Share share = new Share(1024 * 1024);
    service.then(Reply.chunked(size));
    try (KitHttp http = client().memory(share).build();
        KitAnswer a = http.send(KitRequest.get("/big").asAttachment())) {
      assertThat(a.size()).isEqualTo(size);
      // the pieces and the array they are joined in, and a step at most
      assertThat(share.most).isBetween(2 * size, 2 * size + AnswerMemory.STEP);
    }
    assertThat(share.held).isZero();
  }

  @Test
  void theJoinPastTheShareIsCountedAsTwiceTheAnswer() throws Exception {
    long size = 3L * 1024 * 1024;
    Share share = new Share(4L * 1024 * 1024);
    service.then(Reply.chunked(size));
    try (KitHttp http = client().memory(share).build();
        KitAnswer a = http.send(KitRequest.get("/big"))) {
      assertThat(a.size()).isEqualTo(size);
      assertThat(share.most).isBetween(2 * size, 2 * size + 64 * 1024);
    }
    assertThat(share.held).isZero();
  }

  @Test
  void aSimulatedCallDoesNotWaitForWorkingMemory() throws Exception {
    Share share = new Share(4L * 1024 * 1024);
    service.then(Reply.chunked(3L * 1024 * 1024));
    try (KitHttp http =
            client().memory(share).answerCap(4L * 1024 * 1024).simulating(true).build();
        KitAnswer a = http.send(KitRequest.get("/big"))) {
      assertThat(a.size()).isEqualTo(3L * 1024 * 1024);
      assertThat(share.waited).isFalse();
    }
  }

  @Test
  void aCallMadeWhileHoldingMemoryNeverWaitsForMoreAndIsRefusedAtOnce() {
    long size = 3L * 1024 * 1024;
    Share share = new Share(4L * 1024 * 1024);
    MemoryLease mine = share.reserve(2L * 1024 * 1024); // the caller's rows gathered so far
    service.then(Reply.chunked(size));
    try (KitHttp http = client().memory(share).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/big").holding()))
          .isInstanceOf(Overloaded.class);
    }
    assertThat(share.waited).isFalse();
    assertThat(share.alone).isEmpty();
    assertThat(share.held).isEqualTo(2L * 1024 * 1024); // the call gave back all it took
    mine.close();
  }

  /**
   * The contrast to the test above: the same setup (the caller holds 2 MiB of a 4 MiB share, a 3 MiB
   * answer of unknown length), without {@code holding()}: the call asks the server to wait for room
   * for the call's whole time limit, which is what two callers that each hold rows do to each other.
   */
  @Test
  void theSameCallWithoutHoldingAsksToWaitForRoomForTheWholeTimeLimit() {
    Share share = new Share(4L * 1024 * 1024);
    MemoryLease mine = share.reserve(2L * 1024 * 1024);
    service.then(Reply.chunked(3L * 1024 * 1024));
    Duration limit = Duration.ofSeconds(7);
    try (KitHttp http = client().memory(share).timeout(limit).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/big"))).isInstanceOf(Overloaded.class);
    }
    assertThat(share.waited).isTrue();
    assertThat(share.waitedFor).isEqualTo(limit);
    mine.close();
  }

  @Test
  void aCallMadeWhileHoldingMemoryAsksToWaitForNothingWhateverTheTimeLimit() {
    Share share = new Share(4L * 1024 * 1024);
    MemoryLease mine = share.reserve(2L * 1024 * 1024);
    service.then(Reply.chunked(3L * 1024 * 1024));
    try (KitHttp http = client().memory(share).timeout(Duration.ofSeconds(7)).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/big").holding()))
          .isInstanceOf(Overloaded.class);
    }
    assertThat(share.waited).isFalse();
    assertThat(share.waitedFor).isNull();
    mine.close();
  }

  @Test
  void aCallMadeWhileHoldingMemoryDoesNotWaitForTheFirstPieceEither() {
    Share share = new Share(1024 * 1024);
    MemoryLease mine = share.reserve(1024 * 1024); // no room for even one piece
    service.then(Reply.chunked(3L * 1024 * 1024));
    try (KitHttp http = client().memory(share).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/big").holding()))
          .isInstanceOf(Overloaded.class);
    }
    assertThat(share.waited).isFalse();
    assertThat(share.held).isEqualTo(1024 * 1024);
    mine.close();
  }

  @Test
  void aClientMadeForACallerHoldingMemoryNeverWaitsForAnswersOfKnownLengthEither() {
    Share share = new Share(1024 * 1024);
    MemoryLease mine = share.reserve(900 * 1024);
    service.then(Reply.of(200, "x".repeat(300 * 1024)));
    try (KitHttp http = client().memory(share).holding(true).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/known"))).isInstanceOf(Overloaded.class);
    }
    assertThat(share.waited).isFalse();
    assertThat(share.held).isEqualTo(900 * 1024);
    mine.close();
  }

  @Test
  void aCallMadeWhileHoldingMemoryIsReadAsAnyWhenThereIsRoom() throws Exception {
    Share share = new Share(8L * 1024 * 1024);
    MemoryLease mine = share.reserve(1024 * 1024);
    service.then(Reply.chunked(3L * 1024 * 1024));
    try (KitHttp http = client().memory(share).build();
        KitAnswer a = http.send(KitRequest.get("/big").holding())) {
      assertThat(a.size()).isEqualTo(3L * 1024 * 1024);
    }
    assertThat(share.waited).isFalse();
    mine.close();
  }

  @Test
  void anAnswerOfUnknownLengthThatCannotBeJoinedNowIsOverloadedAndHoldsNothing() {
    long size = 3L * 1024 * 1024;
    Share share = new Share(4L * 1024 * 1024);
    MemoryLease other = share.reserve(64 * 1024); // another node holds a little
    service.then(Reply.chunked(size));
    try (KitHttp http = client().memory(share).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/big"))).isInstanceOf(Overloaded.class);
    }
    assertThat(share.held).isEqualTo(64 * 1024);
    other.close();
  }

  /** Working memory that counts what is held. */
  static final class Ledger implements NodeMemory {
    long held;

    @Override
    public MemoryLease reserve(long bytes) {
      held += bytes;
      long[] mine = {bytes};
      return new MemoryLease() {
        @Override
        public long bytes() {
          return mine[0];
        }

        @Override
        public void grow(long more) {
          mine[0] += more;
          held += more;
        }

        @Override
        public com.modcron.node.Attachment attachment(String name, String type, byte[] b) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
          held -= mine[0];
          mine[0] = 0;
        }
      };
    }

    @Override
    public MemoryLease reserve(long bytes, Duration wait) {
      return reserve(bytes);
    }
  }

  /** A node log that keeps its lines. */
  record Lines(List<String> lines) implements com.modcron.node.Logger {
    @Override
    public void debug(String m) {
      lines.add(m);
    }

    @Override
    public void info(String m) {
      lines.add(m);
    }

    @Override
    public void warn(String m) {
      lines.add(m);
    }

    @Override
    public void error(String m, Throwable t) {
      lines.add(m);
    }
  }

  @Test
  void aRedirectIsNotFollowedEvenWhenTheCallersBuilderSaysTo() throws Exception {
    // a redirect could lead off the base address (and take the sign-in with it): the kit's client
    // never follows one, whatever the JDK builder it was given says
    service.then(
        Reply.of(302, "", "Location", service.base() + "/elsewhere"), Reply.of(200, "{\"n\":1}"));
    try (KitHttp http =
            KitHttp.builder(
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS),
                    service.base())
                .service("Example")
                .waits(waits::add)
                .log(new Lines(lines))
                .build();
        KitAnswer a = http.send(KitRequest.get("/items"))) {
      assertThat(a.status()).isEqualTo(302);
      assertThat(a.header("Location")).isEqualTo(service.base() + "/elsewhere");
    }
    assertThat(service.asked()).extracting(StandIn.Asked::path).containsExactly("/items");
    assertThat(waits).isEmpty();
  }

  @Test
  void aLowerCaseServiceNameInTheMiddleOfASentenceStaysAsItIs() throws Exception {
    int closed;
    try (ServerSocket s = new ServerSocket(0)) {
      closed = s.getLocalPort();
    }
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), "http://127.0.0.1:" + closed)
            .service("the MCP server 'sizer'")
            .maxTries(1)
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .hasMessage(
              "Could not reach the MCP server 'sizer' at 127.0.0.1:"
                  + closed
                  + ": the connection was refused (nothing was sent)");
    }
  }

  @Test
  void aServiceNameThatStartsInLowerCaseStartsASentenceInUpperCase() throws Exception {
    service.then(Reply.of(500, ""), Reply.of(429, "", "Retry-After", "30"));
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), service.base())
            .service("the MCP server 'x'")
            .waits(waits::add)
            .log(new Lines(lines))
            .simulating(true)
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .hasMessageStartingWith("The MCP server 'x' answered 500");
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .hasMessageStartingWith("The MCP server 'x' is throttling calls");
    }
  }

  /** Fixed words: other tests take their expected ones from the method itself. */
  @Test
  void aSizeIsSaidOnceWithItsUnit() {
    assertThat(KitHttp.size(1)).isEqualTo("1 byte");
    assertThat(KitHttp.size(812)).isEqualTo("812 bytes");
    assertThat(KitHttp.size(1024)).isEqualTo("1.0 KB");
    assertThat(KitHttp.size(12 * 1024 * 1024)).isEqualTo("12.0 MB");
    assertThat(KitHttp.size(1536L * 1024 * 1024)).isEqualTo("1.5 GB");
  }

  /** A length of time is said with its unit in full, one of it in the singular. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "0, 0 seconds",
    "1, 1 second",
    "1000, 1 second",
    "30000, 30 seconds",
    "119000, 119 seconds",
    "120000, 2 minutes",
    "900000, 15 minutes"
  })
  void aLengthOfTimeIsSaidWithItsUnitInFull(long millis, String said) {
    assertThat(KitHttp.words(Duration.ofMillis(millis))).isEqualTo(said);
  }
}
