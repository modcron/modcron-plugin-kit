// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FingerprintTest {
  private record Settings(String user, String password, Integer port, Object more) {}

  private static final Settings ONE = new Settings("ab", "c", 21, null);

  private final Fingerprint fingerprint = new Fingerprint();

  @Test
  void theSameSettingsGiveTheSameInOneInstanceOnly() {
    assertThat(fingerprint.of(ONE)).isEqualTo(fingerprint.of(new Settings("ab", "c", 21, null)));
    assertThat(new Fingerprint().of(ONE)).as("another salt").isNotEqualTo(fingerprint.of(ONE));
  }

  @Test
  void eachDifferenceShows() {
    List<Settings> all =
        List.of(
            ONE,
            new Settings("a", "bc", 21, null),
            new Settings("ab", "C", 21, null),
            new Settings("ab", null, 21, null),
            new Settings("ab", "", 21, null),
            new Settings("ab", "c", 22, null),
            new Settings("ab", "c", 21, List.of("x", "y")),
            new Settings("ab", "c", 21, List.of("xy")),
            new Settings("ab", "c", 21, Map.of("x", "y")),
            new Settings("ab", "c", 21, ONE));
    assertThat(all.stream().map(s -> HexFormat.of().formatHex(fingerprint.of(s))))
        .doesNotHaveDuplicates();
  }
}
