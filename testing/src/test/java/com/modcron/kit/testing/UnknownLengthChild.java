// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Page;
import com.modcron.kit.PollingTrigger;
import com.modcron.kit.Sleeper;
import com.modcron.node.Field;
import com.modcron.node.NodeType;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.LongNode;

/**
 * Work run in a JVM of its own: {@code n} pollers on a real engine with the server's working memory
 * for this heap, each reading one answer with no cap, from a fake service in another JVM. Exits 0
 * when every poller delivered, 1 otherwise (out of memory ends it with 3).
 *
 * <p>Arguments: the fake's base address, the number of pollers, the seconds to wait, and {@code
 * read} (the item says the size) or {@code attach} (the answer goes on as the item's attachment);
 * then, if given, the call's time limit in seconds (10), and {@code
 * post} for a call the client never sends again by itself.
 */
public final class UnknownLengthChild {
  static final ConcurrentLinkedQueue<String> WORDS = new ConcurrentLinkedQueue<>();

  private UnknownLengthChild() {}

  @NodeType(id = "kit-unknown-length", name = "Unknown Length", category = "triggers")
  public static class In extends PollingTrigger<In.Config> {
    public record Config(@Field String base, @Field String feed, @Field Boolean attach, @Field Integer limit, @Field Boolean post) {}

    private KitHttp http;

    @Override
    public Sleeper waits() {
      return d -> {};
    }

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(1);
    }

    @Override
    protected String serviceName(Config c) {
      return "Large " + c.feed();
    }

    @Override
    protected void started(TriggerHost<Config> host) {
      http =
          client(host, host.config().base())
              .service(serviceName(host.config()))
              .attachmentCap(KitHttp.NO_ANSWER_CAP)
              .timeout(Duration.ofSeconds(host.config().limit()))
              .build();
    }

    @Override
    protected void stopping(TriggerHost<Config> host) {
      if (http != null) {
        http.close();
      }
    }

    @Override
    protected Page poll(Poll<Config> poll) throws Exception {
      if (!poll.firstRun()) {
        return Page.last(List.of(), null);
      }
      Config c = poll.config();
      String path = "/" + c.feed();
      KitRequest get = c.post() ? KitRequest.post(path) : KitRequest.get(path);
      try (KitAnswer a = http.send(c.attach() ? get.asAttachment() : get)) {
        Page.Item item =
            Page.Item.of(
                c.feed(), JsonNodeFactory.instance.objectNode().put("id", c.feed()).put("bytes", a.size()));
        return Page.last(
            List.of(c.attach() ? item.with(a.attachment("large.bin")) : item), LongNode.valueOf(1));
      } catch (Exception e) {
        WORDS.add(c.feed() + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
        throw e;
      }
    }
  }

  public static void main(String[] args) throws Exception {
    int n = Integer.parseInt(args[1]);
    int sent;
    try (SmallServer server = SmallServer.start(In.class)) {
      System.out.println(
          "Heap: "
              + (Runtime.getRuntime().maxMemory() >> 20)
              + " MB; working memory: "
              + (server.workBytes() >> 20)
              + " MB");
      for (int i = 1; i <= n; i++) {
        server
            .node(
                "p" + i,
                "kit-unknown-length",
                Map.of("base", args[0], "feed", "f" + i, "attach", args[3].equals("attach"),
                    "limit", args.length > 4 ? Integer.parseInt(args[4]) : 10,
                    "post", args.length > 5 && args[5].equals("post")))
            .toSink("p" + i, "out");
      }
      server.deploy();
      server.awaitArrived(n, Duration.ofSeconds(Long.parseLong(args[2])));
      sent = server.arrived().size();
      // an item the inboxes refuse is told by the trigger's alarm only: the poll had returned
      server.engine().monitor().alarms().forEach(a -> System.out.println("Alarm: " + a.text()));
      for (SmallServer.Arrived a : server.arrived()) {
        System.out.println("Delivered: " + a.payload() + " " + a.attachments());
      }
    }
    WORDS.stream().distinct().limit(4).forEach(w -> System.out.println("Words: " + w));
    System.out.println("Refusals: " + WORDS.size());
    // the first ask of each: a node that is asked once, not a poller, has only that one
    System.out.println(
        "Refused: "
            + WORDS.stream().map(w -> w.substring(0, w.indexOf(':'))).distinct().sorted().toList());
    System.out.println("Ended: " + sent + " of " + n);
    System.exit(sent == n ? 0 : 1);
  }
}
