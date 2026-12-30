// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.Context;
import com.modcron.node.NodeStatus;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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

  /**
   * At 60 s the tries with refused credentials come at the ticks 1, 2, 9, 16 and 23: after one
   * interval, then every 410 s, each at the first tick from then on.
   */
  static final int FOUR_REFUSED = 16;

  /** From the fourth try to the fifth. */
  static final int TO_THE_FIFTH = 7;

  static void ticks(NodeHarness h, int n) {
    for (int i = 0; i < n; i++) {
      tick(h);
    }
  }

  /** A hard failed node has no ticks left, so there is no round to wait for: only the clock. */
  static void tickAfterGivingUp(NodeHarness h) {
    if (!HARD_FAILS) {
      tick(h);
      return;
    }
    h.advance(EVERY);
    await(PollingTrigger::noRoundUnderWay);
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

  /** Whether this run's server has the stop for good: then a give-up hard fails the node. */
  static final boolean HARD_FAILS = PollingTrigger.hardFailIn(TriggerHost.class) != null;

  /** It gave up on a refused sign-in: hard failed where the server can, else its own stop. */
  static void assertGaveUp(NodeHarness h) {
    assertThat(h.report().status())
        .isEqualTo(HARD_FAILS ? NodeStatus.HARD_FAILED : NodeStatus.ENABLED);
    assertThat(h.report().crashes()).isZero();
    assertThat(h.alarm().text())
        .contains(
            HARD_FAILS
                ? "Sign the service in again first. Polling has stopped: Feed refused"
                : "Polling has stopped: Feed refused the sign-in 5 times.");
  }

  /** The kit's own stop on every server, as where the method is absent. */
  @com.modcron.node.NodeType(id = "kit-feed-in-own-stop", name = "Feed In", category = "triggers")
  public static class OwnStop extends Feed.In {
    @Override
    java.lang.invoke.MethodHandle hardFail() {
      return null;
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
      assertThat(h.alarm().text()).startsWith("No usable answer from Feed since 08:01 UTC");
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

  /** Every call is one sign-in here: how many the service saw is what could lock an account. */
  @Test
  void aRefusedSignInRaisesTheAlarmAtOnceAndIsNotTriedAgainAfterFive() {
    try (NodeHarness h = start(harness())) {
      feed.items.add("a");
      feed.trouble = a -> Reply.of(401, "{\"error\":\"who?\"}");
      int before = standIn.asked().size();
      tick(h);
      assertThat(h.alarm().text())
          .startsWith("Feed refused the sign-in: the service may need signing in again (")
          .doesNotContain("Polling has stopped");
      int perPoll = standIn.asked().size() - before;
      for (int i = 0; i < 22; i++) {
        tick(h);
      }
      for (int i = 0; i < 36; i++) {
        tickAfterGivingUp(h); // far past every restart the engine would make after a crash
      }
      assertThat(standIn.asked()).hasSize(before + 5 * perPoll);
      assertGaveUp(h);
      feed.trouble = null;
      tickAfterGivingUp(h);
      assertThat(sent(h)).as("given up: a person starts it again").isEmpty();
      long rounds = PollingTrigger.roundsEnded();
      h.restart();
      await(() -> PollingTrigger.roundsEnded() > rounds && PollingTrigger.noRoundUnderWay());
      assertThat(sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
    }
  }

  /** On a server that also drops connections, a wrong password would else be tried for ever. */
  @ParameterizedTest
  @ValueSource(strings = {"503", "dropped"})
  void anOutageBetweenRefusedSignInsDoesNotStartTheCountAgain(String outage) {
    try (NodeHarness h = start(harness())) {
      feed.trouble = a -> Reply.of(401, "who?");
      tick(h);
      feed.trouble = a -> outage.equals("dropped") ? Reply.dropped() : Reply.of(503, "down");
      tick(h);
      feed.trouble = a -> Reply.of(401, "who?");
      for (int i = 0; i < 21; i++) {
        tick(h);
      }
      assertThat(h.alarm().text())
          .startsWith("Feed refused the sign-in: the service may need signing in again (");
      tick(h);
      assertGaveUp(h);
    }
  }

  /** Both show that the sign-in was taken. */
  @ParameterizedTest
  @ValueSource(ints = {200, 404})
  void aPollThatWorksOrARefusalOfWhatIsAskedStartsTheCountAgain(int between) {
    try (NodeHarness h = start(harness())) {
      feed.trouble = a -> Reply.of(401, "who?");
      ticks(h, FOUR_REFUSED);
      feed.trouble = between == 200 ? null : a -> Reply.of(between, "no");
      ticks(h, TO_THE_FIFTH);
      feed.trouble = a -> Reply.of(401, "who?");
      for (int i = 0; i < FOUR_REFUSED + TO_THE_FIFTH - 1; i++) {
        tick(h);
      }
      assertThat(h.alarm().text())
          .startsWith("Feed refused the sign-in: the service may need signing in again (");
      tick(h);
      assertGaveUp(h);
    }
  }

  @Test
  void aServiceNotSetUpInBetweenStartsTheCountAgainAsItsSettingsHaveChanged() {
    try (NodeHarness h = start(harness())) {
      feed.trouble = a -> Reply.of(401, "who?");
      ticks(h, FOUR_REFUSED);
      Feed.In.notSetUp = "Feed is not set up yet: the account 'My feed' needs its key.";
      ticks(h, TO_THE_FIFTH);
      Feed.In.notSetUp = null;
      for (int i = 0; i < FOUR_REFUSED + TO_THE_FIFTH - 1; i++) {
        tick(h);
      }
      assertThat(h.alarm().text())
          .startsWith("Feed refused the sign-in: the service may need signing in again (");
      tick(h);
      assertGaveUp(h);
    }
  }

  /** For plugins that sort a failure themselves, also with the deprecated name. */
  @ParameterizedTest(name = "after {0} in between the count starts again: {1}")
  @CsvSource({"STUCK, true", "OPERATOR_MUST_CHANGE, true", "BUSY, false", "OUTAGE, false"})
  void whatAPluginTakesAFailureForDecidesWhetherTheCountStartsAgain(
      PollingTrigger.Trouble inBetween, boolean again) {
    Sorting.teapot = inBetween;
    try (NodeHarness h =
        start(
            NodeHarness.of(Sorting.class)
                .config(Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
                .service("acc", new Feed.Account("me"))
                .accessToken("acc", "tok-1"))) {
      feed.trouble = a -> Reply.of(401, "who?");
      ticks(h, FOUR_REFUSED);
      feed.trouble = a -> Reply.of(418, "teapot");
      ticks(h, TO_THE_FIFTH);
      feed.trouble = a -> Reply.of(401, "who?");
      tick(h);
      if (again) {
        assertThat(h.alarm().text())
            .startsWith("Feed refused the sign-in: the service may need signing in again (");
      } else {
        assertGaveUp(h);
      }
    }
  }

  @Test
  void aPollByHandThatWorksStartsATriggerThatGaveUpAgain() throws Exception {
    // a hard failed node takes no poll by hand: this is the way back from the kit's own stop
    try (NodeHarness h =
        start(
            NodeHarness.of(OwnStop.class)
                .config(Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
                .service("acc", new Feed.Account("me"))
                .accessToken("acc", "tok-1"))) {
      feed.trouble = a -> Reply.of(401, "who?");
      ticks(h, FOUR_REFUSED + TO_THE_FIFTH);
      assertThat(h.alarm().text()).contains("Polling has stopped");
      feed.trouble = null;
      h.trigger();
      assertThat(h.alarm()).isNull();
      feed.items.add("a");
      tick(h);
      assertThat(sent(h)).containsExactly("a");
    }
  }

  /** What each answer of a service is taken for. */
  @ParameterizedTest(name = "{0} is {1}")
  @CsvSource({
    "400, OPERATOR_MUST_CHANGE",
    "401, SIGN_IN",
    "403, OPERATOR_MUST_CHANGE",
    "404, OPERATOR_MUST_CHANGE",
    "408, OUTAGE",
    "409, OUTAGE",
    "410, OPERATOR_MUST_CHANGE",
    "422, OPERATOR_MUST_CHANGE",
    "423, OUTAGE",
    "425, OUTAGE",
    "429, OUTAGE",
    "500, OUTAGE",
    "503, OUTAGE",
    "web page, OUTAGE",
    "cut short, OUTAGE",
    "redirect, OUTAGE",
    "dropped, UNREACHABLE",
  })
  void anAnswerIsSortedByWhoCanEndTheTrouble(String answer, PollingTrigger.Trouble expected) {
    Feed.In.sorted = null;
    try (NodeHarness h = start(harness())) {
      feed.trouble =
          a ->
              switch (answer) {
                case "web page" -> Reply.of(200, "<html>", "Content-Type", "text/html");
                case "cut short" -> Reply.of(200, "{\"items\":[", "Content-Type", "application/json");
                case "redirect" -> Reply.of(302, "<html>", "Content-Type", "text/html");
                case "dropped" -> Reply.dropped();
                default -> Reply.of(Integer.parseInt(answer), "no");
              };
      tick(h);
      assertThat(Feed.In.sorted).isEqualTo(expected);
    }
  }

  @Test
  void anUnknownErrorIsAnOutageAndABadCertificateMeansTheServiceCannotBeReached() {
    Feed.In t = new Feed.In();
    assertThat(t.trouble(new IllegalStateException("odd"))).isEqualTo(PollingTrigger.Trouble.OUTAGE);
    assertThat(t.trouble(failed(CallFailed.Kind.CERTIFICATE)))
        .isEqualTo(PollingTrigger.Trouble.UNREACHABLE);
    assertThat(t.trouble(failed(CallFailed.Kind.TOO_LARGE)))
        .isEqualTo(PollingTrigger.Trouble.OPERATOR_MUST_CHANGE);
    assertThat(t.trouble(failed(CallFailed.Kind.NOT_ON_SERVICE)))
        .isEqualTo(PollingTrigger.Trouble.OPERATOR_MUST_CHANGE);
  }

  private static CallFailed failed(CallFailed.Kind kind) {
    return new CallFailed(kind, "words", 0, null, false, "", null);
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
      assertThat(h.alarm().text()).startsWith("No usable answer from Feed since");
      assertThat(h.report().statusText()).isNull();
    }
  }

  /**
   * The server holds no sign-in for the service, so no call is made. It was counted as a refused
   * sign-in once: the trigger stopped after five polls, and signing in did not start it again.
   */
  @Test
  void aServiceNotSignedInIsNotCalledCountsNothingAndGoesOnAfterTheSignIn() {
    try (NodeHarness h = start(harness())) {
      h.accessTokenNeedsSigningIn("acc");
      feed.items.add("a");
      int asked = standIn.asked().size();
      String text =
          "Feed is not signed in: open the service 'acc' in Settings › Services and press Sign in."
              + " The trigger goes on by itself after that.";
      for (int i = 0; i < 2 * PollingTrigger.GIVE_UP_AFTER; i++) {
        tick(h);
        assertThat(h.alarm()).isNotNull();
        assertThat(h.alarm().text()).isEqualTo(text);
      }
      assertThat(standIn.asked()).as("no call").hasSize(asked);
      assertThat(h.logLines())
          .filteredOn(l -> l.level() == com.modcron.engine.LogLevel.WARN && l.text().equals(text))
          .as("said once in the log, not at every poll")
          .hasSize(1);
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.report().crashes()).isZero();
      h.accessToken("acc", "tok-2");
      tick(h);
      assertThat(sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
    }
  }

  /** Said once for each time without a sign-in: after a working poll, or other trouble, again. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void eachTimeWithoutASignInIsSaidInTheLog(boolean worksInBetween) {
    try (NodeHarness h = start(harness())) {
      for (int time = 1; time <= 2; time++) {
        h.accessTokenNeedsSigningIn("acc");
        tick(h);
        tick(h);
        assertThat(h.logLines())
            .filteredOn(
                l ->
                    l.level() == com.modcron.engine.LogLevel.WARN
                        && l.text().startsWith("Feed is not signed in"))
            .hasSize(time);
        h.accessToken("acc", "tok-2");
        feed.trouble = worksInBetween ? null : a -> Reply.of(404, "no such feed");
        tick(h);
      }
    }
  }

  /** The service was away, then not signed in: when it works, that is no return from the outage. */
  @Test
  void anOutageIsOverOnceTheServiceIsNotSignedIn() {
    try (NodeHarness h = start(harness())) {
      feed.trouble = a -> Reply.of(503, "down");
      tick(h);
      assertThat(h.alarm().text()).startsWith("No usable answer from Feed since");
      h.accessTokenNeedsSigningIn("acc");
      tick(h);
      assertThat(h.alarm().text()).startsWith("Feed is not signed in");
      feed.trouble = null;
      h.accessToken("acc", "tok-2");
      tick(h);
      assertThat(h.alarm()).isNull();
      assertThat(h.log()).noneMatch(l -> l.startsWith("Reached Feed again after"));
    }
  }

  @Test
  void refusedSignInsCountOnAcrossATimeWithoutASignIn() {
    try (NodeHarness h = start(harness())) {
      feed.trouble = a -> Reply.of(401, "who?");
      ticks(h, FOUR_REFUSED);
      h.accessTokenNeedsSigningIn("acc");
      ticks(h, TO_THE_FIFTH);
      assertThat(h.alarm().text()).startsWith("Feed is not signed in");
      h.accessToken("acc", "tok-2");
      tickAfterGivingUp(h); // the fifth refusal
      assertGaveUp(h);
    }
  }

  @Test
  void whatAnOperatorMustChangeRaisesTheAlarmAtOnceIsTriedForEverAndHealsByItself() {
    try (NodeHarness h = start(harness())) {
      feed.items.add("a");
      feed.trouble = a -> Reply.of(404, "no such feed");
      tick(h);
      assertThat(h.alarm().text())
          .startsWith("Polling Feed needs a change by an operator. Still trying; it goes on by itself"
                  + " after that. (")
          .contains("no such feed");
      for (int i = 0; i < 30; i++) {
        tick(h);
        assertThat(h.alarm()).isNotNull();
      }
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.report().crashes()).isZero();
      feed.trouble = null;
      for (int i = 0; i <= PollingTrigger.MAX_STUCK_WAIT.dividedBy(EVERY); i++) {
        tick(h);
      }
      assertThat(sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
    }
  }

  /** Words of a plugin's own often start with the server's address, whose colon ends nothing. */
  @Test
  void aCauseIsTheSameWhateverItsNumbersAndAnotherWhenItsWordsDiffer() {
    String server = "The server files.example.com:993 (try ";
    String refused = PollingTrigger.errorKey(new IllegalStateException(server + "1a): refused"));
    assertThat(PollingTrigger.errorKey(new IllegalStateException(server + "2b): refused")))
        .isEqualTo(refused);
    assertThat(PollingTrigger.errorKey(new IllegalStateException(server + "1a): no answer in time")))
        .isNotEqualTo(refused);
  }

  @Test
  void theAlarmNamesTheCauseItHasNow() {
    try (NodeHarness h = start(harness())) {
      feed.trouble = a -> Reply.dropped();
      tick(h);
      assertThat(h.alarm().text()).startsWith("Has not reached Feed since 08:01 UTC (");
      feed.trouble = a -> Reply.of(503, "warming up");
      for (int i = 0; i < 3; i++) {
        tick(h);
      }
      assertThat(h.alarm().text())
          .startsWith("No usable answer from Feed since 08:01 UTC (")
          .contains("warming up");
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
      assertThat(h.alarm().text()).startsWith("Free room in the context or raise modcron.context.memory: the place");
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

  /** The feed trigger with a sorting of its own: a 418 is what the test says. */
  @com.modcron.node.NodeType(id = "kit-feed-in-sorting", name = "Feed In", category = "triggers")
  public static class Sorting extends Feed.In {
    static volatile Trouble teapot;

    @Override
    protected Trouble trouble(Throwable e) {
      return e instanceof CallFailed f && f.status() == 418 ? teapot : super.trouble(e);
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
