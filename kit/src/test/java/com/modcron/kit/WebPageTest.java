// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import com.modcron.testing.NodeHarness;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * An error answered with a web page (a proxy's 502 page, a web server at a wrong address) is said
 * as such, with its status and size, and none of the page is put in words, logs or alarms.
 */
class WebPageTest {
  /** A proxy's 502 page of exactly 3,412 bytes, with a line that must never be repeated. */
  static final String PAGE = page(3412);

  StandIn service;
  final List<Duration> waits = new CopyOnWriteArrayList<>();
  final List<String> lines = new CopyOnWriteArrayList<>();

  static String page(int bytes) {
    String head =
        "<!DOCTYPE html><html><head><title>502 Bad Gateway</title></head><body>"
            + "<h1>Bad Gateway</h1><p>upstream internal-host-7 did not answer</p>";
    String tail = "</body></html>";
    return head + "<!--" + "x".repeat(bytes - head.length() - tail.length() - 7) + "-->" + tail;
  }

  @BeforeEach
  void up() throws Exception {
    service = new StandIn();
  }

  @AfterEach
  void down() {
    service.close();
    PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
  }

  KitHttp.Builder client() {
    return KitHttp.builder(HttpClient.newBuilder(), service.base())
        .service("Example")
        .waits(waits::add)
        .log(new KitHttpTest.Lines(lines))
        .errorWords(ErrorWordsTest.WORDS); // never asked about a web page
  }

  static final String WORDS =
      "Example's address answered with a web page, not Example (HTTP 502, 3,412 bytes): check the"
          + " address";

  @Test
  void anHtml502IsSaidAsAWebPageWithItsSizeAndNoneOfIt() {
    assertThat(PAGE.length()).isEqualTo(3412);
    service.otherwise(Reply.of(502, PAGE, "Content-Type", "text/html; charset=utf-8"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/items")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              f -> {
                assertThat(f.getMessage()).startsWith(WORDS + " (5 tries)");
                assertThat(f.getMessage()).doesNotContain("<").doesNotContain("internal-host");
                assertThat(f.kind()).isEqualTo(CallFailed.Kind.UNAVAILABLE);
                assertThat(f.status()).isEqualTo(502);
                assertThat(f.answer()).isEmpty();
              });
    }
    assertThat(service.asked()).hasSize(5); // a GET is still tried again: the proxy may recover
    assertThat(lines).isNotEmpty().allMatch(l -> l.startsWith(WORDS) && !l.contains("<"));
  }

  @Test
  void anUnlabelledPageIsKnownByItsFirstTagAndAPostIsNotSentAgain() {
    service.otherwise(Reply.of(502, PAGE, "Content-Type", "text/plain"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/send")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              f -> {
                assertThat(f.getMessage()).startsWith(WORDS).doesNotContain("internal-host");
                assertThat(f.mayHaveBeenCarriedOut()).isTrue();
              });
    }
    assertThat(service.asked()).hasSize(1);
  }

  @Test
  void anXmlErrorIsTheServicesOwnAnswerNotAPage() {
    String xml = "<?xml version=\"1.0\"?><Error><Code>NoSuchKey</Code></Error>";
    service.then(Reply.of(404, xml, "Content-Type", "application/xml"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/items")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              f -> {
                assertThat(f.getMessage()).contains("NoSuchKey").doesNotContain("web page");
                assertThat(f.answer()).isEqualTo(xml);
              });
    }
  }

  @Test
  void anUnlabelledXmlErrorWithoutAPrologIsNotAPage() {
    String xml = "<Error><Code>NoSuchKey</Code><Message>gone</Message></Error>";
    service.then(Reply.of(404, xml));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/items")))
          .isInstanceOfSatisfying(
              CallFailed.class, f -> assertThat(f.answer()).isEqualTo(xml));
    }
  }

  @Test
  void aKnownLengthOfAMebibyteOrMoreIsExactAndAnUnknownOneIsAtLeast() {
    String big = page(2 * 1024 * 1024);
    service.then(Reply.of(502, big, "Content-Type", "text/html"));
    service.then(Reply.chunkedOf(502, big, "Content-Type", "text/html"));
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/a")))
          .hasMessageContaining("(HTTP 502, 2,097,152 bytes): check");
      assertThatThrownBy(() -> http.send(KitRequest.post("/a")))
          .hasMessageContaining("(HTTP 502, 1,048,576 bytes or more): check");
    }
  }

  @Test
  void aTriggersAlarmAndLogSayItWithoutThePage() {
    service.otherwise(Reply.of(502, PAGE, "Content-Type", "text/html"));
    try (NodeHarness h =
        NodeHarness.of(Feed.In.class)
            .config(Map.of("base", service.base(), "pollSeconds", 60, "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok")
            .start()) {
      h.advance(java.time.Duration.ZERO); // the poll at start: a tick due at once
      PollingTriggerTest.await(() -> h.alarm() != null);
      String feed = WORDS.replace("Example", "Feed");
      assertThat(h.alarm().text()).contains(feed).doesNotContain("<").doesNotContain("internal");
      PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
      assertThat(h.log()).anyMatch(l -> l.contains(feed));
      assertThat(h.log()).noneMatch(l -> l.contains("<") || l.contains("internal-host"));
    }
  }
}
