// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The child JVM of {@link SmallHeap} runs what the Modcron image runs a server of that heap with:
 * the Serial collector (the image's choice below 256 MB), the native heap trimmed every five
 * seconds, the JVM ended on running out of memory. A limit test on another collector proves
 * nothing about a server.
 */
class SmallHeapJvmOptionsTest {

  @Test
  void theChildOfTheDefaultHeapRunsTheSerialCollectorWithTheImagesOptions() throws Exception {
    SmallHeap.Result r = SmallHeap.run(ReportJvm.class);
    assertThat(r.exitCode()).as(r.output()).isZero();
    // The Serial collector's two parts as the JVM names them; G1 would name "G1 Young Generation".
    assertThat(r.output()).contains("gc: Copy", "gc: MarkSweepCompact").doesNotContain("gc: G1");
    assertThat(r.output())
        .contains(
            "arg: -Xmx128m",
            "arg: -XX:+UseSerialGC",
            "arg: -XX:TrimNativeHeapInterval=5000",
            "arg: -XX:+ExitOnOutOfMemoryError");
  }

  @Test
  void aSmallerHeapKeepsTheSameOptions() throws Exception {
    SmallHeap.Result r = SmallHeap.run("-Xmx96m", 60, ReportJvm.class);
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(r.output()).contains("gc: MarkSweepCompact", "arg: -Xmx96m");
    assertThat(r.output()).doesNotContain("arg: -Xmx128m").doesNotContain("gc: G1");
  }

  @ParameterizedTest
  @ValueSource(strings = {"-Xmx256m", "-Xmx512m", "-Xmx1g"})
  void aHeapTheImageRunsOnG1IsRefusedInWords(String heap) {
    assertThatThrownBy(() -> SmallHeap.run(heap, 60, ReportJvm.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(heap)
        .hasMessageContaining("G1");
  }

  @ParameterizedTest
  @ValueSource(strings = {"128m", "-Xmx", "-Xmx128", "-Xms128m"})
  void aHeapNotGivenAsXmxIsRefusedInWords(String heap) {
    assertThatThrownBy(() -> SmallHeap.run(heap, 60, ReportJvm.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("-Xmx");
  }
}
