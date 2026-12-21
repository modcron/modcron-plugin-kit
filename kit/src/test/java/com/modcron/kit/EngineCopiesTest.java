// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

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

  /** Whether the trigger holds a little working memory of its own while polling. */
  static volatile boolean holdSome;

  static volatile com.modcron.node.MemoryLease held;

  /** The engine's copies of the large item. */
  static volatile long copiesNeeded;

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
      if (holdSome) {
        // all but half of what the item's copies need is held: no room for them now
        held = host.memory().reserve(host.memory().share() - copiesNeeded / 2);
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
      if (!poll.firstRun() && poll.place().asLong() >= 1) {
        return Page.last(List.of(), poll.place());
      }
      ArrayNode list = JsonNodeFactory.instance.arrayNode();
      for (int i = 0; i < records; i++) {
        list.addObject().put("i", i);
      }
      var payload = JsonNodeFactory.instance.objectNode().put("id", "r").set("records", list);
      return Page.last(List.of(Page.Item.of("r", payload)), LongNode.valueOf(1));
    }
  }

  @AfterEach
  void down() {
    PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
  }

  static JsonNode payload(int n) {
    ArrayNode list = JsonNodeFactory.instance.arrayNode();
    for (int i = 0; i < n; i++) {
      list.addObject().put("i", i);
    }
    return JsonNodeFactory.instance.objectNode().put("id", "r").set("records", list);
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
    holdSome = true;
    long copies = PollingTrigger.engineCopies(payload(records));
    copiesNeeded = copies;
    try (NodeHarness h = start(2 * copies)) {
      assertThat(PollingTriggerTest.sent(h)).isEmpty();
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY)).isNull();
      assertThat(h.alarm()).as("busy").isNotNull();
    } finally {
      holdSome = false;
    }
  }
}
