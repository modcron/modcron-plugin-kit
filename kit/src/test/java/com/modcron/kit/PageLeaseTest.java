// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Attachment;
import com.modcron.node.Context;
import com.modcron.node.Field;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeType;
import com.modcron.node.Overloaded;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.LongNode;

/**
 * The working memory a page brings is held until its items are sent and its place is saved. A
 * plugin once had to give it back when its poll returned, while the items were still in use.
 */
class PageLeaseTest {
  /** What happened to the leases and the polls, in order. */
  static final List<String> SEEN = new CopyOnWriteArrayList<>();

  /** Whether a lease refuses to grow. */
  static volatile boolean full;

  /** The length of a text in each item. */
  static volatile int textLength;

  /** Two pages of one item, each bringing a lease. */
  @NodeType(id = "kit-page-lease", name = "Page Lease", category = "triggers")
  public static class Leased extends PollingTrigger<Leased.Config> {
    public record Config(@Field Integer pollSeconds) {}

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(60);
    }

    @Override
    protected String serviceName(Config c) {
      return "Leased";
    }

    @Override
    protected Page poll(Poll<Config> poll) {
      long at = poll.firstRun() ? 0 : poll.place().asLong();
      if (at >= 2) {
        return Page.last(List.of(), null);
      }
      SEEN.add("poll " + (at + 1));
      var p =
          EngineCopiesTest.payload(3).put("id", "i" + (at + 1)).put("text", "x".repeat(textLength));
      return new Page(List.of(Page.Item.of("i" + (at + 1), p)), LongNode.valueOf(at + 1), at < 1)
          .holding(new Noted(at + 1, poll.host()));
    }
  }

  /** A lease that notes its growth, and at its close the place saved by then. */
  static final class Noted implements MemoryLease {
    final long page;
    final TriggerHost<?> host;
    boolean closed;

    Noted(long page, TriggerHost<?> host) {
      this.page = page;
      this.host = host;
    }

    @Override
    public long bytes() {
      return 1000;
    }

    @Override
    public void grow(long more) {
      if (full) {
        throw new Overloaded("No working memory now");
      }
      SEEN.add("grow " + page);
    }

    @Override
    public Attachment attachment(String name, String type, byte[] bytes) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      JsonNode saved = host.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY);
      SEEN.add("close " + page + ", place " + saved);
    }
  }

  @BeforeEach
  void up() {
    SEEN.clear();
    full = false;
    textLength = 0;
  }

  @AfterEach
  void down() {
    PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
  }

  static NodeHarness start() {
    return new PollingTriggerTest()
        .start(
            NodeHarness.of(Leased.class)
                .config(Map.of("pollSeconds", 60))
                .startingAt(Instant.parse("2026-12-30T00:00:00Z")));
  }

  @Test
  void aPagesLeaseIsHeldUntilItsPlaceIsSavedAndGivenBackBeforeTheNextPage() {
    try (NodeHarness h = start()) {
      assertThat(PollingTriggerTest.sent(h)).containsExactly("i1", "i2");
      assertThat(SEEN)
          .containsExactly(
              "poll 1", "grow 1", "close 1, place 1", "poll 2", "grow 2", "close 2, place 2");
    }
  }

  @Test
  void aPageRefusedRoomGivesItsLeaseBackSaysSoAndIsReadAgain() {
    full = true;
    try (NodeHarness h = start()) {
      String refused =
          "Polling Leased was refused room and tries again at the next poll. (No working memory now)";
      assertThat(h.alarm()).isNotNull();
      assertThat(h.alarm().text()).isEqualTo(refused);
      assertThat(h.log()).as("the same words").anyMatch(l -> l.contains(refused));
      assertThat(PollingTriggerTest.sent(h)).isEmpty();
      assertThat(SEEN).containsExactly("poll 1", "close 1, place null");
      full = false;
      PollingTriggerTest.tick(h);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("i1", "i2");
    }
  }

  /** The page was read: it is the message made from it that is refused, and the alarm says so. */
  @Test
  void aMessageTheInboxesCanNeverTakeIsSaidAsThatAndNotAsAnAnswerThatDoesNotFit() {
    textLength = 2 << 20;
    try (NodeHarness h =
        new PollingTriggerTest()
            .start(
                NodeHarness.of(Leased.class)
                    .config(Map.of("pollSeconds", 60))
                    .inboxBytes(1 << 20) // the least a harness takes
                    .startingAt(Instant.parse("2026-12-30T00:00:00Z")))) {
      assertThat(PollingTriggerTest.sent(h)).isEmpty();
      assertThat(h.alarm().text()).startsWith("Ask Leased for less, or give the server more memory");
    }
  }
}
