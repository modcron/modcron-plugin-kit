// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeMemory;
import com.modcron.node.TlsTrust;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Clients made with {@code KitHttp.of} share one JDK client per trust, counted: the last to close
 * shuts it down, and the host is asked for every one, so a node not allowed the unverified client
 * is refused it even while another holds it.
 */
class SharedClientTest {

  /** The words a host without "skips TLS checks" refuses an unverified client with. */
  static final String REFUSED = "This node's type does not say it skips TLS checks.";

  /**
   * A processing node's host that gives client builders and refuses the unverified one unless told.
   */
  @SuppressWarnings("unchecked")
  static NodeHost<Record> host(boolean maySkipChecks) {
    InvocationHandler h =
        (proxy, m, args) ->
            switch (m.getName()) {
              case "httpClient" -> {
                if (args != null && args[0] == TlsTrust.UNVERIFIED && !maySkipChecks) {
                  throw new NodeError(REFUSED);
                }
                yield HttpClient.newBuilder();
              }
              case "memory" -> NodeMemory.UNCOUNTED;
              case "now" -> Instant.now();
              case "log" -> null;
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == args[0];
              case "toString" -> "test host";
              default ->
                  m.isDefault() ? InvocationHandler.invokeDefault(proxy, m, args) : (Object) null;
            };
    return (NodeHost<Record>)
        Proxy.newProxyInstance(
            SharedClientTest.class.getClassLoader(), new Class<?>[] {NodeHost.class}, h);
  }

  static long selectorThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(Thread::isAlive)
        .filter(t -> t.getName().matches("HttpClient-\\d+-SelectorManager"))
        .count();
  }

  @AfterEach
  void noneLeft() {
    synchronized (KitHttp.SHARED) {
      assertThat(KitHttp.SHARED).isEmpty();
    }
  }

  @Test
  void twentyClientsShareOneJdkClientAndItIsGoneWhenTheLastCloses() throws Exception {
    long before = selectorThreads();
    List<KitHttp> clients = new ArrayList<>();
    try (StandIn service = new StandIn()) {
      for (int i = 0; i < 20; i++) {
        service.then(Reply.of(200, "{\"n\":" + i + "}"));
      }
      NodeHost<Record> host = host(false);
      for (int i = 0; i < 20; i++) {
        clients.add(KitHttp.of(host, service.base()).service("Example").build());
      }
      for (int i = 0; i < 20; i++) {
        try (KitAnswer a = clients.get(i).send(KitRequest.get("/items"))) {
          assertThat(a.json().path("n").asInt()).isEqualTo(i);
        }
      }
      synchronized (KitHttp.SHARED) {
        assertThat(KitHttp.SHARED).containsOnlyKeys(TlsTrust.VERIFIED);
        assertThat(KitHttp.SHARED.get(TlsTrust.VERIFIED).holders).isEqualTo(20);
      }
      assertThat(selectorThreads()).isLessThanOrEqualTo(before + 1);
      // all but one let go: the last still works
      for (int i = 0; i < 19; i++) {
        clients.get(i).close();
      }
      service.then(Reply.of(200, "{\"last\":true}"));
      try (KitAnswer a = clients.get(19).send(KitRequest.get("/items"))) {
        assertThat(a.json().path("last").asBoolean()).isTrue();
      }
    } finally {
      clients.forEach(KitHttp::close);
    }
    long end = System.currentTimeMillis() + 5000;
    while (selectorThreads() > before && System.currentTimeMillis() < end) {
      Thread.sleep(20);
    }
    assertThat(selectorThreads()).isLessThanOrEqualTo(before);
  }

  @Test
  void eachTrustHasItsOwnAndTheHostIsAskedEveryTime() throws Exception {
    try (StandIn service = new StandIn()) {
      KitHttp loose = KitHttp.of(host(true), service.base(), TlsTrust.UNVERIFIED).build();
      KitHttp strict = KitHttp.of(host(false), service.base(), TlsTrust.VERIFIED).build();
      try {
        synchronized (KitHttp.SHARED) {
          assertThat(KitHttp.SHARED).containsOnlyKeys(TlsTrust.VERIFIED, TlsTrust.UNVERIFIED);
        }
        // the unverified client is open, yet a node not allowed it is refused in the host's words
        assertThatThrownBy(() -> KitHttp.of(host(false), service.base(), TlsTrust.UNVERIFIED))
            .isInstanceOf(NodeError.class)
            .hasMessage(REFUSED);
        synchronized (KitHttp.SHARED) {
          assertThat(KitHttp.SHARED.get(TlsTrust.UNVERIFIED).holders).isEqualTo(1);
        }
      } finally {
        loose.close();
        strict.close();
      }
    }
  }

  @Test
  void closingTwiceLetsGoOnceAndAClosedClientSendsNothing() throws Exception {
    try (StandIn service = new StandIn()) {
      KitHttp a = KitHttp.of(host(false), service.base()).build();
      KitHttp b = KitHttp.of(host(false), service.base()).build();
      a.close();
      a.close();
      synchronized (KitHttp.SHARED) {
        assertThat(KitHttp.SHARED.get(TlsTrust.VERIFIED).holders).isEqualTo(1);
      }
      assertThatThrownBy(() -> a.send(KitRequest.get("/items")))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("This client is closed");
      b.close();
      assertThat(service.asked()).isEmpty();
    }
  }

  @Test
  void aClientFromABuilderOfYourOwnIsNotShared() throws Exception {
    try (StandIn service = new StandIn();
        KitHttp own = KitHttp.builder(HttpClient.newBuilder(), service.base()).build()) {
      synchronized (KitHttp.SHARED) {
        assertThat(KitHttp.SHARED).isEmpty();
      }
      service.then(Reply.of(200, "{}"));
      try (KitAnswer a = own.send(KitRequest.get("/items"))) {
        assertThat(a.status()).isEqualTo(200);
      }
    }
  }
}
