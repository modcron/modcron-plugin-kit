// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * A 50 MB answer that says its length is held once while it is read: it is read in a JVM of its
 * own with a heap of 90 MB (the answer and room for the rest), less than twice the answer: one
 * held twice runs out of memory.
 */
class KnownLengthHeapTest {

  @Test
  void aKnownLengthAnswerOf50MbNeverHoldsMoreThanItsLengthAndAMargin() throws Exception {
    SmallHeap.Result r = SmallHeap.run("-Xmx90m", 120, KnownLengthHeap.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
