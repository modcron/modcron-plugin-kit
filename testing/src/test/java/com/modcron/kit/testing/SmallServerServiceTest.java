// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeType;
import com.modcron.node.ServiceType;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A node in a SmallServer gets the services it names, their secret fields filled in. */
class SmallServerServiceTest {

  @ServiceType(id = "kit-test-keyed", name = "Keyed service")
  public record Keyed(@Field String address, @Field(kind = FieldKind.SECRET) String key) {}

  /** Sends one message at start saying what it got of its service. */
  @NodeType(id = "kit-test-keyed-in", name = "Keyed In", category = "triggers")
  public static class KeyedIn implements TriggerNode<KeyedIn.Config> {
    public record Config(
        @Field(kind = FieldKind.SERVICE, serviceType = "kit-test-keyed") String service) {}

    @Override
    public void start(TriggerHost<Config> host) throws Exception {
      Keyed k = host.service(host.config().service(), Keyed.class);
      var p = host.json().objectNode().put("address", k.address()).put("key", k.key());
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(p)));
    }
  }

  @Test
  void aServicesSecretReachesTheNode() throws Exception {
    try (SmallServer server = SmallServer.start(KeyedIn.class, Keyed.class)) {
      server.service("svc", new Keyed("https://example.test", "the-key-123"));
      server.node("in", "kit-test-keyed-in", Map.of("service", "svc")).toSink("in", "out");
      server.deploy();
      assertThat(server.awaitArrived(1, Duration.ofSeconds(20))).isTrue();
      var p = server.arrived().getFirst().payload();
      assertThat(p.path("address").asString()).isEqualTo("https://example.test");
      assertThat(p.path("key").asString()).isEqualTo("the-key-123");
    }
  }

  @Test
  void aServiceOfATypeNotGivenAtStartIsRefusedInWords() {
    try (SmallServer server = SmallServer.start(KeyedIn.class)) {
      assertThatThrownBy(() -> server.service("svc", new Keyed("a", "b")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("give Keyed.class to SmallServer.start(...)");
    }
  }
}
