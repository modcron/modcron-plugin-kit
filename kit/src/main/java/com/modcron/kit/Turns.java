// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * The line of this plugin's readers of large answers. The next one asks the server for memory only
 * once the turn before it has ended, and a short pause after that. Asking earlier, it would be given
 * the room the moment it is free, as the server holds smaller requests back for a large one that
 * has waited longer: other nodes would get no working memory until the whole line had been read.
 *
 * <p>The wait ends by an interrupt, which is how a trigger's stop, a reset and the end of a node's
 * stop wait reach a thread. It is not a wait of the node's host: a message whose node is stopped
 * in one of those is handled again later, which would send a call again that has been sent.
 */
final class Turns {
  /** The pause after a turn, as a part of its length: what a line costs its own readers. */
  static final int PAUSE = 5;

  static final Turns OF_PLUGIN = new Turns(System::nanoTime);

  private static final long LOOK_NANOS = 200_000_000L;

  private final LongSupplier clock;

  // all guarded by this
  private final ArrayDeque<Object> line = new ArrayDeque<>();
  private Object holder;
  private long began;
  private boolean pausing;
  private long pauseEnds;
  private long steps;

  Turns(LongSupplier clock) {
    this.clock = clock;
  }

  /**
   * Waits until it is {@code me}'s turn to ask for memory. When nothing in the line has moved for
   * {@code limit}, it goes on all the same: whoever had the turn stalls, and the server will refuse
   * this one, or has left without ending it (its answer was not closed).
   *
   * @param lost whether waiting has become useless
   * @return whether another reader had the turn meanwhile
   */
  boolean await(Object me, Duration limit, BooleanSupplier lost) throws InterruptedException {
    synchronized (this) {
      boolean another = false;
      line.add(me);
      try {
        long seen = steps;
        long since = clock.getAsLong();
        while (true) {
          another |= holder != null;
          long left = left(me);
          if (steps != seen) {
            seen = steps;
            since = clock.getAsLong();
          }
          if (left <= 0 || lost.getAsBoolean() || clock.getAsLong() - since >= limit.toNanos()) {
            took(me);
            return another;
          }
          wait(Math.max(1, Math.min(left, LOOK_NANOS) / 1_000_000));
        }
      } finally {
        line.remove(me);
        notifyAll();
      }
    }
  }

  /** How long {@code me}, in the line, has to wait at least; 0: it may ask now. */
  synchronized long left(Object me) {
    if (holder != null || line.peek() != me) {
      return LOOK_NANOS;
    }
    return pausing ? Math.max(0, pauseEnds - clock.getAsLong()) : 0;
  }

  /** {@code reader} has the turn from now. */
  synchronized void took(Object reader) {
    holder = reader;
    began = clock.getAsLong();
  }

  /** {@code reader} has given its memory back; nothing if it had not the turn. */
  synchronized void ended(Object reader) {
    if (holder != reader) {
      return;
    }
    holder = null;
    long now = clock.getAsLong();
    pausing = true;
    pauseEnds = now + (now - began) / PAUSE;
    steps++;
    notifyAll();
  }

  /** The reader with the turn has read on. */
  synchronized void moved() {
    steps++;
  }

  /** Counts what moves: while it changes, the line goes on. */
  synchronized long steps() {
    return steps;
  }
}
