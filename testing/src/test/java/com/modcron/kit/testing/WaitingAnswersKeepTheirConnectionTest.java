// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Four large answers at once from a service that drops a connection nobody has read from for 20
 * seconds, as many do. They are read one after the other, and the last waits longer than that; read
 * on slowly meanwhile, none is dropped. They answer a POST, which is never sent again, so a dropped
 * one would be lost. A real connection, as its buffers decide what the service sees of the reading;
 * about a minute. More of these run on request ({@link UnknownLengthAt512Test}).
 */
class WaitingAnswersKeepTheirConnectionTest {
  @Test
  void noAnswerThatWaitsForItsTurnLosesItsConnection() throws Exception {
    try (SlowDownloads slow = new SlowDownloads(60, 4, 0, 20)) {
      SmallHeap.Result r =
          Heap512.run(
              240, UnknownLengthChild.class, slow.base(), "4", "200", "read", "30", "post");
      assertThat(slow.dropped()).as("connections dropped\n" + r.output()).isZero();
      assertThat(r.exitCode()).as("all four arrived\n" + r.output()).isZero();
      assertThat(r.output()).as("each at the first ask").containsPattern("(?m)^Refusals: 0$");
    }
  }
}
