// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The working memory of one answer of unknown length while it is read: its pieces, and the array
 * they are joined in. Within the server's share it grows piece by piece. Past the share the server
 * gives memory to one holder alone, so such answers are read one at a time: the one reading has the
 * <b>turn</b>, and keeps its lease until the answer is closed; the others stand in line ({@link
 * Turns}).
 *
 * <p>A reader that waits for its turn holds no lease (while it held one, nobody could be given
 * memory alone), so what it has read is in the heap and counted by nobody. Three rules bound that:
 *
 * <ul>
 *   <li>while one waits for its turn, no other reads on past {@link #SMALL} without the turn, and a
 *       waiting one reads on only slowly, by {@link ReadOn#MOST} at most: together the waiting ones
 *       hold about one share, and that much each. One that waits for its first piece makes nobody
 *       stand back: it asks for a little of the share, so it needs others to finish;
 *   <li>the reader with the turn counts what the waiting ones hold in its own lease, again at each
 *       step and before the join;
 *   <li>a reader does not give its lease back once it has the turn. If it did, another would go on
 *       beside all it had read.
 * </ul>
 *
 * <p>The waiting readers are those of one plugin: each plugin has a kit of its own.
 */
final class AnswerMemory {
  /** What an answer may take of the share while others wait for their turn: most answers end below. */
  static final long SMALL = 1024 * 1024;

  /** What the reader with the turn asks for at a time. */
  static final long STEP = 512 * 1024;

  private static final String MORE_MEMORY =
      "give the server more memory (with the image: MODCRON_HEAP; without it: -Xmx).";

  /** What each reader that waits, for its first piece or its turn, has read. */
  private static final Map<AnswerMemory, Long> WAITING = new ConcurrentHashMap<>();

  /** How many of them wait for their turn. */
  private static final AtomicInteger FOR_TURN = new AtomicInteger();

  private static final Turns TURNS = Turns.OF_PLUGIN;

  private final NodeMemory memory;
  final MemoryLease[] lease;
  private final long[] asked;
  private final Duration limit;
  private final boolean mayWait;
  private final boolean simulating;
  private final long heap;
  private final String service;
  private final ReadOn.Pieces pieces;
  private final Duration pace;
  private final Supplier<CallFailed> stopping;

  private boolean turn;

  /** The bytes of this answer, pieces and join, that the lease covers. */
  private long covered;

  /** What reading on while it waited has added so far. */
  private long readOn;

  /** With the turn: the waiting readers' bytes that the lease covers. */
  private long others;

  /**
   * @param lease told the lease, in {@code lease[0]}; null there while waiting
   * @param asked told what each ask comes to, for the words of a refusal
   * @param mayWait false: every ask is given at once or refused (the caller holds memory itself)
   * @param heap the server's heap
   * @param pieces the answer, to read on slowly while it waits
   * @param pace how often a piece is read while it waits
   * @param stopping the failure when the node is stopped while the answer waits in line
   */
  AnswerMemory(
      NodeMemory memory,
      MemoryLease[] lease,
      long[] asked,
      Duration limit,
      boolean mayWait,
      boolean simulating,
      long heap,
      String service,
      ReadOn.Pieces pieces,
      Duration pace,
      Supplier<CallFailed> stopping) {
    this.memory = memory;
    this.lease = lease;
    this.asked = asked;
    this.limit = limit;
    this.mayWait = mayWait;
    this.simulating = simulating;
    this.heap = heap;
    this.service = service;
    this.pieces = pieces;
    this.pace = pace;
    this.stopping = stopping;
  }

  /** Makes room for the first piece, waiting for it as for any other. */
  void begin(long piece) throws IOException, CallFailed {
    long bytes = MemoryEstimate.bytes(piece);
    asked[0] = bytes;
    try {
      lease[0] = memory.reserve(bytes);
    } catch (Overloaded noRoomNow) {
      if (simulating || !mayWait) {
        throw noRoomNow;
      }
      WAITING.put(this, 0L);
      try {
        lease[0] = reserveReadingOn(false, () -> bytes);
      } finally {
        WAITING.remove(this);
      }
    }
    covered = piece;
    if (pieces.total() > covered) {
      read();
    }
  }

  /** Makes room for what has been read so far. */
  void read() throws IOException, CallFailed {
    long total = pieces.total();
    if (memory.share() > 0 && 2 * total > heap) {
      asked[0] = MemoryEstimate.bytes(2 * total);
      throw neverFits(total, null); // the pieces and the array they are joined in
    }
    if (turn) {
      countWaiting();
      if (total > covered) {
        long more = Math.max(STEP, total - covered);
        grow(more);
        covered += more;
      }
      TURNS.moved();
      return;
    }
    if (total <= covered) {
      return;
    }
    boolean standBack = mayWait && !simulating && total >= SMALL && FOR_TURN.get() > 0;
    if (standBack || !growWithinOrAlone(total)) {
      takeTurn(total + STEP);
    }
  }

  /** Makes room for the array of the whole answer, beside the pieces it is joined from. */
  void join() throws IOException, CallFailed {
    long both = 2 * pieces.total();
    if (turn) {
      countWaiting();
      if (both > covered) {
        grow(both - covered);
        covered = both;
      }
    } else if (!growWithinOrAlone(both)) {
      takeTurn(both);
    }
  }

  /**
   * Grows without the turn; past the share that succeeds only while nobody else holds memory, and
   * is the turn. False when there is no room and the reader may wait for its turn.
   */
  private boolean growWithinOrAlone(long cover) {
    long bytes = MemoryEstimate.bytes(cover - covered);
    long share = memory.share();
    boolean alone = share > 0 && lease[0].bytes() + bytes > share;
    long waiting = alone ? waitingElsewhere() : 0;
    asked[0] = lease[0].bytes() + bytes + waiting;
    try {
      lease[0].grow(bytes + waiting);
    } catch (Overloaded noRoom) {
      if (!mayWait) {
        throw noRoom;
      }
      return false;
    }
    covered = cover;
    if (alone) {
      haveTurn(lease[0]);
      others = waiting;
      countWaiting();
    }
    return true;
  }

  /** Gives the lease back and waits to be given {@code cover} bytes alone. */
  private void takeTurn(long cover) throws IOException, CallFailed {
    WAITING.put(this, pieces.total());
    FOR_TURN.incrementAndGet();
    try {
      lease[0].close();
      lease[0] = null;
      LongSupplier bytes =
          () -> {
            others = waitingElsewhere();
            // more than the share even for a small answer: within it, several would read on at
            // once, and each would soon wait again with more read
            asked[0] = Math.max(MemoryEstimate.bytes(cover), memory.share() + 1) + others;
            return asked[0];
          };
      try {
        haveTurn(simulating ? memory.reserve(bytes.getAsLong()) : reserveReadingOn(true, bytes));
      } catch (Overloaded e) {
        throw NoRoom.never(e) ? refused(e) : e;
      }
      covered = asked[0] - others;
    } finally {
      if (!turn) {
        TURNS.ended(this);
      }
      FOR_TURN.decrementAndGet();
      WAITING.remove(this);
    }
    countWaiting();
    if (pieces.total() > covered) {
      read();
    }
  }

  private void haveTurn(MemoryLease alone) {
    TURNS.took(this);
    lease[0] = new TurnLease(alone, () -> TURNS.ended(this));
    turn = true;
  }

  /**
   * Reserves as {@link #reserve}, the answer read on slowly while it waits; {@code inLine}: once
   * its turn has come.
   */
  private MemoryLease reserveReadingOn(boolean inLine, LongSupplier bytes)
      throws IOException, CallFailed {
    long before = pieces.total();
    MemoryLease given = null;
    try (ReadOn on =
        new ReadOn(
            pieces, pace, before + ReadOn.MOST - readOn, total -> WAITING.replace(this, total))) {
      boolean waited = inLine && TURNS.await(this, limit, on::failed);
      if (on.failed()) {
        on.finish(); // the lost connection is why it ends, not the memory
      }
      try {
        given = reserve(memory, bytes.getAsLong(), limit, service, on, waited);
      } catch (Overloaded e) {
        if (on.failed()) {
          on.finish();
        }
        throw e;
      }
      on.finish();
      readOn += pieces.total() - before;
      MemoryLease mine = given;
      given = null;
      return mine;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw stopping.get();
    } finally {
      if (given != null) {
        given.close();
      }
    }
  }

  /** Counts what the waiting readers have read since it was last counted. */
  private void countWaiting() {
    long more = waitingElsewhere() - others;
    if (more > 0) {
      others += more;
      grow(more);
    }
  }

  /** Grows with the turn: nobody else holds memory, so a wait can only be for the heap. */
  private void grow(long more) {
    asked[0] = lease[0].bytes() + more;
    try {
      if (mayWait && !simulating) {
        lease[0].grow(more, limit);
      } else {
        lease[0].grow(more);
      }
    } catch (Overloaded e) {
      throw refused(e);
    }
  }

  private long waitingElsewhere() {
    long sum = 0;
    for (Map.Entry<AnswerMemory, Long> e : WAITING.entrySet()) {
      if (e.getKey() != this) {
        sum += e.getValue();
      }
    }
    return sum;
  }

  /**
   * Reserves, waiting for {@code limit}, and again for as long as another large answer is being
   * read meanwhile: that one ends or stops, but may take longer than one time limit.
   *
   * @param on reads on meanwhile; once that has failed, the wait is not begun again; null: nothing
   * @param waited whether it has waited for another large answer already, for the words
   */
  static MemoryLease reserve(
      NodeMemory memory, long bytes, Duration limit, String service, ReadOn on, boolean waited) {
    boolean waitedForAnother = waited;
    while (true) {
      long steps = TURNS.steps();
      long began = System.nanoTime();
      try {
        return memory.reserve(bytes, limit);
      } catch (Overloaded e) {
        boolean another = TURNS.steps() != steps;
        waitedForAnother |= another;
        // refused before the limit: waiting cannot help, or the node's own time is up
        boolean whole = System.nanoTime() - began >= limit.toNanos();
        if (whole && another && (on == null || !on.failed())) {
          continue;
        }
        if (waitedForAnother && !NoRoom.never(e)) {
          throw NoRoom.refusal(
              "The answer from "
                  + service
                  + " waited for another large answer to be read, and there was still no working"
                  + " memory for it: "
                  + NoRoom.fact(e),
              NoRoom.advice(e),
              false);
        }
        throw e;
      }
    }
  }

  /** The refusal in words that say why. */
  private Overloaded refused(Overloaded e) {
    long read = pieces.total();
    if (others > 0) {
      return NoRoom.refusal(
          "The answer from "
              + service
              + " does not fit in the working memory now: "
              + KitHttp.size(read)
              + " of it has been read, and other large answers that wait for their turn hold "
              + KitHttp.size(others)
              + ".",
          "Try again when they have been read, or " + MORE_MEMORY,
          false);
    }
    return NoRoom.never(e) ? neverFits(read, e) : e;
  }

  private Overloaded neverFits(long read, Overloaded cause) {
    Overloaded e =
        NoRoom.refusal(
            "The answer from "
                + service
                + " can never fit in this server's memory: "
                + KitHttp.size(read)
                + " of it has been read, and reading it whole takes twice its size, more than this"
                + " server can ever give one node (the server's memory is "
                + KitHttp.size(heap)
                + ", and the server needs part of that itself).",
            "Ask for a smaller answer, or " + MORE_MEMORY,
            true);
    if (cause != null) {
      e.initCause(cause);
    }
    return e;
  }
}
