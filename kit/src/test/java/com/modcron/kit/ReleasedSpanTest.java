// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ReleasedSpanTest {

  /** The spans of the released versions, as worked out from the engine's restarts. */
  @ParameterizedTest(name = "every {0} s: {1}")
  @CsvSource({"5, PT6M51S", "10, PT8M11S", "60, PT21M31S", "149, PT45M15S"})
  void itIsAsLongAsReleased(int seconds, Duration span) {
    Duration interval = Duration.ofSeconds(seconds);
    assertThat(PollingTrigger.givesUpAfter(interval)).contains(span);
    Duration at = Duration.ZERO;
    for (int refused = 1; refused < PollingTrigger.GIVE_UP_AFTER; refused++) {
      Duration wait = ReleasedSpan.waitAfter(refused, at, interval);
      assertThat(wait).isGreaterThanOrEqualTo(interval);
      at = at.plus(wait);
    }
    assertThat(at).as("the fifth try").isBetween(span.minusMillis(1), span);
  }

  @Test
  void from150SecondsOnThereIsNoEnd() {
    assertThat(PollingTrigger.givesUpAfter(Duration.ofSeconds(150))).isEmpty();
    assertThat(PollingTrigger.givesUpAfter(Duration.ofMinutes(15))).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"150, 150 seconds", "180, 3 minutes", "3600, hour", "7200, 2 hours", "60, minute"})
  void anIntervalInWords(int seconds, String words) {
    assertThat(ReleasedSpan.words(Duration.ofSeconds(seconds))).isEqualTo(words);
  }
}
