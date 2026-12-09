// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Once a request may have reached the service, only GET and HEAD are sent again by their method: a
 * PUT or a DELETE with a lost answer or a 5xx is not, unless the request is marked idempotent or
 * read-only; and a simulated client says what a real run would do.
 */
class NeverRepeatedTest {
  StandIn service;
  final CopyOnWriteArrayList<Duration> waits = new CopyOnWriteArrayList<>();

  @BeforeEach
  void up() throws Exception {
    service = new StandIn();
  }

  @AfterEach
  void down() {
    service.close();
  }

  KitHttp.Builder client() {
    return KitHttp.builder(HttpClient.newBuilder(), service.base()).service("Example").waits(waits::add);
  }

  @Test
  void aPutAndADeleteAreNotSentAgainAfterA503OrALostAnswer() {
    for (KitRequest r : new KitRequest[] {KitRequest.put("/thing"), KitRequest.delete("/thing")}) {
      for (Reply bad : new Reply[] {Reply.of(503, "busy"), Reply.dropped()}) {
        service.then(bad); // a second call, if one were made, would get the stand-in's plain 200
        int before = service.asked().size();
        try (KitHttp http = client().build()) {
          assertThatThrownBy(() -> http.send(r))
              .isInstanceOfSatisfying(
                  CallFailed.class,
                  e -> {
                    assertThat(e.mayHaveBeenCarriedOut()).as(r.method() + " " + bad.status()).isTrue();
                    assertThat(e.getMessage()).contains("may or may not have been carried out");
                  });
        }
        assertThat(service.asked()).as(r.method() + " " + bad.status() + ": sent once").hasSize(before + 1);
      }
    }
    assertThat(waits).isEmpty();
  }

  @Test
  void aPutOrDeleteMarkedIdempotentIsSentAgain() throws Exception {
    for (KitRequest r : new KitRequest[] {KitRequest.put("/thing").idempotent(), KitRequest.delete("/thing").idempotent()}) {
      service.then(Reply.of(503, "busy"), Reply.of(200, "{\"ok\":true}"));
      int before = service.asked().size();
      try (KitHttp http = client().build();
          KitAnswer a = http.send(r)) {
        assertThat(a.json().path("ok").asBoolean()).isTrue();
      }
      assertThat(service.asked()).hasSize(before + 2);
    }
  }

  @Test
  void aPostMarkedReadOnlyIsSentAgainAndSafeIsReported() throws Exception {
    service.then(Reply.of(503, "busy"), Reply.of(200, "{}"));
    KitRequest search = KitRequest.post("/search").readOnly();
    assertThat(search.safeToRepeat()).isTrue();
    assertThat(KitRequest.post("/search").safeToRepeat()).isFalse();
    assertThat(KitRequest.put("/x").safeToRepeat()).isFalse();
    assertThat(KitRequest.get("/x").safeToRepeat()).isTrue();
    assertThat(KitRequest.head("/x").safeToRepeat()).isTrue();
    try (KitHttp http = client().build();
        KitAnswer a = http.send(search)) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(service.asked()).hasSize(2);
  }

  @Test
  void aGetIsStillSentAgain() throws Exception {
    service.then(Reply.of(503, "busy"), Reply.of(200, "{}"));
    try (KitHttp http = client().build();
        KitAnswer a = http.send(KitRequest.get("/x"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(service.asked()).hasSize(2);
  }

  @Test
  void aSimulatedClientSaysWhatARealRunWouldDo() {
    service.then(Reply.of(503, "busy"));
    try (KitHttp http = client().simulating(true).build()) {
      assertThat(http.simulating()).isTrue();
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.getMessage()).contains("a real run would try again"));
    }
    assertThat(service.asked()).hasSize(1);
  }
}
