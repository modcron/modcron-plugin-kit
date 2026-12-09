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
  void aReadIsSentAgainByTheKitWithWaitsAndByJavaWithin() throws Exception {
    int sent = sentFor(KitRequest.get("/thing"));
    // the kit's own tries (at most MAX_TRIES, each after a wait), each of which Java may send up to 5 times
    assertThat(sent).isBetween(KitHttp.MAX_TRIES, KitHttp.MAX_TRIES * 5);
    assertThat(waits).hasSize(KitHttp.MAX_TRIES - 1);
  }
}
