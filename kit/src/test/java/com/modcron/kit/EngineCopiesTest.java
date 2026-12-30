// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Context;
import com.modcron.node.Field;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.LongNode;

/**
 * A polling trigger's item is sent only once the working memory has grown by the copies the engine
 * makes of its payload's lists and objects; without room for them the poll is busy: nothing is
 * sent, the place is kept, and the item goes when there is room.
 */
class EngineCopiesTest {
  /** The records in the large item. */
  static volatile int records = 10_000;

  /** The items on the page. */
  static volatile int items = 1;

  /** Whether the items have no key. */
  static volatile boolean keyless;

  /** Whether only the first item has a key (the rest none). */
  static volatile boolean keyedFirst;

  /**
   * Whether the second round looks at the working memory first (all of the node's share given
   * at once, so nothing of the first round may be held) and then sends one more item.
   */
  static volatile boolean probe;

  /** The second round's look: whether the whole share was given. */
  static volatile Boolean shareFree;

  static volatile com.modcron.node.TriggerHost<?> trigger;

  /** The working memory left free while the trigger runs (the rest held); none held if negative. */
  static volatile long free = -1;

  static volatile com.modcron.node.MemoryLease held;


  /** A trigger with one item: a list of small records, made in the poll. */
  @NodeType(id = "kit-records", name = "Records", category = "triggers")
  public static class Records extends PollingTrigger<Records.Config> {
    public record Config(@Field Integer pollSeconds) {}

    @Override
    public Sleeper waits() {
      return d -> {};
    }

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(60);
    }

    @Override
    protected String serviceName(Config c) {
      return "Records";
    }

    @Override
    protected void started(com.modcron.node.TriggerHost<Config> host) {
      trigger = host;
      if (free >= 0) {
        held = host.memory().reserve(host.memory().share() - free);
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
      if (!poll.firstRun() && probe && poll.place().asLong() == 1) {
        try (var all = trigger.memory().reserve(trigger.memory().share())) {
          shareFree = true;
        } catch (com.modcron.node.Overloaded held) {
          shareFree = false;
        }
        var p = payload(records).put("id", "r4");
        return Page.last(List.of(Page.Item.of("r4", p)), LongNode.valueOf(2));
      }
      if (!poll.firstRun() && poll.place().asLong() >= 1) {
        return Page.last(List.of(), poll.place());
      }
      List<Page.Item> page = new java.util.ArrayList<>();
      for (int k = 1; k <= items; k++) {
        String id = items == 1 ? "r" : "r" + k;
        var p = payload(records).put("id", id);
        boolean noKey = keyless || (keyedFirst && k > 1);
        page.add(noKey ? new Page.Item(null, "out", p) : Page.Item.of(id, p));
      }
      return Page.last(page, LongNode.valueOf(1));
    }
  }

  @AfterEach
  void down() {
    PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
  }

  static tools.jackson.databind.node.ObjectNode payload(int n) {
    ArrayNode list = JsonNodeFactory.instance.arrayNode();
    for (int i = 0; i < n; i++) {
      list.addObject().put("i", i);
    }
    var o = JsonNodeFactory.instance.objectNode().put("id", "r");
    o.set("records", list);
    return o;
  }

  NodeHarness start(long workMemory) {
    NodeHarness.Builder b =
        NodeHarness.of(Records.class)
            .config(Map.of("pollSeconds", 60))
            .workMemory(workMemory)
            .startingAt(Instant.parse("2026-12-21T08:00:00Z"));
    return new PollingTriggerTest().start(b);
  }

  @Test
  void theEnginesCopiesAreTwoCopiesOfTheListsAndObjects() {
    JsonNode p = payload(1000);
    assertThat(PollingTrigger.engineCopies(p)).isEqualTo(2 * JsonTreeEstimate.containers(p));
    assertThat(PollingTrigger.engineCopies(JsonNodeFactory.instance.stringNode("x"))).isZero();
  }

