// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Multipart;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Attachment;
import com.modcron.node.Field;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The upload limit test's work, run by {@link StreamedUploadTest} in a JVM of its own at 128 MB:
 * a node in a real engine ({@link SmallServer}) holds a 40 MB file as an attachment and uploads it
 * as a multipart form, with less than 40 MB of the heap left free. A streamed upload goes through;
 * one that copies the file into an array runs the JVM out of memory. Exits 0 when the service got
 * the whole form, 1 otherwise.
 *
 * <p>Argument: {@code stream} (the kit's {@link Multipart}, streamed from the attachment) or {@code
 * copy} (the file read into an array first: the control, which must run out of memory).
 */
public final class BigUpload {
  static final long FILE = 40L * 1024 * 1024;

  /** What the heap keeps free while the upload runs: less than the file. */
  static final long FREE = 28L * 1024 * 1024;

  static boolean COPY;

  private BigUpload() {}

  /** Sends one message at start. */
  @NodeType(id = "kit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(host.json().objectNode())));
    }
  }

  /** Makes a 40 MB attachment, leaves less than that free, and uploads it. */
  @NodeType(id = "kit-big-upload", name = "Big Upload", category = "general")
  public static class Uploader implements ProcessNode<Uploader.Config> {
    public record Config(@Field String base) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
      MemoryLease lease = host.memory().reserve(MemoryEstimate.bytes(FILE), Duration.ofSeconds(30));
      byte[] bytes = new byte[(int) FILE];
      Arrays.fill(bytes, (byte) 'x');
      Attachment file = lease.attachment("big.bin", "application/octet-stream", bytes);
      bytes = null;
      List<byte[]> ballast = ballast();
      System.out.println(
          "Free before the upload: " + (free() >> 20) + " MiB (" + ballast.size() + " MiB held)");
      Multipart form = Multipart.form().field("note", "a big one");
      if (COPY) {
        byte[] copy;
        try (InputStream s = file.openStream()) {
          copy = s.readAllBytes(); // what a plugin without a streamed body would do
        }
        form.file("file", "big.bin", "application/octet-stream", copy.length,
            () -> new java.io.ByteArrayInputStream(copy));
      } else {
        form.file("file", "big.bin", file);
      }
      try (KitHttp http = KitHttp.of(host, host.config().base()).service("Uploads").build();
          KitAnswer a = http.send(KitRequest.post("/upload").body(form))) {
        long got = a.json().path("size").asLong();
        ballast.clear();
        lease.close();
        return Outputs.to(
            "out",
            in.withPayload(host.json().objectNode().put("sent", form.length()).put("got", got)));
      }
    }
  }

  /** Holds the heap's free room in 1 MiB pieces until only {@link #FREE} is left. */
  static List<byte[]> ballast() {
    System.gc();
    List<byte[]> held = new ArrayList<>();
    while (free() - (1 << 20) > FREE) {
      held.add(new byte[1 << 20]);
    }
    return held;
  }

  static long free() {
    Runtime r = Runtime.getRuntime();
    return r.maxMemory() - (r.totalMemory() - r.freeMemory());
  }

  public static void main(String[] args) throws Exception {
    COPY = args.length > 0 && args[0].equals("copy");
    System.out.println(
        "Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB; " + (COPY ? "copy" : "stream"));
    boolean whole;
    try (FakeService fake = FakeService.start().keepBodies(64 * 1024)) {
      fake.on("POST", "/upload", s -> Answer.json("{\"size\":" + s.size() + "}"));
      try (SmallServer server = SmallServer.start(Once.class, Uploader.class)) {
        server.node("once", "kit-once", Map.of());
        server.node("up", "kit-big-upload", Map.of("base", fake.base()));
        server.wire("once", "out", "up");
        server.toSink("up", "out");
        server.toSink("up", "error");
        server.deploy();
        server.awaitArrived(1, Duration.ofSeconds(120));
        var arrived = server.arrived();
        System.out.println("Arrived: " + arrived);
        whole =
            arrived.size() == 1
                && arrived.getFirst().payload().path("got").asLong()
                    == arrived.getFirst().payload().path("sent").asLong()
                && arrived.getFirst().payload().path("sent").asLong() > FILE;
      }
    }
    System.exit(whole ? 0 : 1);
  }
}
