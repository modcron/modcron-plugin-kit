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
 * What reaches a service when it takes a request and drops the connection with no answer. Java's
 * own HTTP client repeats a GET or a HEAD in that case (up to 5 attempts within moments, inside
 * each of the kit's tries); it never repeats another method. So the kit's own rule, that it alone
 * decides what is sent again, with a wait between tries, holds for everything but a read, which
 * Java may repeat a few times first.
 */
class SentOnceTest {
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

  private int sentFor(KitRequest r) throws Exception {
    for (int i = 0; i < 60; i++) service.then(Reply.dropped());
    int before = service.asked().size();
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(r)).isInstanceOf(CallFailed.class);
    }
    Thread.sleep(300);
    return service.asked().size() - before;
  }

  @Test
  void aWriteThatWasSentAndGotNoAnswerIsSentOnceWhateverTheMethod() throws Exception {
    for (KitRequest r :
        new KitRequest[] {
          KitRequest.post("/thing"), KitRequest.put("/thing"), KitRequest.delete("/thing"), KitRequest.patch("/thing")
        }) {
      assertThat(sentFor(r)).as(r.method()).isEqualTo(1);
    }
    assertThat(waits).isEmpty();
  }

  @Test
  void aReadLostOnTheConnectionIsTheKitsLastTryBecauseJavaSentItAgainItself() throws Exception {
    for (KitRequest r : new KitRequest[] {KitRequest.get("/thing"), KitRequest.head("/thing")}) {
      int sent = sentFor(r);
      // Java's own repeat (at most 5 attempts), and no more tries of the kit's after it
      assertThat(sent).as(r.method()).isBetween(1, 5);
      assertThat(waits).as(r.method()).isEmpty();
    }
  }

  @Test
  void aReadThatTimedOutIsStillTriedAgainByTheKitWithWaits() throws Exception {
    for (int i = 0; i < 10; i++) service.then(Reply.silent());
    try (KitHttp http = client().timeout(Duration.ofMillis(300)).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/thing"))).isInstanceOf(CallFailed.class);
    }
    assertThat(service.asked().size()).isEqualTo(KitHttp.MAX_TRIES);
    assertThat(waits).hasSize(KitHttp.MAX_TRIES - 1);
  }
}
