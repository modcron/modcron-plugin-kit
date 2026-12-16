// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * A {@link SmallServer} has the memory shares a server has at the same heap, not an engine's bare
 * defaults: at 128 MB the connections share is the server's (about 7 MB), where a bare engine has a
 * thirty-second of the heap (4 MB), too little for a long-lived connection such as a Bluetooth
 * discovery lease that a real server of that size grants.
 */
class SmallServerSharesTest {

  private static long figure(String output, String label) {
    Matcher m = Pattern.compile("^" + Pattern.quote(label) + ": (\\d+)$", Pattern.MULTILINE).matcher(output);
    assertThat(m.find()).as("a line \"" + label + ": <bytes>\" in:\n" + output).isTrue();
    return Long.parseLong(m.group(1));
  }

  @Test
  void theConnectionsShareAt128MbIsTheServers() throws Exception {
    SmallHeap.Result r = SmallHeap.run(ReportShares.class);
    assertThat(r.exitCode()).as(r.output()).isZero();
    long small = figure(r.output(), "small server connections");
    long server = figure(r.output(), "server connections");
    assertThat(small).as(r.output()).isEqualTo(server);
    // Not the bare engine's thirty-second of the heap (4 MB less a little).
    long heap = figure(r.output(), "heap");
    assertThat(small).as(r.output()).isGreaterThan(Math.max(1L << 20, heap / 32) + (2L << 20));
  }

  @Test
  void theWorkingMemoryStaysTheServers() throws Exception {
    SmallHeap.Result r = SmallHeap.run(ReportShares.class);
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(figure(r.output(), "small server work")).isEqualTo(figure(r.output(), "server work"));
    assertThat(figure(r.output(), "small server work")).isEqualTo(16L << 20);
  }

  @Test
  void aSmallerHeapHasTheServersFigureToo() throws Exception {
    SmallHeap.Result r = SmallHeap.run("-Xmx96m", 60, ReportShares.class);
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(figure(r.output(), "small server connections"))
        .isEqualTo(figure(r.output(), "server connections"));
  }
}
