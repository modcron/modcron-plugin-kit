// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * JSON answers on a server of 512 MB, the smallest heap Modcron is proven on ({@link
 * JsonAnswersAt512}): the tree an answer parses to is counted before it is built, and so are the
 * engine's copies of it when a poller sends it on, so a large answer ends in words, never an
 * out-of-memory; and an answer the server has room for is read whatever its size.
 */
class JsonAnswersAt512Test {
  static final int TEN_MB = 10 << 20;

  /**
   * Two pollers at once, each sending on the tree of a 10 MB list of tiny records: such a tree
   * with the engine's copies is larger than the heap. Each is told so in words; the server runs on.
   */
  @Test
  void twoTenMbListsOfTinyRecordsSentOnEndInWordsNotAnExit() throws Exception {
    JsonAnswersAt512.Run r = JsonAnswersAt512.run("tiny", TEN_MB, 2, true, 20);
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exit()).as(r.output()).isIn(0, 1);
    assertThat(r.words()).as(r.output()).isNotEmpty();
    assertThat(String.join("\n", r.words())).contains("working memory");
  }

  /** An answer over 10 MB that the server has room for is read and delivered. */
  @Test
  void anAnswerOverTenMbTheServerHasRoomForIsDelivered() throws Exception {
    JsonAnswersAt512.Run r = JsonAnswersAt512.run("text", 2 * TEN_MB, 1, false, 60);
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.sent()).as(r.output()).isEqualTo(1);
    assertThat(r.output()).contains("Delivered: \"f1\" " + 2 * TEN_MB);
  }

  /** What the kit delivered before at the former cap, it still delivers: one and two at once. */
  @Test
  void aTenMbListOfTinyRecordsIsStillDelivered() throws Exception {
    for (int pollers : new int[] {1, 2}) {
      JsonAnswersAt512.Run r = JsonAnswersAt512.run("tiny", TEN_MB, pollers, false, 60);
      assertThat(r.outOfMemory()).as(r.output()).isFalse();
      assertThat(r.sent()).as(pollers + " at once\n" + r.output()).isEqualTo(pollers);
    }
  }
}
