// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService.Answer;
import java.time.Duration;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * Two triggers on one service, on a real engine: each gives up for itself after five refused
 * sign-ins, and one corrected sign-in starts both.
 */
class TwoTriggersOneServiceTest {
  @Test
  void oneCorrectedSignInStartsBoth() throws Exception {
    Example.Feed feed = new Example.Feed();
    try (FakeService fake = FakeService.start();
        SmallServer server = SmallServer.start(Example.TestIn.class, Example.Account.class)) {
      for (String path : new String[] {"/a", "/b"}) {
        fake.on(
            "GET",
            path + "/updates",
            s ->
                "Bearer right".equals(s.header("Authorization"))
                    ? feed.answer(s)
                    : Answer.status(401, "who?"));
      }
      server.service("acc", new Example.Account("client")).accessToken("acc", "wrong");
      for (String id : new String[] {"a", "b"}) {
        server
            .node(
                id,
                "example-in-test",
                Map.of("base", fake.base() + "/" + id, "pollSeconds", 1, "account", "acc"))
            .toSink(id, "out");
      }
      server.deploy();
      // each refused poll is two calls: the client asks once more, with a fresh token if there is one
      await(() -> fake.seen().size() >= 2 * 2 * 2);
      Thread.sleep(3_000);
      assertThat(fake.seen()).as("two tries each; the third is minutes away").hasSize(2 * 2 * 2);
      String item = feed.add();
      server.accessToken("acc", "right");
      assertThat(server.awaitArrived(2, Duration.ofSeconds(30))).isTrue();
      assertThat(server.arrived())
          .extracting(a -> a.payload().path("id").asString())
          .containsExactly(item, item);
      await(() -> server.engine().monitor().alarms().isEmpty());
    }
  }

  private static void await(BooleanSupplier done) throws InterruptedException {
    long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (!done.getAsBoolean()) {
      assertThat(System.nanoTime()).as("within a minute").isLessThan(end);
      Thread.sleep(50);
    }
  }
}
