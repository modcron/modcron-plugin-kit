// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.Sleeper;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PollerMatrixTest {

  static PollerMatrix matrix(Class<? extends Example.In> type) {
    return matrix(type, 60);
  }

  static PollerMatrix matrix(Class<? extends Example.In> type, int pollSeconds) {
    Example.Feed[] feed = new Example.Feed[1];
    return PollerMatrix.of(type)
        .interval(java.time.Duration.ofSeconds(pollSeconds))
        .harness(
            fake ->
                NodeHarness.of(type)
                    .config(
                        Map.of("base", fake.base(), "pollSeconds", pollSeconds, "account", "acc"))
                    .service("acc", new Example.Account("client"))
                    .accessToken("acc", "tok"))
        .script(
            fake -> {
              feed[0] = new Example.Feed();
              fake.on("GET", "/updates", feed[0]::answer);
            })
        .pollCall("GET", "/updates")
        .newItem(fake -> feed[0].add())
        .account("acc");
  }

  @Test
  void theExampleTriggerPassesEveryRow() throws Exception {
    List<PollerMatrix.Row> rows = matrix(Example.TestIn.class).run();
    Files.writeString(Path.of("target", "poller-matrix-example.txt"), PollerMatrix.table(rows));
    assertThat(rows).hasSize(14);
  }

  @Test
  void aLongPollingTriggerPassesEveryRowAndTheLoopsRows() throws Exception {
    List<PollerMatrix.Row> rows = matrix(Example.TestLongIn.class, 10).longPolls().run();
    Files.writeString(
        Path.of("target", "poller-matrix-example-long-poll.txt"), PollerMatrix.table(rows));
    assertThat(rows).hasSize(17);
  }

  /** A trigger that takes every failure for an outage: it never fails, also when stuck. */
  @NodeType(id = "example-in-patient", name = "Example In", category = "triggers")
  public static class NeverStuck extends Example.In {
    @Override
    public Sleeper waits() {
      return d -> {};
    }

    @Override
    protected Trouble trouble(Throwable e) {
      return Trouble.OUTAGE;
    }
  }

  @Test
  void aTriggerThatTellsTheTroublesApartWronglyFailsItsRows() {
    assertThatThrownBy(() -> matrix(NeverStuck.class).run())
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("poll call -> 400")
        .hasMessageContaining("expected one crash after five polls");
  }
}
