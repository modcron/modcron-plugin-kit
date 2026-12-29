// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.Context;
import com.modcron.node.NodeStatus;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.IntNode;

class PollingTriggerTest {
  static final Duration EVERY = Duration.ofSeconds(60);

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
    Feed.In.notSetUp = null;
    standIn.close();
    await(PollingTrigger::noRoundUnderWay); // no round of this test ends during the next
    // every trigger stopped closed its client: no hold on the shared one is left
    await(() -> {
      synchronized (KitHttp.SHARED) {
        return KitHttp.SHARED.isEmpty();
      }
    });
  }

  NodeHarness.Builder harness() {
    return NodeHarness.of(Feed.In.class)
        .config(Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
        .service("acc", new Feed.Account("me"))
        .accessToken("acc", "tok-1")
        .startingAt(Instant.parse("2026-12-06T08:00:00Z"));
  }

  /**
   * Starts it and waits for the poll at start to be over: made at once, on a thread of the
   * trigger's own.
   */
  NodeHarness start(NodeHarness.Builder b) {
    long before = PollingTrigger.roundsEnded();
    NodeHarness h = b.start();
    await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
    return h;
  }

  /** One tick: the clock moves one interval on, and the round it starts is over. */
  static void tick(NodeHarness h) {
    long before = PollingTrigger.roundsEnded();
    h.advance(EVERY);
    await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
  }

  static void await(BooleanSupplier done) {
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!done.getAsBoolean()) {
      if (System.nanoTime() > end) {
        throw new AssertionError("Not done within 10 s");
      }
      Thread.onSpinWait();
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    }
  }

  /** What the trigger sent, once the harness has collected all it emitted. */
  static List<String> sent(NodeHarness h) {
    h.awaitHandled(0); // a trigger handles none; this waits for its outputs to be collected
    return h.received("out").stream().map(m -> m.payload().path("id").asString()).toList();
  }

  @Test
  void itemsAreSentInOrderAcrossPagesAndThePlaceIsSavedAfterThem() {
    feed.items.addAll(List.of("a", "b", "c"));
    try (NodeHarness h = start(harness())) {
      assertThat(sent(h)).containsExactly("a", "b", "c");
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).asLong()).isEqualTo(3);
      feed.items.add("d");
      tick(h);
      assertThat(sent(h)).containsExactly("a", "b", "c", "d");
      assertThat(standIn.asked().getFirst().header("Authorization")).isEqualTo("Bearer tok-1");
    }
  }

  @Test
  void anItemLeavesWithItsAttachmentMadeFromTheAnswersWorkingMemory() {
    feed.items.addAll(List.of("a", "b", "c"));
    NodeHarness.Builder b =
        NodeHarness.of(Feed.Files.class)
            .config(Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok-1");
    try (NodeHarness h = start(b)) {
      assertThat(sent(h)).containsExactly("a", "b", "c");
      for (var m : h.received("out")) {
        String id = m.payload().path("id").asString();
        var file = m.attachments().get(id + ".txt");
        assertThat(file).as(id).isNotNull();
        assertThat(file.contentType()).isEqualTo("text/plain");
        assertThat(new String(file.copyBytes(), java.nio.charset.StandardCharsets.UTF_8))
            .isEqualTo("the file of " + id);
      }
    }
  }

  @Test
  void aRestartGoesOnFromTheSavedPlaceWithNothingTwice() {
    feed.items.addAll(List.of("a", "b"));
    try (NodeHarness h = start(harness())) {
      feed.items.add("c");
      long before = PollingTrigger.roundsEnded();
      h.restart();
      await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
      assertThat(sent(h)).containsExactly("a", "b", "c");
    }
  }

  @Test
  void anOutageRaisesTheAlarmNeverFailsAndClearsWhenItIsOver() {
    try (NodeHarness h = start(harness())) {
      feed.items.add("a");
      feed.trouble = a -> Reply.of(503, "down");
      for (int i = 0; i < 8; i++) {
        tick(h);
      }
      assertThat(h.alarm()).isNotNull();
      assertThat(h.alarm().text()).startsWith("Has not reached Feed since 08:01 UTC");
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.report().crashes()).isZero();
      assertThat(sent(h)).isEmpty();
      feed.trouble = null;
      for (int i = 0; i < 16 && sent(h).isEmpty(); i++) {
        tick(h); // past the back-off
      }
      assertThat(sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
      assertThat(h.log()).anyMatch(l -> l.startsWith("Reached Feed again after"));
    }
  }

  @Test
  void aRefusedSignInRaisesTheAlarmAtOnceAndFailsAfterFiveInARow() {
    try (NodeHarness h = start(harness())) {
      feed.trouble = a -> Reply.of(403, "{\"error\":\"no rights\"}");
      tick(h);
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in");
      assertThat(h.report().crashes()).isZero();
      for (int i = 0; i < 4; i++) {
        tick(h);
      }
      await(() -> h.report().crashes() == 1);
      assertThat(h.log()).anyMatch(l -> l.contains("refused the sign-in 5 polls in a row"));
    }
  }

  @Test
  void aServiceNotSetUpYetSaysSoInTheNodesStatusWithNoAlarmNeverFailsAndClearsAtTheFirstGoodPoll() {
    String words = "Feed is not set up yet: the account 'My feed' needs its key.";
    Feed.In.notSetUp = words;
    try (NodeHarness h = start(harness())) {
      feed.items.add("a");
      for (int i = 0; i < 12; i++) {
        tick(h); // far past the five a failure would be given
      }
      assertThat(h.report().statusText()).isEqualTo(words);
      assertThat(h.alarm()).isNull();
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.report().crashes()).isZero();
      assertThat(h.log()).noneMatch(l -> l.contains("in a row") || l.contains("Exception"));
      Feed.In.notSetUp = null;
      for (int i = 0; i < 16 && sent(h).isEmpty(); i++) {
        tick(h); // past the back-off
      }
      assertThat(sent(h)).containsExactly("a");
      assertThat(h.report().statusText()).isNull();
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void whenNotSetUpTurnsIntoAnotherTroubleTheStatusIsClearedAndTheAlarmSaysTheNewOne() {
    Feed.In.notSetUp = "Feed is not set up yet: the account 'My feed' needs its key.";
    try (NodeHarness h = start(harness())) {
      assertThat(h.report().statusText()).isNotNull();
      Feed.In.notSetUp = null;
      feed.trouble = a -> Reply.of(503, "down");
      for (int i = 0; i < 4 && h.alarm() == null; i++) {
        tick(h);
      }
      assertThat(h.alarm().text()).startsWith("Has not reached Feed since");
      assertThat(h.report().statusText()).isNull();
    }
  }

  @Test
  void theServersNeedsSigningInIsARefusedSignIn() {
    try (NodeHarness h = start(harness())) {
      h.accessTokenNeedsSigningIn("acc");
      tick(h);
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in");
    }
  }

  @Test
  void theSameErrorAtTheSamePlaceFailsTheTriggerAfterFive() {
    try (NodeHarness h = start(harness())) {
      feed.trouble = a -> Reply.of(400, "bad cursor");
      for (int i = 0; i < 12 && h.report().crashes() == 0; i++) {
        tick(h);
        // At each poll: the engine's alarm at the crash would hide one the plugin raised before.
        assertThat(CrashAlarm.raisedByPlugin(h)).isNull();
      }
      assertThat(h.report().crashes()).isEqualTo(1);
      assertThat(h.log()).anyMatch(l -> l.contains("5 times in a row at the saved place 0"));
      assertThat(CrashAlarm.raisedByPlugin(h)).isNull();
    }
  }

  @Test
  void anOlderVersionsPlaceIsTakenOver() {
    feed.items.addAll(List.of("a", "b", "c"));
    Upgraded.seed = IntNode.valueOf(2); // an earlier version had sent a and b
    try (NodeHarness h =
        start(
            NodeHarness.of(Upgraded.class)
                .config(Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
                .service("acc", new Feed.Account("me"))
                .accessToken("acc", "tok-1"))) {
      assertThat(sent(h)).containsExactly("c");
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).asLong()).isEqualTo(3);
      assertThat(h.log())
          .anyMatch(l -> l.startsWith("Took over the place an earlier version saved"));
    } finally {
      Upgraded.seed = null;
    }
  }

  @Test
  void aDisableEndsAWaitBetweenTheTriesOfACallAtOnce() {
    Feed.In.realWaits = true;
    feed.trouble = a -> Reply.of(503, "down", "Retry-After", "30");
    long before = PollingTrigger.roundsEnded();
    try (NodeHarness h =
        NodeHarness.of(HeldFlowStopTest.HeldIn.class)
            .config(Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok-1")
            .startingAt(Instant.parse("2026-12-06T08:00:00Z"))
            .start()) {
      await(() -> standIn.asked().size() >= 1); // the first try; now it waits 30 s
      long t0 = System.nanoTime();
      h.disable();
      await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
      assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(5));
      int asked = standIn.asked().size();
      h.advance(EVERY.multipliedBy(3));
      assertThat(standIn.asked()).hasSize(asked);
      assertThat(h.report().crashes()).isZero();
    } finally {
      Feed.In.realWaits = false;
    }
  }

  @Test
  void thePollAtStartIsAtOnceOnAThreadOfItsOwnAndTheFirstTickIsOneIntervalOn() {
    feed.items.add("a");
    try (NodeHarness h = harness().start()) {
      await(() -> standIn.asked().size() >= 1 && PollingTrigger.noRoundUnderWay());
      assertThat(sent(h)).containsExactly("a");
      int asked = standIn.asked().size();
      h.advance(Duration.ZERO);
      h.advance(EVERY.minusSeconds(1));
      assertThat(standIn.asked()).as("no tick before one interval").hasSize(asked);
      tick(h);
      assertThat(standIn.asked()).as("the first tick, one interval on").hasSizeGreaterThan(asked);
    }
  }

  @Test
  void afterAnEnableThePollIsAtOnceThenOneIntervalOnAndNothingIsLostOrSentTwice() {
    feed.items.add("a");
    try (NodeHarness h = start(harness())) {
      assertThat(sent(h)).containsExactly("a");
      h.disable();
      feed.items.add("b");
      int before = standIn.asked().size();
      h.enable();
      await(() -> standIn.asked().size() > before && PollingTrigger.noRoundUnderWay());
      assertThat(sent(h)).as("polled at once after the enable").containsExactly("a", "b");
      int asked = standIn.asked().size();
      h.advance(EVERY.minusSeconds(1));
      assertThat(standIn.asked()).as("no tick before one interval").hasSize(asked);
      feed.items.add("c");
      tick(h);
      assertThat(standIn.asked()).hasSizeGreaterThan(asked);
      assertThat(sent(h)).containsExactly("a", "b", "c");
    }
  }

  @Test
  void theSavedStateOfTheLastReleasedVersionIsTakenUpAtStartWithNothingLostOrTwice() {
    feed.items.addAll(List.of("a", "b", "c"));
    // As the released kit leaves it after a disable part-way through a page: a saved and its place
    // saved; b sent from that place, the place after it not saved yet.
    tools.jackson.databind.node.ObjectNode sent =
        tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    sent.put("place", 1);
    sent.putArray("keys").add("b");
    Seeded.seed = Map.of(PollingTrigger.PLACE_KEY, IntNode.valueOf(1), PollingTrigger.SENT_KEY, sent);
    long before = PollingTrigger.roundsEnded();
    try (NodeHarness h =
        NodeHarness.of(Seeded.class)
            .config(Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok-1")
            .start()) {
      // The state is there before the start, as a server start on the new version finds it: the
      // start takes it up and polls at once. Seeded later, the poll at once ran without it and sent
      // a key again.
      await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
      assertThat(sent(h)).containsExactly("c");
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).asLong()).isEqualTo(3);
      feed.items.add("d");
      tick(h);
      assertThat(sent(h)).containsExactly("c", "d");
    } finally {
      Seeded.seed = null;
    }
  }

  @Test
  void aTriggerByHandPollsNowAndRefusesAPayload() throws Exception {
    try (NodeHarness h = start(harness())) {
      feed.items.add("a");
      assertThat(h.trigger()).hasSize(1);
      assertThatThrownBy(() -> h.trigger("{\"x\":1}")).hasMessageContaining("takes no payload");
    }
  }

  @Test
  void aFullContextKeepsThePlaceRaisesTheAlarmAndSendsNothingTwice() {
    feed.items.addAll(List.of("a", "b"));
    try (NodeHarness h = start(harness().contextBytes(1))) {
      assertThat(sent(h)).containsExactly("a", "b");
      assertThat(h.alarm().text()).startsWith("Context is full: the trigger's place");
      assertThat(h.context(Context.Level.NODE)).doesNotContainKey(PollingTrigger.PLACE_KEY);
      feed.items.add("c");
      tick(h);
      tick(h);
      assertThat(sent(h)).containsExactly("a", "b", "c");
      assertThat(h.report().crashes()).isZero();
    }
  }

  /**
   * The feed trigger that puts node context as an earlier version left it, before it takes up what
   * it remembers: the seeding must come first, or the poll at once starts without it.
   */
  @com.modcron.node.NodeType(id = "kit-feed-in-seeded", name = "Feed In", category = "triggers")
  public static class Seeded extends Feed.In {
    static volatile Map<String, tools.jackson.databind.JsonNode> seed;

    @Override
    public void start(com.modcron.node.TriggerHost<Config> host) throws Exception {
      Map<String, tools.jackson.databind.JsonNode> s = seed;
      if (s != null) {
        seed = null; // once
        Context ctx = host.context(Context.Level.NODE);
        s.forEach(ctx::set);
      }
      super.start(host);
    }
  }

  /** The feed trigger, after an earlier version that kept its place under {@code old.last}. */
  @com.modcron.node.NodeType(id = "kit-feed-in-upgraded", name = "Feed In", category = "triggers")
  public static class Upgraded extends Feed.In {
    static volatile tools.jackson.databind.JsonNode seed;

    @Override
    protected void started(com.modcron.node.TriggerHost<Config> host) {
      Context ctx = host.context(Context.Level.NODE);
      if (seed != null && ctx.get(PollingTrigger.PLACE_KEY) == null) {
        ctx.set("old.last", seed);
      }
      super.started(host);
    }
  }
}
