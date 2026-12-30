// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The server's stop for good, which the Node API the kit is built for lacks: a stand-in interface
 * plays it, on the host the harness gives.
 */
class HardFailTest {
  /** What a newer Node API's {@code TriggerHost} has. */
  public interface StopsForGood {
    void hardFail(String why);
  }

  StandIn standIn;
  Feed.Service feed;

  @BeforeEach
  void up() throws Exception {
    standIn = new StandIn();
    feed = new Feed.Service();
    standIn.handler(feed::answer);
  }

  @AfterEach
  void down() {
    standIn.close();
    PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
  }

  /** A host that has the method but did not override its default, which refuses. */
  public interface StopsByDefault extends TriggerHost<Feed.In.Config> {
    default void hardFail(String why) {
      throw new UnsupportedOperationException("hardFail");
    }
  }

  @com.modcron.node.NodeType(id = "kit-feed-in-default", name = "Feed In", category = "triggers")
  public static class OnHostWithTheDefault extends Feed.In {
    @Override
    MethodHandle hardFail() {
      return PollingTrigger.hardFailIn(StopsByDefault.class);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void start(TriggerHost<Config> host) throws Exception {
      super.start(
          (TriggerHost<Config>)
              Proxy.newProxyInstance(
                  HardFailTest.class.getClassLoader(),
                  new Class<?>[] {StopsByDefault.class},
                  (proxy, m, args) ->
                      m.getName().equals("hardFail")
                          ? InvocationHandler.invokeDefault(proxy, m, args)
                          : m.invoke(host, args)));
    }
  }

  static final List<String> HARD_FAILED = new CopyOnWriteArrayList<>();

  @com.modcron.node.NodeType(id = "kit-feed-in-newer", name = "Feed In", category = "triggers")
  public static class OnNewerServer extends Feed.In {
    @Override
    MethodHandle hardFail() {
      return PollingTrigger.hardFailIn(StopsForGood.class);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void start(TriggerHost<Config> host) throws Exception {
      InvocationHandler h =
          (proxy, m, args) -> {
            if (m.getName().equals("hardFail")) {
              HARD_FAILED.add((String) args[0]);
              return null;
            }
            return m.invoke(host, args);
          };
      super.start(
          (TriggerHost<Config>)
              Proxy.newProxyInstance(
                  HardFailTest.class.getClassLoader(),
                  new Class<?>[] {TriggerHost.class, StopsForGood.class},
                  h));
    }
  }

  static NodeHarness start(NodeHarness.Builder b) {
    long before = PollingTrigger.roundsEnded();
    NodeHarness h = b.start();
    PollingTriggerTest.await(
        () -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
    return h;
  }

  @Test
  void theMethodIsFoundByPresence() throws Throwable {
    MethodHandle found = PollingTrigger.hardFailIn(StopsForGood.class);
    assertThat(found.type())
        .isEqualTo(MethodType.methodType(void.class, StopsForGood.class, String.class));
    assertThat(PollingTrigger.hardFailIn(Runnable.class)).isNull();
  }

  @Test
  void whereTheServerHasItFiveRefusedSignInsCallItOnceAndNeverFail() {
    HARD_FAILED.clear();
    var b =
        NodeHarness.of(OnNewerServer.class)
            .config(java.util.Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok-1");
    try (NodeHarness h = start(b)) {
      feed.trouble = a -> StandIn.Reply.of(401, "{\"error\":\"who?\"}");
      int before = standIn.asked().size();
      PollingTriggerTest.tick(h);
      int perPoll = standIn.asked().size() - before;
      for (int i = 0; i < 30; i++) {
        PollingTriggerTest.tick(h);
      }
      assertThat(HARD_FAILED)
          .singleElement()
          .asString()
          .startsWith(
              "Sign the service in again first. Polling has stopped: Feed refused the sign-in 5"
                  + " times. More tries could lock the account. (");
      assertThat(standIn.asked()).hasSize(before + 5 * perPoll);
      assertThat(h.report().crashes()).isZero();
      // the server logs the words itself: the kit does not log them a second time
      assertThat(h.log()).noneMatch(l -> l.contains("Polling has stopped"));
      // the server raises its own alarm: the kit leaves the earlier one as it was
      assertThat(h.alarm().text()).doesNotContain("Polling has stopped");
    }
  }

  /** A hand-written test host or a wrapper: the kit's own stop, as where the method is absent. */
  @Test
  void aHostThatLeavesTheDefaultInPlaceGetsTheKitsOwnStop() {
    var b =
        NodeHarness.of(OnHostWithTheDefault.class)
            .config(java.util.Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok-1");
    try (NodeHarness h = start(b)) {
      feed.trouble = a -> StandIn.Reply.of(401, "{\"error\":\"who?\"}");
      int before = standIn.asked().size();
      PollingTriggerTest.tick(h);
      int perPoll = standIn.asked().size() - before;
      for (int i = 0; i < 30; i++) {
        PollingTriggerTest.tick(h);
      }
      assertThat(standIn.asked()).hasSize(before + 5 * perPoll);
      assertThat(h.report().crashes()).isZero();
      assertThat(h.alarm().text())
          .startsWith("Polling has stopped: Feed refused the sign-in 5 times.")
          .contains("Sign the service in again, then reset the node.");
      assertThat(h.log()).filteredOn(l -> l.startsWith("Polling has stopped")).hasSize(1);
    }
  }
}
