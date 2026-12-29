// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeType;
import com.modcron.node.ServiceType;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A small feed service and its polling trigger, for the poller's tests: {@code GET
 * /updates?after=n} answers the items numbered above n, two at a time, and the number of the last.
 */
final class Feed {
  private Feed() {}

  @ServiceType(id = "kit-feed-account", name = "Feed account")
  @com.modcron.node.OAuth(
      authorizationUrl = "https://feed.example/authorize",
      tokenUrl = "https://feed.example/token",
      clientSecretField = "")
  public record Account(@Field String clientId) {}

  /** The trigger: its place is the number of the last item sent. */
  @NodeType(id = "kit-feed-in", name = "Feed In", category = "triggers")
  public static class In extends PollingTrigger<In.Config> {
    public record Config(
        @Field String base,
        @Field(defaultValue = "60") Integer pollSeconds,
        @Field(kind = FieldKind.SERVICE, serviceType = "kit-feed-account") String account) {}

    KitHttp http;

    /** Set by a test: the poll says the service is not set up yet, in these words. */
    static volatile String notSetUp;

    /** What the last failed poll was taken for. */
    static volatile Trouble sorted;

    @Override
    protected Trouble trouble(Throwable e) {
      Trouble t = super.trouble(e);
      sorted = t;
      return t;
    }

    /** The waits of its calls, which pass at once in these tests. */
    static final List<Duration> WAITED = new CopyOnWriteArrayList<>();

    /** Set by a test that wants the real waits. */
    static volatile boolean realWaits;

    @Override
    public Sleeper waits() {
      return realWaits ? super.waits() : WAITED::add;
    }

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(c.pollSeconds());
    }

    @Override
    protected String serviceName(Config c) {
      return "Feed";
    }

    @Override
    protected void started(TriggerHost<Config> host) {
      http =
          KitHttp.of(host, host.config().base())
              .service("Feed")
              .waits(waits())
              .bearer(Tokens.of(host, host.config().account()))
              .build();
    }

    @Override
    protected void stopping(TriggerHost<Config> host) {
      if (http != null) {
        http.close();
      }
    }

    @Override
    protected JsonNode upgradePlace(com.modcron.node.Context node) {
      return node.get("old.last"); // where an earlier version kept it
    }

    @Override
    protected Page poll(Poll<Config> poll) throws Exception {
      String waiting = notSetUp;
      if (waiting != null) {
        throw new NotSetUp(waiting);
      }
      long after = poll.firstRun() ? 0 : poll.place().asLong();
      try (KitAnswer a = http.send(KitRequest.get("/updates").query("after", "" + after))) {
        JsonNode body = a.json();
        List<Page.Item> items = new ArrayList<>();
        for (JsonNode item : body.path("items")) {
          items.add(item(item));
        }
        return new Page(items, body.path("next"), body.path("more").asBoolean());
      }
    }

    /** One item; {@link Files} adds the item's file. */
    Page.Item item(JsonNode item) throws Exception {
      return Page.Item.of(item.path("id").asString(), item);
    }
  }

  /** The same trigger, sending each item with its file ({@code GET /files/<id>}) attached. */
  @NodeType(id = "kit-feed-files", name = "Feed Files", category = "triggers")
  public static class Files extends In {
    @Override
    Page.Item item(JsonNode item) throws Exception {
      String id = item.path("id").asString();
      try (KitAnswer file = http.send(KitRequest.get("/files/" + id).asAttachment())) {
        return Page.Item.of(id, item).with(file.attachment(id + ".txt"));
      }
    }
  }

  /** The service's side: items, and a way to break it. */
  static final class Service {
    final List<String> items = new CopyOnWriteArrayList<>();
    volatile Function<StandIn.Asked, Reply> trouble;

    Reply answer(StandIn.Asked a) {
      Function<StandIn.Asked, Reply> t = trouble;
      if (t != null) {
        return t.apply(a);
      }
      if (a.path().startsWith("/files/")) {
        String id = a.path().substring("/files/".length());
        return Reply.of(200, "the file of " + id, "Content-Type", "text/plain");
      }
      long after = Long.parseLong(q(a, "after"));
      ObjectNode o = JsonNodeFactory.instance.objectNode();
      ArrayNode list = o.putArray("items");
      long next = after;
      for (int i = (int) after; i < items.size() && list.size() < 2; i++) {
        list.addObject().put("id", items.get(i)).put("n", i + 1);
        next = i + 1;
      }
      o.put("next", next);
      o.put("more", next < items.size());
      return Reply.of(200, o.toString(), "Content-Type", "application/json");
    }

    static String q(StandIn.Asked a, String name) {
      for (String p : a.query() == null ? new String[0] : a.query().split("&")) {
        if (p.startsWith(name + "=")) {
          return p.substring(name.length() + 1);
        }
      }
      return null;
    }
  }
}
