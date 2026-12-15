// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import java.time.Duration;
import java.util.Map;

/**
 * The work of {@link BigDownloadAtTheCapTest}, run in a JVM of its own at 128 MB: one node
 * downloads a 50 MB file (the attachment cap) whose answer says its length, as an attachment,
 * with nothing else running (its size goes on, not the file). Exits 0 when the file arrived whole,
 * 1 otherwise; a JVM that ran out of memory exits 3.
 */
public final class BigDownloadAtTheCap {
  static final long FILE = 50L * 1024 * 1024;

  private BigDownloadAtTheCap() {}

  /** Downloads the file as an attachment. */
  @NodeType(id = "kit-cap-downloader", name = "Cap Downloader", category = "general")
  public static class Downloader implements ProcessNode<Downloader.Config> {
    public record Config(@Field String base) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
      try (KitHttp http = KitHttp.of(host, host.config().base()).service("Files").build();
          KitAnswer a = http.send(KitRequest.get("/big.bin").asAttachment())) {
        // The file is held as an attachment of the answer; what goes on is its size (the engine
        // would not carry a message of this size on the smallest server).
        long size = a.attachment("big.bin").size();
        return Outputs.to(
            "out",
            in.withPayload(host.json().objectNode().put("downloaded", true).put("size", size)));
      }
    }
  }

  public static void main(String[] args) throws Exception {
    boolean whole;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/big.bin", s -> Answer.generated("BIG", FILE, "").withLength());
      try (SmallServer server = SmallServer.start(BigUpload.Once.class, Downloader.class)) {
        server.node("once", "kit-once", Map.of());
        server.node("get", "kit-cap-downloader", Map.of("base", fake.base()));
        server.wire("once", "out", "get");
        server.toSink("get", "out").toSink("get", "error");
        server.deploy();
        server.awaitArrived(1, Duration.ofSeconds(60));
        var arrived = server.arrived();
        System.out.println("Arrived: " + arrived);
        whole =
            arrived.stream()
                .anyMatch(
                    a ->
                        a.payload().path("downloaded").asBoolean()
                            && a.payload().path("size").asLong() == FILE);
      }
    }
    System.exit(whole ? 0 : 1);
  }
}
