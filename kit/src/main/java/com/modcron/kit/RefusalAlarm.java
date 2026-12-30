// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.ContextFull;
import com.modcron.node.Overloaded;

/**
 * The alarm of a poll that was refused room. Modcron cuts an alarm at {@link #MOST} characters, so
 * what the operator must do comes first and what happened last, in brackets, where it may be cut.
 * The same text goes to the node log, which keeps it whole.
 */
final class RefusalAlarm {
  /** The characters of an alarm that Modcron shows. */
  static final int MOST = 200;

  private static final String MORE_MEMORY =
      "the server more memory (MODCRON_HEAP with the image, -Xmx without it)";

  private RefusalAlarm() {}

  /**
   * @param message whether a message made from the answer was refused, not the memory to read it
   */
  static String of(String service, Overloaded e, boolean message) {
    if (NoRoom.never(e)) {
      return (message
              ? "Ask "
                  + service
                  + " for less, or give "
                  + MORE_MEMORY
                  + ": a message made from its answer can never fit in the inboxes."
              : "Give "
                  + MORE_MEMORY
                  + ", or ask "
                  + service
                  + " for less: its answer can never fit in this server's memory.")
          + cause(Why.inBrackets(e));
    }
    String advice = NoRoom.advice(e);
    // the server gives none when a flow has no room, for one of two reasons: a full inbox, or one
    // closed for want of memory; so this says only where to look
    String todo =
        !advice.isBlank()
            ? " " + sentence(advice)
            : message ? " If it stays so, look at the nodes after it." : "";
    String first = "Polling " + service + " was refused room and tries again at the next poll.";
    if (first.length() + todo.length() >= MOST) { // a cut alarm ends in "…" for its last character
      first = service + " was refused room; it tries again at the next poll.";
    }
    return first + todo + cause(NoRoom.fact(e));
  }

  static String of(String service, ContextFull e) {
    return "Free room in the context or raise modcron.context.memory: the place of polling "
        + service
        + " could not be saved, and the next poll tries again."
        + cause("items already sent are not sent again; " + Why.inBrackets(e));
  }

  private static String cause(String words) {
    return " (" + withoutStop(words) + ")";
  }

  private static String sentence(String words) {
    return Character.toUpperCase(words.charAt(0)) + withoutStop(words.substring(1)) + ".";
  }

  private static String withoutStop(String words) {
    String w = words.strip();
    return w.endsWith(".") ? w.substring(0, w.length() - 1) : w;
  }
}
