// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The trigger's waits in trouble, in numbers, on the harness's clock (which moves only when the
 * test moves it). With no jitter and a tick every second, the gaps between polls are the waits
 * exactly: they grow 2, 4, 8 … s to the kind's maximum less the room kept for the jitter.
 */
class WaitsTest {
  static final Instant START = Instant.parse("2026-12-08T08:00:00Z");

  StandIn standIn;
  Feed.Service feed;
  volatile NodeHarness h;

  /** Times on the harness's clock at which the service was asked (one or more per poll). */
  final List<Instant> asked = new CopyOnWriteArrayList<>();

  /** Feed In with no jitter, polling every second. */
  @NodeType(id = "kit-feed-even", name = "Feed In (no jitter)", category = "triggers")
  public static class Even extends Feed.In {
    @Override
    protected double jitter() {
      return 1.0;
    }
  }

  @BeforeEach
  void up() throws Exception {
    standIn = new StandIn();
    feed = new Feed.Service();
    standIn.handler(
        a -> {
          if (a.path().equals("/updates")) {
            // The poll at start can come before start() has returned and set h: the clock is
            // still at START then, as it moves only when the test moves it.
            NodeHarness harness = h;
            asked.add(harness == null ? START : harness.now());
          }
          return feed.answer(a);
        });
  }

  @AfterEach
  void down() {
    if (h != null) {
      h.close();
    }
    standIn.close();
    PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
  }

  void start() {
    start(1);
  }

  void start(int pollSeconds) {
    long before = PollingTrigger.roundsEnded();
    h =
        NodeHarness.of(Even.class)
            .config(Map.of("base", standIn.base(), "pollSeconds", pollSeconds, "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok")
            .startingAt(START)
            .start();
    PollingTriggerTest.await(
        () -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
  }

  /** Moves the clock a second at a time until the service has been polled {@code polls} times. */
  List<Long> gapsUntil(int polls) {
    for (int s = 0; s < 4 * 3600 && polls(asked).size() < polls; s++) {
      long before = PollingTrigger.roundsEnded();
      h.advance(Duration.ofSeconds(1));
      PollingTriggerTest.await(
          () -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
    }
    List<Instant> p = polls(asked);
    List<Long> gaps = new ArrayList<>();
    for (int i = 1; i < p.size(); i++) {
      gaps.add(Duration.between(p.get(i - 1), p.get(i)).toSeconds());
    }
    return gaps;
  }

  /** The polls: the distinct clock times the service was asked at (the clock stands in a poll). */
  static List<Instant> polls(List<Instant> asked) {
    return asked.stream().distinct().toList();
  }

  @Test
  void waitsOnAServiceThatAnswersNotNowGrowToMaxOutageWait() {
    feed.trouble = a -> Reply.of(503, "down");
    start();
    assertThat(gapsUntil(12))
        .containsExactly(2L, 4L, 8L, 16L, 32L, 64L, 128L, 256L, 512L, 750L, 750L);
    assertThat(h.log())
        .anyMatch(l -> l.contains("(try 1, next in about 2 seconds)"))
        .anyMatch(l -> l.contains("(try 7, next in about 2 minutes)"));
  }

  @Test
  void waitsOnAServiceThatCannotBeReachedGrowToMaxUnreachableWait() {
    feed.trouble = a -> Reply.dropped();
    start();
    assertThat(gapsUntil(9)).containsExactly(2L, 4L, 8L, 16L, 32L, 50L, 50L, 50L);
  }

  @Test
  void anIntervalLongerThanTheMaximumIsKept() {
    feed.trouble = a -> Reply.dropped();
    start(120);
    for (int i = 0; i < 12; i++) {
      long before = PollingTrigger.roundsEnded();
      h.advance(Duration.ofMinutes(2));
      PollingTriggerTest.await(
          () -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
    }
    List<Instant> p = polls(asked);
    assertThat(p).hasSize(13);
    assertThat(Duration.between(p.getFirst(), p.getLast())).isEqualTo(Duration.ofMinutes(24));
  }

  /** A tick a little before the end of a wait polls; waiting for the next would nearly double it. */
  @Test
  void aWaitEndsAtTheTickNearestToIt() {
    feed.trouble = a -> Reply.of(503, "down");
    start(60);
    for (int i = 0; i < 8; i++) {
      PollingTriggerTest.tick(h);
    }
    List<Instant> p = polls(asked);
    // the waits: 2, 4, 8, 16 and 32 s, then 64 s (the tick at 60) and 128 s (the tick at 120)
    assertThat(p).hasSize(8);
    assertThat(Duration.between(p.get(5), p.get(6))).isEqualTo(Duration.ofSeconds(60));
    assertThat(Duration.between(p.get(6), p.get(7))).isEqualTo(Duration.ofSeconds(120));
  }

  @Test
  void waitsForAnOperatorGrowToMaxStuckWait() {
    feed.trouble = a -> Reply.of(404, "gone");
    start();
    assertThat(gapsUntil(11)).containsExactly(2L, 4L, 8L, 16L, 32L, 64L, 128L, 250L, 250L, 250L);
  }

  @Test
  void theFirstNotNowAfterALongTimeAwayIsTriedAgainSoon() {
    feed.trouble = a -> Reply.dropped();
    start();
    gapsUntil(12);
    feed.trouble = a -> Reply.of(503, "warming up");
    List<Long> gaps = gapsUntil(15);
    // the wait after the last drop, then the 503's own: 2, 4
    assertThat(gaps.subList(11, 14)).containsExactly(50L, 2L, 4L);
  }

  @Test
  void theJitterNeverTakesAWaitPastItsMaximum() {
    Most t = new Most();
    for (Duration max :
        List.of(
            PollingTrigger.MAX_UNREACHABLE_WAIT,
            PollingTrigger.MAX_OUTAGE_WAIT,
            PollingTrigger.MAX_STUCK_WAIT)) {
      assertThat(t.backoff(30, max)).isEqualTo(max);
    }
  }

  /** Feed In with the largest jitter. */
  public static class Most extends Feed.In {
    @Override
    protected double jitter() {
      return 1.2;
    }
  }

  @Test
  void retryAfterIsTheFloorOfTheWaitUntilTheGrowthPassesIt() {
    feed.trouble = a -> Reply.of(503, "down", "Retry-After", "30");
    start();
    // 2, 4, 8, 16 are shorter than the 30 s asked for: 30; then 32, 64 as before
    assertThat(gapsUntil(7)).containsExactly(30L, 30L, 30L, 30L, 32L, 64L);
  }

  @Test
  void retryAfterLongerThanTheMaximumWaitsTheMaximum() {
    feed.trouble = a -> Reply.of(503, "down", "Retry-After", "3600");
    start();
    assertThat(gapsUntil(3)).containsExactly(900L, 900L);
  }
}
