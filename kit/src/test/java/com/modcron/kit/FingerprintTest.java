// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

  /** A secret file read again is a new array, and equal maps may list their entries otherwise. */
  @Test
  void theContentCountsNotTheObject() {
    Map<String, String> one = new java.util.LinkedHashMap<>();
    one.put("x", "1");
    one.put("y", "2");
    Map<String, String> other = new java.util.LinkedHashMap<>();
    other.put("y", "2");
    other.put("x", "1");
    assertThat(fingerprint.of(with(new byte[] {1, 2})))
        .isEqualTo(fingerprint.of(with(new byte[] {1, 2})))
        .isNotEqualTo(fingerprint.of(with(new byte[] {1, 3})));
    assertThat(fingerprint.of(with(new String[] {"a", "b"})))
        .isEqualTo(fingerprint.of(with(new String[] {"a", "b"})))
        .isNotEqualTo(fingerprint.of(with(new String[] {"ab"})));
    assertThat(fingerprint.of(with(one))).isEqualTo(fingerprint.of(with(other)));
  }

  /** It would look changed at every reading, and the trigger would never give up. */
  @Test
  void whatHasNoWordsOfItsOwnCannotBeCompared() {
    assertThatThrownBy(() -> fingerprint.of(with(new Object())))
        .isInstanceOf(IllegalStateException.class);
  }

  private static Settings with(Object more) {
    return new Settings("ab", "c", 21, more);
  }
}
