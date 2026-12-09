// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A client made with {@code KitHttp.of(host, …)} of a simulated node ({@code host.simulating()})
 * tries once and says what a real run would do; of a running node, it tries again as usual.
 */
class SimulatedTest {

  @NodeType(id = "kit-simulated-call", name = "Kit call", category = "general")
  public static class Call implements ProcessNode<Call.Config> {
    public record Config(@Field String base) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
      try (KitHttp http =
              KitHttp.of(host, host.config().base()).service("Example").waits(d -> {}).build();
          KitAnswer a = http.send(KitRequest.get("/items"))) {
        return Outputs.to(
            "out", in.withPayload(host.json().stringNode(http.simulating() + " " + a.status())));
      }
    }
  }

  /** As {@link Call}, but from a client builder of its own (a pinned sslContext, say). */
  @NodeType(id = "kit-simulated-own-builder", name = "Kit call, own builder", category = "general")
  public static class OwnBuilder implements ProcessNode<Call.Config> {
    @Override
    public Outputs onMessage(Message in, NodeHost<Call.Config> host) throws NodeError {
      try (KitHttp http =
              KitHttp.of(host, java.net.http.HttpClient.newBuilder(), host.config().base())
                  .service("Example")
                  .waits(d -> {})
                  .build();
          KitAnswer a = http.send(KitRequest.get("/items"))) {
        return Outputs.to(
            "out", in.withPayload(host.json().stringNode(http.simulating() + " " + a.status())));
      }
    }
  }

  @Test
  void aClientFromABuilderOfItsOwnKeepsTheHostsSimulatedAndWords() throws Exception {
    try (StandIn service = new StandIn();
        NodeHarness h =
            NodeHarness.of(OwnBuilder.class)
                .config(Map.of("base", service.base()))
                .simulating(true)
                .start()) {
      service.then(Reply.of(503, "down"), Reply.of(200, "{}"));
      h.send("{}");
      assertThat(h.nextError().error().what())
          .isEqualTo("Example answered 503 Service Unavailable: down; a real run would try again");
      assertThat(service.asked()).hasSize(1);
    }
    try (StandIn service = new StandIn();
        NodeHarness h =
            NodeHarness.of(OwnBuilder.class).config(Map.of("base", service.base())).start()) {
      service.then(Reply.of(503, "down"), Reply.of(200, "{}"));
      h.send("{}");
      assertThat(h.next("out").payload().asString()).isEqualTo("false 200");
      assertThat(service.asked()).hasSize(2);
    }
  }

  @Test
  void aSimulatedNodesClientTriesOnceAndSaysWhatARealRunWouldDo() throws Exception {
    try (StandIn service = new StandIn();
        NodeHarness h =
            NodeHarness.of(Call.class)
                .config(Map.of("base", service.base()))
                .simulating(true)
                .start()) {
      service.then(Reply.of(503, "down"), Reply.of(200, "{}"));
      h.send("{}");
      assertThat(h.nextError().error().what())
          .isEqualTo("Example answered 503 Service Unavailable: down; a real run would try again");
      assertThat(service.asked()).hasSize(1);
    }
  }

  @Test
  void aRunningNodesClientTriesAgain() throws Exception {
    try (StandIn service = new StandIn();
        NodeHarness h = NodeHarness.of(Call.class).config(Map.of("base", service.base())).start()) {
      service.then(Reply.of(503, "down"), Reply.of(200, "{}"));
      h.send("{}");
      assertThat(h.next("out").payload().asString()).isEqualTo("false 200");
      assertThat(service.asked()).hasSize(2);
    }
  }
}
