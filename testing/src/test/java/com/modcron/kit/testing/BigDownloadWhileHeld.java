// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Field;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import java.time.Duration;
import java.util.Map;

/**
 * The download limit test's work, run by {@link BigDownloadTest} in a JVM of its own at 128 MB: a
 * node downloads a 20 MiB file whose answer says its length (larger than the 16 MiB share), while
 * another node holds a little working memory for a few seconds, as a trigger holds a page. The
 * download waits until the other lets go and is then given its memory alone, so the file arrives
 * whole. Exits 0 when it did, 1 otherwise (it was refused).
 */
public final class BigDownloadWhileHeld {
  static final long FILE = 20L * 1024 * 1024;

  private BigDownloadWhileHeld() {}

  /** Holds 256 KiB of working memory for 3 s. */
  @NodeType(id = "kit-holder", name = "Holder", category = "general")
  public static class Holder implements ProcessNode<Holder.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      try (MemoryLease held = host.memory().reserve(MemoryEstimate.bytes(256 * 1024))) {
        host.sleep(Duration.ofSeconds(3));
      }
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("held", true)));
    }
  }

  /** Waits half a second (so the holder holds), then downloads the file as an attachment. */
  @NodeType(id = "kit-downloader", name = "Downloader", category = "general")
  public static class Downloader implements ProcessNode<Downloader.Config> {
    public record Config(@Field String base) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
      host.sleep(Duration.ofMillis(500));
      try (KitHttp http = KitHttp.of(host, host.config().base()).service("Files").build();
          KitAnswer a = http.send(KitRequest.get("/big.bin").asAttachment())) {
        return Outputs.to(
            "out",
            a.attachTo(in.withPayload(host.json().objectNode().put("downloaded", true)), "big.bin"));
      }
    }
  }

  public static void main(String[] args) throws Exception {
    boolean whole;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/big.bin", s -> Answer.generated("BIG", FILE, "").withLength());
      try (SmallServer server =
          SmallServer.start(BigUpload.Once.class, Holder.class, Downloader.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.node("once", "kit-once", Map.of());
        server.node("hold", "kit-holder", Map.of());
        server.node("get", "kit-downloader", Map.of("base", fake.base()));
        server.wire("once", "out", "hold").wire("once", "out", "get");
        server.toSink("hold", "out").toSink("get", "out").toSink("get", "error");
        server.deploy();
        server.awaitArrived(2, Duration.ofSeconds(60));
        var arrived = server.arrived();
        System.out.println("Arrived: " + arrived);
        whole =
            arrived.stream()
                .anyMatch(
                    a ->
                        a.payload().path("downloaded").asBoolean()
                            && Long.valueOf(FILE).equals(a.attachments().get("big.bin")));
      }
    }
    System.exit(whole ? 0 : 1);
  }
}
