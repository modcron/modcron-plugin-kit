// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Long-poll mode: while all is well the trigger polls again as soon as a poll returns, never
 * faster than once a second when the service answers "nothing" at once; trouble goes back to the
 * ticks and their waits; a stop ends a poll the service holds open at once. The harness's clock
 * stands still in these tests unless a test moves it, so every poll in real time is the loop's.
 */
class LongPollTest {
  static final Duration EVERY = Duration.ofSeconds(10);

  StandIn standIn;
  Feed.Service feed;
  final AtomicInteger polls = new AtomicInteger();

  /** Feed In in long-poll mode. */
  @NodeType(id = "kit-feed-long", name = "Feed In (long polls)", category = "triggers")
  public static class LongIn extends Feed.In {
    @Override
    protected boolean longPolls(Config c) {
      return true;
    }
  }

  @BeforeEach
  void up() throws Exception {
    standIn = new StandIn();
    feed = new Feed.Service();
    standIn.handler(
        a -> {
          if (a.path().equals("/updates")) {
            polls.incrementAndGet();
          }
          return feed.answer(a);
        });
  }

  @AfterEach
  void down() {
    standIn.close();
    await(PollingTrigger::noRoundUnderWay, Duration.ofSeconds(10));
  }

  NodeHarness start() {
    return NodeHarness.of(LongIn.class)
        .config(Map.of("base", standIn.base(), "pollSeconds", EVERY.toSeconds(), "account", "acc"))
        .service("acc", new Feed.Account("me"))
        .accessToken("acc", "tok")
        .start();
  }

  static void await(BooleanSupplier done, Duration within) {
    long end = System.nanoTime() + within.toNanos();
    while (!done.getAsBoolean()) {
      if (System.nanoTime() > end) {
        throw new AssertionError("Not done within " + within);
      }
      sleep(5);
    }
  }

  static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void whileAllIsWellNewItemsArriveWithoutATick() {
    try (NodeHarness h = start()) {
      feed.items.add("a");
      await(() -> h.received("out").size() == 1, Duration.ofSeconds(5));
      feed.items.add("b");
      feed.items.add("c");
      await(() -> h.received("out").size() == 3, Duration.ofSeconds(5));
      assertThat(h.received("out")).extracting(m -> m.payload().path("id").asString())
          .containsExactly("a", "b", "c");
    }
  }

  @Test
  void aServiceThatAnswersNothingAtOnceIsAskedAtMostOnceASecond() {
    try (NodeHarness h = start()) {
      int before = polls.get();
      sleep(3_000);
      int asked = polls.get() - before;
      assertThat(asked).isBetween(2, 4);
    }
  }

  @Test
  void aServiceThatHoldsThePollOpenIsAskedAgainAtOnce() {
    // each poll held 1.1 s, as a long poll is held until something comes or its time is up: the
    // next follows at once (a second's gap after each would allow only 2 in 3.5 s)
    standIn.handler(
        a -> {
          polls.incrementAndGet();
          sleep(1_100);
          return feed.answer(a);
        });
    try (NodeHarness h = start()) {
      int before = polls.get();
      sleep(3_500);
      assertThat(polls.get() - before).isGreaterThanOrEqualTo(3);
    }
  }

  @Test
  void troubleGoesBackToTheTicksAndAWorkingPollToTheLoop() {
    try (NodeHarness h = start()) {
      feed.trouble = a -> Reply.of(503, "down");
      await(() -> h.alarm() != null, Duration.ofSeconds(5));
      int after = polls.get();
      sleep(1_500);
      assertThat(polls.get()).as("no poll between ticks in trouble").isEqualTo(after);
      h.advance(EVERY);
      await(() -> polls.get() > after, Duration.ofSeconds(5));
      feed.trouble = null;
      feed.items.add("a");
      h.advance(Duration.ofMinutes(15)); // past the outage's wait
      await(() -> h.received("out").size() == 1, Duration.ofSeconds(5));
      await(() -> h.alarm() == null, Duration.ofSeconds(5));
      feed.items.add("b");
      await(() -> h.received("out").size() == 2, Duration.ofSeconds(5)); // the loop again
    }
  }

  @Test
  void aStopEndsAPollTheServiceHoldsOpenAtOnce() {
    NodeHarness h = start();
    try {
      feed.trouble = a -> Reply.silent();
      int before = polls.get();
      await(() -> polls.get() > before, Duration.ofSeconds(5));
      sleep(100); // it is waiting at the service now
      long t0 = System.nanoTime();
      h.disable();
      long took = (System.nanoTime() - t0) / 1_000_000;
      assertThat(took).as("ms to stop").isLessThan(2_000);
      await(PollingTrigger::noRoundUnderWay, Duration.ofSeconds(2));
    } finally {
      h.close();
    }
  }
}
