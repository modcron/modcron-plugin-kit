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
import com.modcron.testing.TestProxy;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A client from {@code KitHttp.of(host, …)} goes through the server's outbound proxy and signs in
 * to it, as {@code host.httpClient()} gives: the kit replaces neither.
 */
class ThroughTheProxyTest {

  @NodeType(id = "kit-call", name = "Kit call", category = "general")
  public static class Call implements ProcessNode<Call.Config> {
    public record Config(@Field String base) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
      try (KitHttp http = KitHttp.of(host, host.config().base()).service("Example").build();
          KitAnswer a = http.send(KitRequest.get("/items"))) {
        return Outputs.to("out", in.withPayload(a.json()));
      }
    }
  }

  @Test
  void callsGoThroughTheServersProxyWithItsSignIn() throws Exception {
    try (StandIn service = new StandIn();
        TestProxy proxy = TestProxy.start().signIn("proxy-user", "proxy-pw")) {
      service.then(Reply.of(200, "{\"via\":\"proxy\"}"));
      String base = "http://api.example.test:" + service.port();
      try (NodeHarness h =
          NodeHarness.of(Call.class)
              .config(Map.of("base", base))
              .proxy(proxy.url(), "proxy-user", "proxy-pw")
              .start()) {
        h.send("{}");
        assertThat(h.next("out").payload().path("via").asString()).isEqualTo("proxy");
      }
      assertThat(proxy.asked())
          .anySatisfy(
              a -> {
                assertThat(a.target()).isEqualTo("api.example.test:" + service.port());
                assertThat(a.proxyAuthorization()).startsWith("Basic ");
              });
      // The proxy's sign-in went to the proxy only, never to the service.
      assertThat(service.asked().getFirst().header("Proxy-Authorization")).isNull();
      assertThat(service.asked().getFirst().header("Authorization")).isNull();
    }
  }
}
