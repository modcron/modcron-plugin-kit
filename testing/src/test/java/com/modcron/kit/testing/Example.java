// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Page;
import com.modcron.kit.PollingTrigger;
import com.modcron.kit.Sleeper;
import com.modcron.kit.Tokens;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.FakeService.Seen;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeType;
import com.modcron.node.OAuth;
import com.modcron.node.ServiceType;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A plugin as a stranger would write it on the kit: a service with an update feed ({@code GET
 * /updates?after=n}, two items a page) and its polling trigger.
 */
final class Example {
  private Example() {}

  @ServiceType(id = "example-account", name = "Example account")
  @OAuth(
      authorizationUrl = "https://example.test/authorize",
      tokenUrl = "https://example.test/token",
      clientSecretField = "")
  public record Account(@Field String clientId) {}

  /** Example In: one message per new update. */
  @NodeType(id = "example-in", name = "Example In", category = "triggers")
  public static class In extends PollingTrigger<In.Config> {
    public record Config(
        @Field String base,
        @Field(defaultValue = "60") Integer pollSeconds,
        @Field(kind = FieldKind.SERVICE, serviceType = "example-account") String account) {}

    private KitHttp http;

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(c.pollSeconds());
    }

    @Override
    protected String serviceName(Config c) {
      return "Example";
    }

    /** What it signs in with: the account's access token. */
    private record SignIn(String token) {}

    @Override
    protected Record signsInWith(TriggerHost<Config> host) throws Exception {
      return new SignIn(host.accessToken(host.config().account()));
    }

    @Override
    protected String credentialName(Config c) {
      return null; // signed in again, not corrected
    }

    Tokens tokens(TriggerHost<Config> host) {
      return Tokens.of(host, host.config().account());
    }

    @Override
    protected void started(TriggerHost<Config> host) {
      http =
          KitHttp.of(host, host.config().base())
              .service("Example")
              .waits(waits())
              .bearer(tokens(host))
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
      long after = poll.firstRun() ? 0 : poll.place().asLong();
      try (KitAnswer a = http.send(KitRequest.get("/updates").query("after", "" + after))) {
        JsonNode body = a.json();
        List<Page.Item> items = new ArrayList<>();
        for (JsonNode item : body.path("items")) {
          items.add(Page.Item.of(item.path("id").asString(), item));
        }
        return new Page(items, body.path("next"), body.path("more").asBoolean());
      }
    }
  }

  /** The trigger for tests: its calls do not wait in real time. */
  @NodeType(id = "example-in-test", name = "Example In", category = "triggers")
  public static class TestIn extends In {
    @Override
    public Sleeper waits() {
      return d -> {};
    }
  }

  /** Example In in long-poll mode, for tests: the service holds a poll until something is new. */
  @NodeType(id = "example-in-long-test", name = "Example In (long polls)", category = "triggers")
  public static class TestLongIn extends TestIn {
    @Override
    protected boolean longPolls(Config c) {
      return true;
    }
  }

  /** The service's feed. */
  static final class Feed {
    final List<String> items = new CopyOnWriteArrayList<>();

    /** A new update, numbered after the others. */
    String add() {
      String id = "new" + (items.size() + 1);
      items.add(id);
      return id;
    }

    Answer answer(Seen s) {
      long after = Long.parseLong(s.q("after"));
      ObjectNode o = JsonNodeFactory.instance.objectNode();
      ArrayNode list = o.putArray("items");
      long next = after;
      for (int i = (int) after; i < items.size() && list.size() < 2; i++) {
        list.addObject().put("id", items.get(i));
        next = i + 1;
      }
      o.put("next", next);
      o.put("more", next < items.size());
      return Answer.json(o.toString());
    }
  }
}
