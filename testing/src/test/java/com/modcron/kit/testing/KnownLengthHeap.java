// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.testing.FakeService.Answer;
import java.net.http.HttpClient;

/**
 * The work of {@link KnownLengthHeapTest}: reads a 50 MB answer with a stated length as an
 * attachment on a small heap. Exits 0 when all of it arrived.
 */
public final class KnownLengthHeap {
  static final long FILE = 50L * 1024 * 1024;

  private KnownLengthHeap() {}

  public static void main(String[] args) throws Exception {
    try (FakeService fake = FakeService.start();
        KitHttp http =
            KitHttp.builder(HttpClient.newBuilder(), fake.base()).service("Files").build()) {
      fake.on("GET", "/big.bin", s -> Answer.generated("BIG", FILE, "").withLength());
      try (KitAnswer a = http.send(KitRequest.get("/big.bin").asAttachment())) {
        long got = a.size();
        System.out.println(
            "Read " + got + " bytes at " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
        System.exit(got == FILE ? 0 : 1);
      }
    }
  }
}
