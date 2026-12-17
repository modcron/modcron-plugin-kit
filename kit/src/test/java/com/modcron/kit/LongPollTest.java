// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import tools.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Long-poll mode: while all is well the trigger polls again as soon as a poll returns, never
 * faster than once a second when the service answers "nothing" at once; trouble goes back to the
 * ticks and their waits; a stop ends a poll the service holds open at once, and a trigger by hand
 * ends it too and polls at once, but waits for a poll whose service has answered. The harness's clock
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

  /**
   * Feed In in long-poll mode whose items are each sent with a file: it says it was answered as
   * soon as the list comes, before fetching the files.
   */
  @NodeType(id = "kit-feed-long-files", name = "Feed Files (long polls)", category = "triggers")
  public static class LongFiles extends Feed.Files {
    @Override
    protected boolean longPolls(Config c) {
      return true;
    }

    @Override
    protected Page poll(Poll<Config> poll) throws Exception {
      long after = poll.firstRun() ? 0 : poll.place().asLong();
      try (KitAnswer a = http.send(KitRequest.get("/updates").query("after", "" + after))) {
        JsonNode body = a.json();
        if (!body.path("items").isEmpty()) {
          poll.answered();
        }
        List<Page.Item> items = new java.util.ArrayList<>();
        for (JsonNode item : body.path("items")) {
          items.add(item(item));
        }
        return new Page(items, body.path("next"), body.path("more").asBoolean());
      }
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
    return start(LongIn.class);
  }

  NodeHarness start(Class<? extends Feed.In> type) {
    return pollAtStart(
        NodeHarness.of(type)
            .config(
                Map.of("base", standIn.base(), "pollSeconds", EVERY.toSeconds(), "account", "acc"))
            .service("acc", new Feed.Account("me"))
            .accessToken("acc", "tok")
            .start());
  }

  /**
   * The poll at start is a tick due at once, which the harness runs at the next advance on the
   * thread that advances: here a thread of its own, as a server runs each tick, so a poll the
   * service holds open does not hold the test.
   */
  static NodeHarness pollAtStart(NodeHarness h) {
    Thread.ofVirtual().name("test-clock").start(() -> h.advance(Duration.ZERO));
    return h;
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
      // the poll at start (a tick) is over before the service goes silent: the held poll is the
      // loop's, on the trigger's own thread
      await(() -> polls.get() >= 1, Duration.ofSeconds(5));
      sleep(200);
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

  @Test
  void byHandDuringAHeldPollEndsItAndPollsAtOnceLosingAndDoublingNothing() throws Exception {
    // the first poll is held open by the service (as Telegram holds getUpdates for 50 s) and does
    // not see what comes meanwhile; every later one answers at once
    AtomicInteger asked = new AtomicInteger();
    standIn.handler(
        a ->
            a.path().equals("/updates") && asked.incrementAndGet() == 1
                ? Reply.silent()
                : feed.answer(a));
    try (NodeHarness h = start()) {
      await(() -> asked.get() == 1, Duration.ofSeconds(5));
      sleep(200); // held at the service now
      feed.items.add("a");
      long t0 = System.nanoTime();
      var made = h.trigger();
      long took = (System.nanoTime() - t0) / 1_000_000;
      assertThat(took).as("ms for the trigger by hand").isLessThan(2_000);
      assertThat(made).hasSize(1);
      // the loop goes on after it: a new item arrives without a tick
      feed.items.add("b");
      await(() -> h.received("out").size() == 2, Duration.ofSeconds(5));
      sleep(1_500);
      assertThat(h.received("out")).extracting(m -> m.payload().path("id").asString())
          .containsExactly("a", "b");
      assertThat(h.alarm()).isNull();
      assertThat(h.received("error")).isEmpty();
    }
  }

  @Test
  void byHandDuringAPollWhoseServiceAnsweredWaitsForItsItemsThenPolls() throws Exception {
    // the list comes at once; each item's file takes 400 ms, so the poll is sending for 1.2 s
    AtomicInteger files = new AtomicInteger();
    standIn.handler(
        a -> {
          if (a.path().startsWith("/files/")) {
            files.incrementAndGet();
            sleep(400);
            return Reply.of(200, "file " + a.path());
          }
          return feed.answer(a);
        });
    try (NodeHarness h = start(LongFiles.class)) {
      sleep(300); // the loop holds nothing (empty answers, a second apart)
      feed.items.add("a");
      feed.items.add("b");
      await(() -> files.get() == 1, Duration.ofSeconds(5)); // answered, fetching the first file
      var made = h.trigger(); // waits for a and b, then polls: nothing new
      assertThat(made).isEmpty();
      // the poll has sent both items by now; they reach the harness's output asynchronously
      await(() -> h.received("out").size() == 2, Duration.ofSeconds(30));
      assertThat(h.received("out")).extracting(m -> m.payload().path("id").asString())
          .containsExactly("a", "b");
      assertThat(files.get()).as("each file fetched once").isEqualTo(2);
      feed.items.add("c");
      await(() -> h.received("out").size() == 3, Duration.ofSeconds(5)); // the loop again
      assertThat(h.received("error")).isEmpty();
    }
  }

  @Test
  void intervalModeStillAnswersAlreadyBeingTriggeredWhileAPollRuns() {
    standIn.handler(
        a -> {
          sleep(1_000);
          return feed.answer(a);
        });
    try (NodeHarness h =
        pollAtStart(
            NodeHarness.of(Feed.In.class)
                .config(
                    Map.of(
                        "base", standIn.base(), "pollSeconds", EVERY.toSeconds(), "account", "acc"))
                .service("acc", new Feed.Account("me"))
                .accessToken("acc", "tok")
                .start())) {
      sleep(200); // the poll at start is under way
      org.assertj.core.api.Assertions.assertThatThrownBy(h::trigger)
          .hasMessageContaining("already");
    }
  }
}
