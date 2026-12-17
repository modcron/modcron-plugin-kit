// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.LongNode;

/**
 * A client's waits on the engine's own host, not a hand-written one: the engine has one host class
 * for every node, so a client cannot tell a trigger's host by its class. A processing node's client
 * waits through {@code host::sleep}; a trigger's through its own waits.
 */
class RealHostWaitsTest {
  StandIn service;

  @BeforeEach
  void up() throws Exception {
    service = new StandIn();
  }

  @AfterEach
  void down() {
    service.close();
  }

  /** Calls the service once per message with a client from {@code KitHttp.of(host, base)}. */
  @NodeType(id = "kit-wait-caller", name = "Caller", category = "general")
  public static class Caller implements ProcessNode<Caller.Config> {
    public record Config(@Field String base) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
      try (KitHttp http = KitHttp.of(host, host.config().base()).service("Example").build();
          KitAnswer a = http.send(KitRequest.get("/items"))) {
        return Outputs.to("out", in.withPayload(a.json()));
      }
    }
  }

  @Test
  void aProcessingNodeOnTheEnginesHostWaitsOutA429AndGetsTheAnswer() {
    service.then(Reply.of(429, "slow down", "Retry-After", "1"), Reply.of(200, "{\"n\":1}"));
    try (NodeHarness h = NodeHarness.of(Caller.class).config(Map.of("base", service.base())).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("n").asInt()).isEqualTo(1);
      assertThat(service.asked()).hasSize(2);
      assertThat(h.log()).anyMatch(l -> l.contains("waiting 1 s, then trying again (try 2 of 5)"));
    }
  }

  @Test
  void aProcessingNodeOnTheEnginesHostWaitsOutA503OnAGet() {
    service.then(Reply.of(503, "down"), Reply.of(200, "{\"n\":2}"));
    try (NodeHarness h = NodeHarness.of(Caller.class).config(Map.of("base", service.base())).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("n").asInt()).isEqualTo(2);
    }
  }

  /** A poller whose client comes from {@link PollingTrigger#client}: the trigger's own waits. */
  @NodeType(id = "kit-wait-poller", name = "Poller", category = "triggers")
  public static class Poller extends PollingTrigger<Poller.Config> {
    public record Config(@Field String base) {}

    private KitHttp http;

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(60);
    }

    @Override
    protected String serviceName(Config c) {
      return "Example";
    }

    @Override
    protected void started(TriggerHost<Config> host) {
      http = client(host, host.config().base()).service("Example").build();
    }

    @Override
    protected void stopping(TriggerHost<Config> host) {
      if (http != null) {
        http.close();
      }
    }

    @Override
    protected Page poll(Poll<Config> poll) throws Exception {
      try (KitAnswer a = http.send(KitRequest.get("/items"))) {
        return Page.last(List.of(Page.Item.of("1", a.json())), LongNode.valueOf(1));
      }
    }
  }

  @Test
  void aPollersClientWaitsWithTheTriggersOwnWaits() throws Exception {
    service.then(Reply.of(429, "slow down", "Retry-After", "1"), Reply.of(200, "{\"n\":3}"));
    try (NodeHarness h = NodeHarness.of(Poller.class).config(Map.of("base", service.base())).start()) {
      h.advance(java.time.Duration.ZERO); // the poll at start: a tick due at once
      assertThat(h.next("out").payload().path("n").asInt()).isEqualTo(3);
      assertThat(h.report().crashes()).isZero();
      assertThat(service.asked()).hasSize(2);
    }
  }
}
