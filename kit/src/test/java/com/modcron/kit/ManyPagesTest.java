// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Context;
import com.modcron.node.Field;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.LongNode;

/**
 * A poll of more pages than {@link PollingTrigger#MAX_PAGES}. A trigger with one item on a page
 * once sent at most that many items an interval, however many were waiting.
 */
class ManyPagesTest {
  static final int MANY = 2 * PollingTrigger.MAX_PAGES + 50;

  /** The items the service has, one on a page. */
  static volatile int items;

  /** The service says "more" for ever and gives nothing; whether its place moves all the same. */
  static volatile boolean empty;

  static volatile boolean emptyMoves;

  /** Pages that move the place and hold nothing, before each page with an item. */
  static volatile int emptyBefore;

  /** Records in each item's payload. */
  static volatile int records;

  /** Working memory the trigger holds beside its polls, so no ask of theirs is given alone. */
  static volatile long holds;

  /** Called with the number of the page about to be read, from 1. */
  static volatile IntConsumer beforePage;

  static final AtomicInteger PAGES = new AtomicInteger();

  @NodeType(id = "kit-many-pages", name = "Many Pages", category = "triggers")
  public static class Pages extends PollingTrigger<Pages.Config> {
    public record Config(@Field Integer pollSeconds) {}

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(60);
    }

    @Override
    protected String serviceName(Config c) {
      return "Pages";
    }

    @Override
    protected double jitter() {
      return 1;
    }

    private com.modcron.node.MemoryLease held;

    @Override
    protected void started(com.modcron.node.TriggerHost<Config> host) {
      if (holds > 0) {
        held = host.memory().reserve(holds);
      }
    }

    @Override
    protected void stopping(com.modcron.node.TriggerHost<Config> host) {
      if (held != null) {
        held.close();
        held = null;
      }
    }

    @Override
    protected Page poll(Poll<Config> poll) {
      beforePage.accept(PAGES.incrementAndGet());
      long at = poll.firstRun() ? 0 : poll.place().asLong();
      if (empty) {
        return Page.more(List.of(), LongNode.valueOf(emptyMoves ? at + 1 : at));
      }
      if (emptyBefore > 0) {
        int each = emptyBefore + 1; // the place counts the pages
        return (at + 1) % each != 0
            ? Page.more(List.of(), LongNode.valueOf(at + 1))
            : new Page(
                List.of(item("i" + (at + 1) / each)),
                LongNode.valueOf(at + 1),
                at + 1 < (long) items * each);
      }
      if (at >= items) {
        return Page.last(List.of(), null);
      }
      return new Page(List.of(item("i" + (at + 1))), LongNode.valueOf(at + 1), at + 1 < items);
    }

