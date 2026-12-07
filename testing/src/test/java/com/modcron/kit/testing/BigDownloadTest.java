// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The download limit test: on the smallest server (a 128 MB heap, 16 MiB of working memory), a 20
 * MiB download whose answer says its length arrives whole while another node holds a little
 * working memory: it waits to be given its memory alone, rather than being refused at once.
 */
class BigDownloadTest {

  @Test
  void a20MibDownloadArrivesWhileAnotherNodeHoldsALittleMemory() throws Exception {
    SmallHeap.Result r = SmallHeap.run(BigDownloadWhileHeld.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
