// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService.Answer;
import org.junit.jupiter.api.Test;

/**
 * The small twin of {@link UnknownLengthAt512Test}, which runs on request only: two answers with no
 * length at once, each just too large for a server of 512 MB, are refused in words, and the server
 * stays up. Two such once ended it in some runs, not in all; how they take turns and what is counted
 * is pinned by the kit's own tests.
 */
class TwoLargeAnswersAt512Test {
  @Test
  void twoAnswersThatCanNeverFitAreRefusedInWordsAndTheServerStaysUp() throws Exception {
    try (FakeService fake = FakeService.start()) {
      for (int i = 1; i <= 2; i++) {
        fake.on("GET", "/f" + i, s -> Answer.generated("", 225L << 20, ""));
      }
      SmallHeap.Result r = Heap512.run(60, UnknownLengthChild.class, fake.base(), "2", "10", "read");
      assertThat(r.outOfMemory()).as(r.output()).isFalse();
      assertThat(r.output()).as("the server stayed up to the end").contains("Ended: 0 of 2");
      assertThat(r.output()).as("in words").containsPattern("(?m)^Words: .* 225\\.0 MB of it has been read");
    }
  }
}
