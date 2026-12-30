// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService.Answer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * An answer with no length and no cap on a server of 512 MB ({@link UnknownLengthChild}): how large
 * it is shows only as it is read, so each step is counted, and its join too. It is delivered or
 * refused in words, again at every poll, and the server does not run out of memory. Eight at once:
 * while one reads on, the others wait for room with what they have read so far in the heap, which
 * nobody counts. Not covered: two answers of 300 MB at once.
 */
class UnknownLengthAt512Test {
  @ParameterizedTest
  @CsvSource({
    "read, 20, 1", "read, 150, 1", "read, 150, 2", "read, 300, 1", "read, 600, 1",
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
      r.output().lines().filter(l -> l.matches("(Heap|Delivered|Words|Alarm|Refusals|Ended): .*"))
          .forEach(l -> System.out.println("  " + l));
      assertThat(r.outOfMemory()).as(r.output()).isFalse();
      assertThat(r.output()).as("the server stayed up to the end").contains("Ended: ");
      if (mb == 20) {
        assertThat(r.exitCode()).as("there is room for it\n" + r.output()).isZero();
      } else if (r.exitCode() != 0) {
        assertThat(r.output()).as("a refusal in words").containsPattern("(?m)^(Words|Alarm): .+");
      }
    }
  }
}
