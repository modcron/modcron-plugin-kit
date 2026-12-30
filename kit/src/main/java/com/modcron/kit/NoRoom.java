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
  private static final Method NEVER = find();

  private static Method find() {
    try {
      return Overloaded.class.getMethod("never");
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

  /** A refusal that no wait can mend, said as such to a server that can be told. */
  static Overloaded neverOverloaded(String words) {
    try {
      return Overloaded.class
          .getConstructor(String.class, String.class, String.class, boolean.class)
          .newInstance(words, words, "", true);
    } catch (ReflectiveOperationException older) {
      return new Overloaded(words);
    }
  }
}
