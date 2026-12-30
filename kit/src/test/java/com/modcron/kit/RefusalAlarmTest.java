// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.modcron.node.ContextFull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Modcron cuts an alarm at 200 characters. The alarm of a refused poll once began with what had
 * happened, and was cut before it said what to do.
 */
class RefusalAlarmTest {
  private static final String SERVICE = "Twenty-four letters long";
  private static final String LONG = "A cause that goes on for longer than an alarm. ".repeat(6);

  /** Whether the Node API on the test's path tells a refusal's parts: not the one the kit names. */
  private static boolean tellsTheParts() {
    return NoRoom.never(NoRoom.refusal("fact", "advice", true));
  }

  private static String shown(String alarm) {
    return alarm.substring(0, Math.min(alarm.length(), RefusalAlarm.MOST - 1));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Try again when they finish, or give the server more memory (a larger container; with -Xmx, a larger heap).",
        "Raise modcron.work.memory, or give the server more memory (a larger container; with -Xmx, a larger heap).",
        "Try again when they finish, or give the server more memory (with the image: MODCRON_HEAP; without it: -Xmx).",
        "Try again when they have been read, or give the server more memory (with the image: MODCRON_HEAP; without it: -Xmx)."
      })
  void aRefusalForNowShowsTheServersAdviceWholeBeforeTheCause(String advice) {
    assumeTrue(tellsTheParts());
    String alarm = RefusalAlarm.of(SERVICE, NoRoom.refusal(LONG, advice, false), false);
    assertThat(shown(alarm)).contains(SERVICE, "tries again at the next poll", advice);
    assertThat(alarm).endsWith("(" + LONG.strip().replaceAll("\\.$", "") + ")");
  }

  @Test
  void aRefusalForGoodSaysWhatToDoAndNotThatItTriesAgain() {
    assumeTrue(tellsTheParts());
    String alarm = RefusalAlarm.of(SERVICE, NoRoom.refusal(LONG, "lower the limit", true), false);
    assertThat(shown(alarm))
        .startsWith(
            "Give the server more memory (MODCRON_HEAP with the image, -Xmx without it), or ask "
                + SERVICE
                + " for less: its answer can never fit in this server's memory. (A cause");
    assertThat(alarm).doesNotContain("tries again");
  }

  @Test
  void aMessageThatCanNeverBeTakenIsNotSaidToBeAnAnswerThatDoesNotFit() {
    assumeTrue(tellsTheParts());
    String alarm = RefusalAlarm.of(SERVICE, NoRoom.refusal(LONG, "send a smaller one", true), true);
    assertThat(shown(alarm))
        .startsWith(
            "Ask "
                + SERVICE
                + " for less, or give the server more memory (MODCRON_HEAP with the image, -Xmx"
                + " without it): a message made from its answer can never fit in the inboxes. (A");
  }

  /** Runs only where the tests are given the Node API the kit is compiled against. */
  @Test
  void onAServerThatCannotTellThePartsTheWholeRefusalFollowsInBrackets() {
    assumeFalse(tellsTheParts());
    assertThat(RefusalAlarm.of("X", NoRoom.refusal("No room.", "Try again.", false), false))
        .isEqualTo(
            "Polling X was refused room and tries again at the next poll. (No room. Try again)");
  }

  @Test
  void aFlowWithNoRoomForNowSaysWhereToLookWhereTheServerAdvisesNothing() {
    String alarm = RefusalAlarm.of("X", new com.modcron.node.Overloaded("t: the inbox is full"), true);
    assertThat(alarm)
        .isEqualTo(
            "Polling X was refused room and tries again at the next poll. If it stays so, look at"
                + " the nodes after it. (t: the inbox is full)");
  }

  @Test
  void aFullContextSaysHowToMakeRoomFirst() {
    String alarm = RefusalAlarm.of(SERVICE, new ContextFull(LONG));
    assertThat(shown(alarm))
        .startsWith(
            "Free room in the context or raise modcron.context.memory: the place of polling "
                + SERVICE
                + " could not be saved, and the next poll tries again. (items already sent");
  }
}
