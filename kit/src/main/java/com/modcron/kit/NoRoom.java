// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.Overloaded;
import java.lang.reflect.Method;

/**
 * Why an answer to a call that may have been carried out could not be read for want of working
 * memory. The server's own words are not passed on: they advise trying again, which would send the
 * call a second time. The refusal itself is the failure's cause, for a plugin that has words of its
 * own for it.
 */
final class NoRoom {
  private NoRoom() {}

  /**
   * {@code Overloaded.never()}, or null on a server whose Node API does not have it: the kit is
   * compiled against an older one than most servers run.
   */
  private static final Method NEVER = find("never");

  /** Likewise {@code Overloaded.fact()} and {@code advice()}, what happened and what to do. */
  private static final Method FACT = find("fact");

  private static final Method ADVICE = find("advice");

  private static Method find(String name) {
    try {
      return Overloaded.class.getMethod(name);
    } catch (NoSuchMethodException older) {
      return null;
    }
  }

  /**
   * The reason, for {@link CallFailed#sentWords}; {@code asked}: the bytes the refused ask would
   * have come to. An answer that gives no length may need more still.
   */
  static String toRead(Overloaded e, long asked) {
    return never(e)
        ? "reading it asked for "
            + KitHttp.size(asked)
            + " of working memory, more than this server can ever give one node"
        : "the server had no working memory free to read it";
  }

  /** Whether the server says it can never give that much; false where it cannot say. */
  static boolean never(Overloaded e) {
    try {
      return NEVER != null && (boolean) NEVER.invoke(e);
    } catch (ReflectiveOperationException cannotSay) {
      return false;
    }
  }

  /** What a refusal says to do about it; empty when it says nothing, or the server cannot tell. */
  static String advice(Overloaded e) {
    String words = words(ADVICE, e);
    return words == null ? "" : words;
  }

  /** What happened, without the advice; the whole message where the server cannot tell them apart. */
  static String fact(Overloaded e) {
    String words = words(FACT, e);
    return words == null || words.isBlank() ? Why.of(e) : words;
  }

  private static String words(Method part, Overloaded e) {
    try {
      return part == null ? null : (String) part.invoke(e);
    } catch (ReflectiveOperationException cannotSay) {
      return null;
    }
  }

  /**
   * A refusal of the kit's own, its parts said to a server that can be told; its message is both.
   *
   * @param never whether no wait can mend it
   */
  static Overloaded refusal(String fact, String advice, boolean never) {
    String message = advice.isEmpty() ? fact : fact + " " + advice;
    try {
      return Overloaded.class
          .getConstructor(String.class, String.class, String.class, boolean.class)
          .newInstance(message, fact, advice, never);
    } catch (ReflectiveOperationException older) {
      return new Overloaded(message);
    }
  }
}
