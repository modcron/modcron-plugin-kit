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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.LongNode;

/**
 * Work run in a JVM of its own: {@code n} pollers in one flow on a real engine with the server's
 * working memory for this heap, each reading one JSON answer from a fake service in another JVM and
 * parsing it whole ({@link KitAnswer#json()}). Prints what was delivered and every refusal in words;
 * exits 0 when every poller delivered, 1 otherwise (out of memory ends it with 3).
 *
 * <p>Arguments: the fake's base address, the number of pollers, the seconds to wait.
 */
public final class JsonAnswersChild {
  static final ConcurrentLinkedQueue<String> WORDS = new ConcurrentLinkedQueue<>();

  /** Whether each poller sends the parsed tree on as its item (else a few figures about it). */
  static volatile boolean SEND_TREE;

  private JsonAnswersChild() {}

  /** A trigger with one item: the JSON answer at {@code /feed}, parsed whole. */
  @NodeType(id = "kit-json-answer", name = "JSON Answer", category = "triggers")
  public static class JsonAnswer extends PollingTrigger<JsonAnswer.Config> {
    public record Config(@Field String base, @Field String feed) {}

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
      return "Records " + c.feed();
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
      if (!poll.firstRun()) {
        return Page.last(List.of(), null);
      }
      String feed = poll.config().feed();
      try (KitAnswer a = http.send(KitRequest.get("/" + feed))) {
        JsonNode tree = a.json();
        var payload =
            JsonNodeFactory.instance
                .objectNode()
                .put("id", feed)
                .put("bytes", a.size())
                .put("top", tree.size());
        if (SEND_TREE) {
          payload.set("tree", tree);
        }
        return new Page(List.of(Page.Item.of(feed, payload)), LongNode.valueOf(1), false);
      } catch (Exception e) {
        WORDS.add(feed + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
        throw e;
      }
    }
  }

  public static void main(String[] args) throws Exception {
    String base = args[0];
    int n = Integer.parseInt(args[1]);
    Duration limit = Duration.ofSeconds(Long.parseLong(args[2]));
    SEND_TREE = args.length > 3 && args[3].equals("tree");
    List<SmallServer.Arrived> arrived;
    try (SmallServer server = SmallServer.start(JsonAnswer.class)) {
      System.out.println(
          "Heap: "
              + (Runtime.getRuntime().maxMemory() >> 20)
              + " MB; working memory: "
              + (server.workBytes() >> 20)
              + " MB; pollers: "
              + n);
      for (int i = 1; i <= n; i++) {
        server
            .node("p" + i, "kit-json-answer", Map.of("base", base, "feed", "f" + i))
            .toSink("p" + i, "out");
      }
      server.deploy();
      server.awaitArrived(n, limit);
      arrived = new ArrayList<>(server.arrived());
    }
    for (SmallServer.Arrived a : arrived) {
      System.out.println("Delivered: " + a.payload().path("id") + " " + a.payload().path("bytes"));
    }
    List<String> distinct = WORDS.stream().distinct().toList();
    for (String w : distinct.subList(0, Math.min(6, distinct.size()))) {
      System.out.println("Words: " + w);
    }
    System.out.println("Refusals: " + WORDS.size());
    System.out.println("Sent: " + arrived.size() + " of " + n);
    System.exit(arrived.size() == n ? 0 : 1);
  }
}