    private static Page.Item item(String id) {
      return Page.Item.of(id, EngineCopiesTest.payload(records).put("id", id));
    }
  }

  @BeforeEach
  void up() {
    items = 0;
    empty = false;
    emptyMoves = false;
    emptyBefore = 0;
    records = 0;
    holds = 0;
    beforePage = n -> {};
    PAGES.set(0);
  }

  @AfterEach
  void down() {
    PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
  }

  static NodeHarness.Builder harness() {
    return NodeHarness.of(Pages.class)
        .config(Map.of("pollSeconds", 60))
        .startingAt(Instant.parse("2026-12-30T00:00:00Z"));
  }

  static NodeHarness start(NodeHarness.Builder b) {
    return new PollingTriggerTest().start(b);
  }

  static List<String> ids(int from, int to) {
    List<String> l = new ArrayList<>();
    for (int i = from; i <= to; i++) {
      l.add("i" + i);
    }
    return l;
  }

  static long place(NodeHarness h) {
    return h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).asLong();
  }

  @Test
  void onePollSendsEveryItemOnceInOrderHoweverManyPages() {
    items = MANY;
    try (NodeHarness h = start(harness())) {
      assertThat(PollingTriggerTest.sent(h)).isEqualTo(ids(1, MANY));
      assertThat(place(h)).isEqualTo(MANY);
    }
  }

  @Test
  void aServiceThatSaysMoreForEverAndGivesNothingIsLeftToTheNextPoll() {
    empty = true;
    for (boolean moves : new boolean[] {false, true}) {
      emptyMoves = moves;
      PAGES.set(0);
      try (NodeHarness h = start(harness())) {
        assertThat(PAGES.get()).as("pages, the place moves: " + moves).isEqualTo(100);
        PollingTriggerTest.tick(h);
        assertThat(PAGES.get()).as("after the next tick").isEqualTo(200);
      }
    }
  }

  /** The pages that bring a poll no further count in a row only: an item in between starts again. */
  @Test
  void anItemStartsTheCountOfPagesThatBringNoFurtherAgain() {
    items = 3;
    emptyBefore = PollingTrigger.MAX_PAGES - 1; // one more in a row would end the poll
    try (NodeHarness h = start(harness())) {
      assertThat(PollingTriggerTest.sent(h)).isEqualTo(ids(1, 3));
      assertThat(PAGES.get()).as("in one poll").isEqualTo(3 * PollingTrigger.MAX_PAGES);
    }
  }

  /** Each page's copies fit; those of all the pages together are many times the memory there is. */
  @Test
  void theWorkingMemoryOfAPageIsGivenBackBeforeTheNext() {
    items = MANY;
    records = 200;
    long copies = PollingTrigger.engineCopies(EngineCopiesTest.payload(records));
    holds = 4 * copies;
    try (NodeHarness h = start(harness().workMemory(8 * copies))) {
      assertThat(h.alarm()).isNull();
      assertThat(PollingTriggerTest.sent(h)).isEqualTo(ids(1, MANY));
    }
  }

  @Test
  void theAlarmClearsWhileALongPollIsStillReading() {
    beforePage =
        n -> {
          throw new IllegalStateException("away");
        };
    try (NodeHarness h = start(harness())) {
      assertThat(h.alarm()).isNotNull();
      items = 3;
      List<String> seen = new ArrayList<>();
      beforePage = n -> seen.add(h.alarm() == null ? "clear" : "alarm");
      PollingTriggerTest.tick(h);
      assertThat(seen).containsExactly("alarm", "clear", "clear");
      assertThat(PollingTriggerTest.sent(h)).isEqualTo(ids(1, 3));
    }
  }

  @Test
  void aPollByHandReadsAtMostAHundredPagesAndTheNextTickTheRest() throws Exception {
    try (NodeHarness h = start(harness())) {
      items = MANY;
      PAGES.set(0);
      h.trigger();
      assertThat(PAGES.get()).isEqualTo(100);
      assertThat(place(h)).isEqualTo(100);
      PollingTriggerTest.tick(h);
      assertThat(PollingTriggerTest.sent(h)).isEqualTo(ids(1, MANY));
    }
  }

  @Test
  void aStopInALongPollEndsItBetweenPagesAndTheNextStartGoesOnFromThere() throws Exception {
    items = MANY;
    var reached = new java.util.concurrent.CountDownLatch(1);
    var stopped = new java.util.concurrent.CountDownLatch(1);
    beforePage =
        n -> {
          if (n == 151) {
            reached.countDown();
            boolean interrupted = false;
            while (stopped.getCount() > 0) {
              try {
                stopped.await();
              } catch (InterruptedException e) {
                interrupted = true; // the stop's; the page read on, as a call just answered does
              }
            }
            if (interrupted) {
              Thread.currentThread().interrupt();
            }
          }
        };
    try (NodeHarness h = harness().start()) {
      assertThat(reached.await(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      h.disable();
      int read = PAGES.get();
      stopped.countDown();
      PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
      assertThat(PAGES.get()).as("no page read after the stop").isEqualTo(read);
      beforePage = n -> {};
      long before = PollingTrigger.roundsEnded();
      h.enable();
      PollingTriggerTest.await(
          () -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
      assertThat(PollingTriggerTest.sent(h)).isEqualTo(ids(1, MANY));
    }
  }
}
