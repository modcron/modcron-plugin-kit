// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The limit the kit is made for: two pollers reading large answers at once neither run the JVM out
 * of memory nor lose an item, whether the service gives the answer's length or not. Proven on a
 * 512 MB heap (its working memory as a server of that heap has it, 64 MB), with answers just under
 * and just over that working memory; the 128 MB runs are kept, below the proven floor.
 */
class SmallHeapTest {
  static final long MB = 1024 * 1024;

  /**
   * At 512 MB: answers just under the working memory (each fits it, two do not), and just over it
   * (each is given its memory alone); attachments under the attachment cap.
   */
  @ParameterizedTest
  @CsvSource({"length,60", "chunked,60", "length,68", "chunked,68", "attachment,40"})
  void twoPollersWithLargeAnswersOnA512MbHeapSendEverythingWithNoExit(String answers, long mb)
      throws Exception {
    SmallHeap.Result r =
        Heap512.run(300, TwoPollersAtTheCap.class, answers, String.valueOf(mb * MB));
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Tag("below-floor")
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
