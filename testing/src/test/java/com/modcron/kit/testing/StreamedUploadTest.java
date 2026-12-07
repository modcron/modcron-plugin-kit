// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The upload limit test: on the smallest server (a 128 MB heap), a 40 MB attachment is uploaded as a
 * multipart form while less than 40 MB of the heap is free. Streamed, it goes through whole; the
 * control, which copies the file into an array first, runs out of memory, so the test can tell.
 */
class StreamedUploadTest {

  @Test
  void a40MbUploadIsStreamedWithNo40MbArray() throws Exception {
    SmallHeap.Result r = SmallHeap.run(BigUpload.class, "stream");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void theControlThatCopiesRunsOutOfMemory() throws Exception {
    SmallHeap.Result r = SmallHeap.run(BigUpload.class, "copy");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isTrue();
  }
}
