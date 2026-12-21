// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Page;
import com.modcron.kit.PollingTrigger;
import com.modcron.kit.Sleeper;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Field;
import com.modcron.node.NodeType;
import com.modcron.node.Overloaded;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.LongNode;

/**
 * The small-heap limit test's work, run by {@link SmallHeapTest} in a JVM of its own at 128 MB: a
 * real engine with working memory as a server at that heap sets it ({@link SmallServer}, 16 MiB),
 * and two pollers in one flow reading answers of 10 MB (the answer cap there once was) at the same time, each
 * sent on as an attachment made from the answer's working memory (no copy). The server's working
 * memory lets one large answer in at a time; the other poller is told the server is busy and tries
 * again next time, so the JVM never runs out of memory. Prints what each poller sent; exits 0 when
 * both sent every item whole, 1 otherwise.
 *
 * <p>Arguments: {@code length} (answers with a Content-Length), {@code chunked} (without), or
 * {@code attachment} (files of 11 MB without a length, asked for as attachments); then, if given,
 * the size of each answer in bytes.
 */
public final class TwoPollersAtTheCap {
  /** Items each poller sends. */
  static final int ITEMS = 3;

  /** How long both may take, in real time. */
  static final Duration LIMIT = Duration.ofSeconds(120);

  /** Whether the files are asked for as attachments (the 50 MB attachment cap). */
  static boolean AS_ATTACHMENT;

  /** Polls a poller was told the server is busy. */
  static final AtomicInteger BUSY = new AtomicInteger();

  private TwoPollersAtTheCap() {}

  /** A trigger whose items are files of 10 MB, one a page, polled every second. */
  @NodeType(id = "kit-big-files", name = "Big Files", category = "triggers")
  public static class BigFiles extends PollingTrigger<BigFiles.Config> {
    public record Config(@Field String base, @Field String feed) {}

    private KitHttp http;

    @Override
    public Sleeper waits() {
      return d -> {}; // the fake answers at once; nothing to wait for in real time
    }

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(1);
    }

    @Override
    protected String serviceName(Config c) {
      return "Files " + c.feed();
    }

    @Override
    protected void started(TriggerHost<Config> host) {
      http = KitHttp.of(host, host.config().base()).service(serviceName(host.config())).build();
    }

    @Override
    protected void stopping(TriggerHost<Config> host) {
      if (http != null) {
        http.close();
      }
    }

    @Override
    protected Page poll(Poll<Config> poll) throws Exception {
      String feed = poll.config().feed();
      long after = poll.firstRun() ? 0 : poll.place().asLong();
      if (after >= ITEMS) {
        return Page.last(List.of(), null);
      }
      String id = feed + "-" + (after + 1);
      KitRequest get = KitRequest.get("/" + feed + "/" + (after + 1));
      if (AS_ATTACHMENT) {
        get.asAttachment();
      }
      try (KitAnswer file = http.send(get)) {
        var payload = JsonNodeFactory.instance.objectNode().put("id", id).put("size", file.size());
        Page.Item item = Page.Item.of(id, payload).with(file.attachment(id + ".json"));
        return new Page(List.of(item), LongNode.valueOf(after + 1), after + 1 < ITEMS);
      } catch (Overloaded busy) {
        if (BUSY.incrementAndGet() <= 3) {
          System.out.println("Busy: " + busy.getMessage());
        }
        throw busy;
      }
    }
  }

  public static void main(String[] args) throws Exception {
    boolean withLength = args.length > 0 && args[0].equals("length");
    AS_ATTACHMENT = args.length > 0 && args[0].equals("attachment");
    // an attachment of 11 MiB, sent without a length: over the share, under the attachment cap,
    // and fitting alone (twice it) at this heap
    long cap = AS_ATTACHMENT ? 11L * 1024 * 1024 : 10L * 1024 * 1024;
    if (args.length > 1) {
      cap = Long.parseLong(args[1]); // a size of the caller's, such as one scaled to a larger heap
    }
    long heapMib = Runtime.getRuntime().maxMemory() >> 20;
    List<SmallServer.Arrived> arrived;
    System.out.println(
        "Heap: "
            + heapMib
            + " MB; answers of "
            + cap
            + (withLength ? " with" : " without")
            + " a length");
    try (FakeService fake = FakeService.start()) {
      for (String feed : List.of("a", "b")) {
        for (int n = 1; n <= ITEMS; n++) {
          Answer a = Answer.generated("{\"text\":\"", cap, "\"}");
          fake.on("GET", "/" + feed + "/" + n, s -> withLength ? a.withLength() : a);
        }
      }
      try (SmallServer server = SmallServer.start(BigFiles.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MB");
        server
            .node("a", "kit-big-files", Map.of("base", fake.base(), "feed", "a"))
            .toSink("a", "out");
        server
            .node("b", "kit-big-files", Map.of("base", fake.base(), "feed", "b"))
            .toSink("b", "out");
        server.deploy(); // both start, and poll at start, at once
        server.awaitArrived(2 * ITEMS, LIMIT);
        arrived = server.arrived();
      }
    }
    boolean whole = arrived.size() == 2 * ITEMS;
    for (SmallServer.Arrived a : arrived) {
      String id = a.payload().path("id").asString();
      Long size = a.attachments().get(id + ".json");
      System.out.println(id + ": " + size + " bytes");
      whole &= size != null && size == cap;
    }
    System.out.println("Sent: " + arrived.size() + " of " + 2 * ITEMS + "; busy polls: " + BUSY);
    System.exit(whole ? 0 : 1);
  }
}
