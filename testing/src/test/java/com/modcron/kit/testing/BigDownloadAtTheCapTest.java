// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The download limit test at the cap: on the smallest server (a 128 MB heap), one download of 50
 * MB, whose answer says its length, arrives whole as an attachment. Reading it must hold the file
 * once, not twice (the chunks and the array they are joined into).
 */
class BigDownloadAtTheCapTest {

  @Test
  void aDownloadOf50MbWithItsLengthArrivesWholeOnTheSmallestServer() throws Exception {
    SmallHeap.Result r = SmallHeap.run(BigDownloadAtTheCap.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
