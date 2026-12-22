// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.Page;
import com.modcron.kit.PollingTrigger;
import com.modcron.kit.Sleeper;
import com.modcron.node.Field;
import com.modcron.node.NodeType;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.LongNode;

/**
 * A polling trigger on a real engine ({@link SmallServer}) polls at once after a start, a deploy
 * and an enable, and then once per interval: the engine gives the first tick after an enable on
 * the next beat, so the poll at once is the trigger's own.
 */
class EnablePollsAtOnceTest {

  private static final Duration EVERY = Duration.ofSeconds(5);
  private static final AtomicInteger POLLS = new AtomicInteger();

  @NodeType(id = "enable-count", name = "Count", category = "triggers")
  public static class Count extends PollingTrigger<Count.Config> {
    public record Config(@Field String note) {}

    @Override
    public Sleeper waits() {
      return d -> {};
    }

    @Override
    protected Duration interval(Config c) {
      return EVERY;
    }

    @Override
    protected String serviceName(Config c) {
      return "Count";
    }

    @Override
    protected Page poll(Poll<Config> poll) {
      POLLS.incrementAndGet();
      return Page.last(List.of(), LongNode.valueOf(1));
    }
  }

  private static boolean waitFor(int polls, Duration limit) throws InterruptedException {
    long end = System.nanoTime() + limit.toNanos();
    while (POLLS.get() < polls && System.nanoTime() < end) {
      Thread.sleep(10);
    }
    return POLLS.get() >= polls;
  }

  private static void operate(SmallServer s, String what) throws Exception {
    s.engine().operate().perform("kit-small", "c", what, null);
  }

  @Test
  void aDeployPollsAtOnceThenOnceAnInterval() throws Exception {
    POLLS.set(0);
    try (SmallServer s = SmallServer.start(Count.class)) {
      s.node("c", "enable-count", Map.of("note", "x"));
      long t0 = System.nanoTime();
      s.deploy();
      assertThat(waitFor(1, Duration.ofSeconds(1))).as("the poll after the deploy").isTrue();
      Thread.sleep(1_000);
      assertThat(POLLS.get()).as("no second poll within a second").isEqualTo(1);
      assertThat(waitFor(2, EVERY.plusSeconds(3))).as("the next poll, an interval on").isTrue();
      assertThat(Duration.ofNanos(System.nanoTime() - t0)).isGreaterThan(EVERY.minusSeconds(1));
    }
  }

  @Test
  void anEnableAfterADisablePollsAtOnceThenOnceAnInterval() throws Exception {
    POLLS.set(0);
    try (SmallServer s = SmallServer.start(Count.class)) {
      s.node("c", "enable-count", Map.of("note", "x"));
      s.deploy();
      assertThat(waitFor(1, Duration.ofSeconds(5))).isTrue();
      Thread.sleep(300);
      operate(s, "disable");
      Thread.sleep(1_000);
      int before = POLLS.get();
      long t0 = System.nanoTime();
      operate(s, "enable");
      assertThat(waitFor(before + 1, Duration.ofSeconds(1)))
          .as("the first poll after the enable, within a second")
          .isTrue();
      Thread.sleep(1_500);
      assertThat(POLLS.get()).as("one poll at the enable, not two").isEqualTo(before + 1);
      assertThat(waitFor(before + 2, EVERY.plusSeconds(3))).as("the next poll").isTrue();
      assertThat(Duration.ofNanos(System.nanoTime() - t0)).isGreaterThan(EVERY.minusSeconds(1));
    }
  }

  @Test
  void aQuickDisableAndEnablePollsOnceNotTwiceInABeat() throws Exception {
    POLLS.set(0);
    try (SmallServer s = SmallServer.start(Count.class)) {
      s.node("c", "enable-count", Map.of("note", "x"));
      s.deploy();
      assertThat(waitFor(1, Duration.ofSeconds(5))).isTrue();
      Thread.sleep(300);
      int before = POLLS.get();
      operate(s, "disable");
      operate(s, "enable");
      assertThat(waitFor(before + 1, Duration.ofSeconds(1))).isTrue();
      Thread.sleep(2_000);
      assertThat(POLLS.get()).as("one poll for the enable").isEqualTo(before + 1);
    }
  }
}