  @Test
  void withRoomForTheCopiesTheItemIsSent() {
    records = 1000;
    long copies = PollingTrigger.engineCopies(payload(records));
    try (NodeHarness h = start(4 * copies + (1 << 20))) {
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r");
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void withoutRoomForTheCopiesNothingIsSentAndThePlaceIsKept() {
    records = 10_000;
    long copies = PollingTrigger.engineCopies(payload(records));
    free = copies / 2; // half of what the item's copies need: no room for them now
    try (NodeHarness h = start(2 * copies)) {
      assertThat(PollingTriggerTest.sent(h)).isEmpty();
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY)).isNull();
      assertThat(h.alarm()).as("busy").isNotNull();
    } finally {
      free = -1;
    }
  }

  @Test
  void aPollByHandWithoutRoomSaysTheServerHasNoRoomForItAndTheServersReason() {
    records = 10_000;
    long copies = PollingTrigger.engineCopies(payload(records));
    free = copies / 2;
    try (NodeHarness h = start(2 * copies)) {
      assertThatThrownBy(h::trigger)
          .hasMessageStartingWith("The server has no room for this now: ")
          .hasMessageContaining("of working memory");
    } finally {
      free = -1;
    }
  }

  /**
   * Three items that fit one at a time but not together: the round that finds no room for the
   * next ends busy, and the next round starts from that item with nothing held for the ones
   * before. All arrive, in order, each once.
   */
  @Test
  void itemsThatFitOneAtATimeAllArriveInOrderEachOnce() {
    records = 2_000;
    items = 3;
    long copies = PollingTrigger.engineCopies(payload(records));
    free = copies + copies / 2; // room for one item's copies, not for two
    try (NodeHarness h = start(4 * copies)) {
      // the poll at start sends the first, finds no room for the second, and ends busy
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r1");
      assertThat(h.alarm()).as("busy").isNotNull();
      for (int t = 0; t < 6 && PollingTriggerTest.sent(h).size() < 3; t++) {
        PollingTriggerTest.tick(h);
      }
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r1", "r2", "r3");
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).asLong()).isEqualTo(1);
    } finally {
      free = -1;
      items = 1;
    }
  }

  /**
   * The same squeeze on a page whose items have no key, which a busy round would send again: each
   * item's copies are held only while it is sent, so the items sent before never make the next
   * busy; all arrive in the first round, each once.
   */
  @Test
  void itemsWithoutAKeyUnderTheSameSqueezeAreNeverSentTwice() {
    records = 2_000;
    items = 3;
    keyless = true;
    long copies = PollingTrigger.engineCopies(payload(records));
    free = copies + copies / 2; // room for one item's copies, not for two
    try (NodeHarness h = start(4 * copies)) {
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r1", "r2", "r3");
      assertThat(h.alarm()).isNull();
      PollingTriggerTest.tick(h);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r1", "r2", "r3");
    } finally {
      free = -1;
      items = 1;
      keyless = false;
    }
  }

  /**
   * A round with room for every item of its page sends them all; when it ends, the working memory
   * it held for their copies is all given back (the node's whole share is free in the next round),
   * and the next round sends again.
   */
  @Test
  void aRoundGivesBackAllItHeldForTheCopiesAndTheNextOneSends() {
    records = 1_000;
    items = 3;
    probe = true;
    shareFree = null;
    long copies = PollingTrigger.engineCopies(payload(records));
    try (NodeHarness h = start(8 * copies + (1 << 20))) {
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r1", "r2", "r3");
      PollingTriggerTest.tick(h);
      assertThat(shareFree).as("the whole share free in the next round").isTrue();
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r1", "r2", "r3", "r4");
    } finally {
      items = 1;
      probe = false;
    }
  }

  /**
   * A page whose first item has a key and the later ones none, under the squeeze: it counts as a
   * page with items without a key, so each item's copies are held only while it is sent; all
   * arrive in the first round, each once.
   */
  @Test
  void aPageWithAKeyFirstAndNoneLaterIsNeverSentTwice() {
    records = 2_000;
    items = 3;
    keyedFirst = true;
    long copies = PollingTrigger.engineCopies(payload(records));
    free = copies + copies / 2; // room for one item's copies, not for two
    try (NodeHarness h = start(4 * copies)) {
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r1", "r2", "r3");
      assertThat(h.alarm()).isNull();
      PollingTriggerTest.tick(h);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("r1", "r2", "r3");
    } finally {
      free = -1;
      items = 1;
      keyedFirst = false;
    }
  }
}
