// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.io.IOException;
import java.time.Duration;
import java.util.function.LongConsumer;

/**
 * Reads on slowly in an answer while its reader waits for memory. Many services drop a connection
 * nobody reads from, and a call that may have been carried out is not sent again, so its answer
 * would be lost. What is read here is counted by no lease until the wait ends, so it is bounded
 * ({@link #MOST}) and told to {@code read}, for the reader that has the turn to count. Figures and
 * what else was considered: docs/notes/large-answers.md.
 */
final class ReadOn implements AutoCloseable {
  /** How often it reads. */
  static final Duration PACE = Duration.ofSeconds(5);

  /**
   * How many pieces it reads each time. One is too few: a receiver whose buffer is full tells the
   * sender to go on only once a good part of it is free again, so for a while nothing seems to be
   * read.
   */
  static final int AT_ONCE = 2;

  /** The most one answer is read on by, over all its waits; after that it waits unread. */
  static final long MOST = 4L * 1024 * 1024;

  /** An answer's pieces as they are read, by one thread at a time. */
  interface Pieces {
    /** Reads the next piece, if there is one. */
    void next() throws IOException, CallFailed;

    /** What has been read. */
    long total();

    /** Whether the answer has been read to its end. */
    boolean ended();
  }

  private final Pieces pieces;
  private final Duration pace;
  private final long until;
  private final LongConsumer read;
  /** Ends by itself once it has read as far as it may. */
  final Thread thread;
  private boolean stopped; // guarded by this
  private volatile Throwable failure;

  /**
   * Begins.
   *
   * @param until reads no further than about this many bytes in all
   * @param read told the bytes read in all after each piece, not after {@link #close} or {@link
   *     #finish}
   */
  ReadOn(Pieces pieces, Duration pace, long until, LongConsumer read) {
    this.pieces = pieces;
    this.pace = pace;
    this.until = until;
    this.read = read;
    this.thread = Thread.ofVirtual().name("modcron-kit-read-on").start(this::run);
  }

  private void run() {
    try {
      while (more() && !stoppedWithin(pace)) {
        readSome();
      }
    } catch (InterruptedException e) {
      // nobody interrupts it; were it so, the answer waits unread
    } catch (IOException | CallFailed | RuntimeException e) {
      failure = e;
    }
  }

  private boolean more() {
    return pieces.total() < until && !pieces.ended();
  }

  /** Reads what is read at a time, less when it is stopped or may read no further. */
  void readSome() throws IOException, CallFailed {
    for (int i = 0; i < AT_ONCE && more(); i++) {
      pieces.next();
      synchronized (this) {
        if (stopped) {
          return;
        }
        read.accept(pieces.total());
      }
    }
  }

  private synchronized boolean stoppedWithin(Duration d) throws InterruptedException {
    long end = System.nanoTime() + d.toNanos();
    while (!stopped) {
      long left = end - System.nanoTime();
      if (left <= 0) {
        return false;
      }
      wait(left / 1_000_000 + 1);
    }
    return true;
  }

  /** Whether reading on failed: the connection is gone, so waiting on is of no use. */
  boolean failed() {
    return failure != null;
  }

  /**
   * Ends the reading on, after the piece now being read (its own time limit bounds that), so the
   * caller can read on itself.
   *
   * @throws IOException if reading failed, as the caller's own read would have
   */
  void finish() throws IOException, CallFailed {
    close();
    try {
      thread.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted while its answer was read", e);
    }
    switch (failure) {
      case null -> {}
      case IOException e -> throw e;
      case CallFailed e -> throw e;
      case RuntimeException e -> throw e;
      default -> throw new IllegalStateException(failure);
    }
  }

  /**
   * Ends it without waiting for a piece now being read: for a caller that gives the answer up and
   * closes the connection.
   */
  @Override
  public synchronized void close() {
    stopped = true;
    notifyAll();
  }
}
