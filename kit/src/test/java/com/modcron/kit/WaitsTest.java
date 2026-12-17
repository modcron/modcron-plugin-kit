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
 * The trigger's waits in an outage, in numbers, on the harness's clock (which moves only when the
 * test moves it): they grow 2, 4, 8 … s up to {@link PollingTrigger#MAX_OUTAGE_WAIT}, and are never
 * shorter than what the service asked for in {@code Retry-After}, nor longer than that maximum.
 * With no jitter and a tick every second, the gaps between polls are the waits exactly.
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
            // The poll at start is a tick, after start() has returned and set h; the clock moves
            // only when the test moves it.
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
    long before = PollingTrigger.roundsEnded();
    h =
        NodeHarness.of(Even.class)
            .config(Map.of("base", standIn.base(), "pollSeconds", 1, "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok")
            .startingAt(START)
            .start();
    h.advance(Duration.ZERO); // the poll at start: a tick due at once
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
  void outageWaitsDoubleFrom2SecondsUpTo15Minutes() {
    feed.trouble = a -> Reply.of(503, "down");
    start();
    assertThat(gapsUntil(12))
        .containsExactly(2L, 4L, 8L, 16L, 32L, 64L, 128L, 256L, 512L, 900L, 900L);
    assertThat(h.log())
        .anyMatch(l -> l.contains("(try 1, next in about 2 s)"))
        .anyMatch(l -> l.contains("(try 7, next in about 2 min)"))
        .anyMatch(l -> l.contains("(try 10, next in about 15 min)"));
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
