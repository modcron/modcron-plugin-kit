// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The limit the kit is made for: on the smallest server (a 128 MB heap, its working memory sized as
 * a server sizes it), two pollers reading answers at the 10 MB cap at once neither run the JVM out
 * of memory nor lose an item, whether the service gives the answer's length or not.
 */
class SmallHeapTest {

  @ParameterizedTest
  @ValueSource(strings = {"length", "chunked", "attachment"})
  void twoPollersAtTheAnswerCapOnA128MbHeapSendEverythingWithNoExit(String answers)
      throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoPollersAtTheCap.class, answers);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
