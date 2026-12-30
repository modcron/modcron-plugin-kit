// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * An answer that says its length is read into one array of that length, and one that ends before
 * it is words, never a half file.
 */
class KnownLengthReadTest {

  KitHttp.Builder client(StandIn service) {
    return KitHttp.builder(HttpClient.newBuilder(), service.base()).service("Example");
  }

  @Test
  void aShortAnswerIsWordsNotAHalfFile() throws Exception {
    byte[] sent = new byte[3 * 1024 * 1024 + 512 * 1024];
    try (StandIn service = new StandIn();
        KitHttp http = client(service).build()) {
      assertThatThrownBy(
              () ->
                  http.read(
                      new ByteArrayInputStream(sent),
                      5L * 1024 * 1024,
                      50L * 1024 * 1024,
                      null,
                      new long[1],
                      null,
                      true,
                      200,
                      Duration.ofSeconds(5),
                      true))
          .isInstanceOf(KitHttp.AnswerEnded.class)
          .hasMessage("the answer ended after 3.5 MB of the 5.0 MB it announced");
    }
  }

  @Test
  void theAnswerIsReadWholeIntoOneArrayOfItsLength() throws Exception {
    byte[] sent = new byte[200_000];
    for (int i = 0; i < sent.length; i++) {
      sent[i] = (byte) (i * 31);
    }
    try (StandIn service = new StandIn();
        KitHttp http = client(service).build()) {
      byte[] got =
          http.read(
              new ByteArrayInputStream(sent), sent.length, 1L << 20, null, new long[1], null, false, 200,
              Duration.ofSeconds(5), true);
      assertThat(got).isEqualTo(sent);
    }
  }

  @Test
  void sizesAreExactBelowAKilobyteThenOneDecimalInTheLargerUnit() {
    assertThat(KitHttp.sizes(812, 4096)).isEqualTo("0.8 KB of the 4.0 KB");
    assertThat(KitHttp.sizes(812, 1000)).isEqualTo("812 of the 1,000 bytes");
    assertThat(KitHttp.sizes(0, 1)).isEqualTo("0 of the 1 byte");
    assertThat(KitHttp.sizes(12_900_000, 50L << 20)).isEqualTo("12.3 MB of the 50.0 MB");
    assertThat(KitHttp.sizes(900 * 1024, 50L << 20)).isEqualTo("0.9 MB of the 50.0 MB");
    assertThat(KitHttp.sizes(1L << 30, 3L << 30)).isEqualTo("1.0 GB of the 3.0 GB");
  }
}
