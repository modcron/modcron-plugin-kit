// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService.Answer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * An answer with no length and no cap on a server of 512 MB ({@link UnknownLengthChild}): how large
 * it is shows only as it is read, so each step is counted, and its join too. It is delivered or
 * refused in words, again at every poll, and the server does not run out of memory. Eight at once:
 * while one reads on, the others wait for their turn with what they have read so far in the heap.
 * 220 MB is the largest delivered alone.
 *
 * <p>About 12 minutes, so on request only: {@code mvn verify -Dkit.test.excluded=}. Its small twins
 * in every run are {@link TwoLargeAnswersAt512Test} and {@link WaitingAnswersKeepTheirConnectionTest}.
 */
@Tag("on-request")
class UnknownLengthAt512Test {
  @ParameterizedTest
  @CsvSource({
    "read, 20, 1", "read, 150, 1", "read, 150, 2", "read, 220, 1", "read, 225, 1",
    "read, 300, 1", "read, 300, 2", "read, 300, 4",
    "read, 600, 1",
    "read, 40, 8", "read, 50, 8", "read, 60, 8",
    "attach, 20, 1", "attach, 150, 1", "attach, 150, 2", "attach, 300, 1", "attach, 600, 1"
  })
  void aLargeAnswerIsDeliveredOrRefusedInWordsAndTheServerStaysUp(String how, int mb, int pollers)
      throws Exception {
    try (FakeService fake = FakeService.start()) {
      for (int i = 1; i <= pollers; i++) {
        fake.on("GET", "/f" + i, s -> Answer.generated("", (long) mb << 20, ""));
      }
      SmallHeap.Result r =
          Heap512.run(
              120, UnknownLengthChild.class, fake.base(), "" + pollers,
              mb == 20 || pollers == 8 ? "60" : "25", how);
      System.out.println("ROW " + how + " " + mb + " MB x" + pollers + ": exit " + r.exitCode());
      r.output().lines().filter(l -> l.matches("(Heap|Delivered|Words|Alarm|Refusals|Refused|Ended): .*"))
          .forEach(l -> System.out.println("  " + l));
      assertThat(r.outOfMemory()).as(r.output()).isFalse();
      assertThat(r.output()).as("the server stayed up to the end").contains("Ended: ");
      if (mb == 20 || how.equals("read") && mb <= (pollers == 1 ? 220 : 150)) {
        assertThat(r.exitCode()).as("there is room for it\n" + r.output()).isZero();
      } else if (r.exitCode() != 0) {
        assertThat(r.output()).as("a refusal in words").containsPattern("(?m)^(Words|Alarm): .+");
      }
      if (how.equals("attach") && pollers == 1 && mb == 150) {
        assertThat(r.output())
            .as("the answer is read; the message with it is too large")
            .contains("Alarm: Ask Large f1 for less, or give the server more memory");
      }
      if (pollers == 1 && mb > 220) {
        assertThat(r.output()).as("what to do").contains("Alarm: Give the server more memory");
      }
      if (how.equals("read") && pollers == 1 && mb > 220) {
        assertThat(r.output()).as("no wait can help").contains("can never fit in this server's memory");
      }
    }
  }

  /**
   * Eight answers of 60 MB at once from a service that sends them slowly, begins them one after the
   * other, or drops a connection nobody has read from for 20 seconds: all of them arrive, some
   * perhaps after a refusal, at a later poll.
   */
  @ParameterizedTest
  @CsvSource({"4, 0, 0", "8, 2000, 0", "4, 0, 20"})
  void eightSlowAnswersAllArrive(int megabytesPerSecond, long stagger, int dropAfter)
      throws Exception {
    try (SlowDownloads slow = new SlowDownloads(60, megabytesPerSecond, stagger, dropAfter)) {
      SmallHeap.Result r =
          Heap512.run(480, UnknownLengthChild.class, slow.base(), "8", "420", "read", "30");
      System.out.println(
          "ROW slow 60 MB x8, " + megabytesPerSecond + " MB/s, " + stagger + " ms apart, drops after "
              + dropAfter + " s: exit " + r.exitCode() + ", dropped " + slow.dropped());
      r.output().lines().filter(l -> l.matches("(Heap|Delivered|Words|Alarm|Refusals|Refused|Ended): .*"))
          .forEach(l -> System.out.println("  " + l));
      assertThat(r.outOfMemory()).as(r.output()).isFalse();
      assertThat(r.exitCode()).as("all eight arrived\n" + r.output()).isZero();
    }
  }

  /**
   * Slow large answers to a POST, which the client never sends again, from a service that drops a
   * connection nobody has read from for 20 seconds. All arrive in the end, as the poller asks again;
   * the readers named in the output lost an answer on the way.
   */
  @ParameterizedTest
  @CsvSource({"60, 8", "60, 4", "20, 8"})
  void slowAnswersToCallsNeverSentAgainArrive(int mb, int pollers) throws Exception {
    try (SlowDownloads slow = new SlowDownloads(mb, 4, 0, 20)) {
      SmallHeap.Result r =
          Heap512.run(
              480, UnknownLengthChild.class, slow.base(), "" + pollers, "420", "read", "30", "post");
      System.out.println(
          "ROW POST slow " + mb + " MB x" + pollers + ", drops after 20 s: exit " + r.exitCode()
              + ", dropped " + slow.dropped());
      r.output().lines().filter(l -> l.matches("(Heap|Words|Alarm|Refusals|Refused|Ended): .*"))
          .forEach(l -> System.out.println("  " + l));
      assertThat(r.outOfMemory()).as(r.output()).isFalse();
      assertThat(r.exitCode()).as("all arrived\n" + r.output()).isZero();
    }
  }
}
