// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;

/**
 * An answer's body with an idle limit: it ends only when a read has waited for a byte for the whole
 * limit, so a long download that keeps moving is never cut by the time limit that bounds the
 * answer's start. Only the time blocked inside a read counts, never the time between reads (the
 * kit may wait for working memory then): that is our own wait, not the remote going silent. A read
 * that stalls is ended by closing the body (a blocked read cannot be timed otherwise); the read
 * then fails saying so.
 */
final class IdleBody extends FilterInputStream {
  private final Duration idle;
  private final Thread watchdog;
  /** When the read now blocked began (nanoTime, never 0); 0 while no read is waiting. */
  private volatile long blockedSince;
  private volatile boolean stalled;

  IdleBody(InputStream in, Duration idle) {
    super(in);
    this.idle = idle;
    this.watchdog =
        Thread.ofVirtual()
            .unstarted(
                () -> {
                  try {
                    long poll = Math.max(10_000_000L, Math.min(200_000_000L, idle.toNanos() / 10));
                    while (true) {
                      long since = blockedSince;
                      long left = since == 0 ? poll : idle.toNanos() - (System.nanoTime() - since);
                      if (since != 0 && left <= 0 && blockedSince == since) {
                        stalled = true; // this very read has waited for a byte for the whole limit
                        try {
                          in.close();
                        } catch (IOException e) {
                          // closing to end the read
                        }
                        return;
                      }
                      Thread.sleep(Duration.ofNanos(Math.max(1_000_000L, Math.min(left, poll))));
                    }
                  } catch (InterruptedException e) {
                    // the body is done
                  }
                });
    watchdog.start();
  }

  /** Whether the body was closed for being idle. */
  boolean stalled() {
    return stalled;
  }

  Duration idleLimit() {
    return idle;
  }

  private IOException said(IOException e) {
    return stalled
        ? new java.net.http.HttpTimeoutException(
            "no more of the answer came for " + KitHttp.words(idle))
        : e;
  }

  @Override
  public int read() throws IOException {
    blockedSince = Math.max(1, System.nanoTime());
    try {
      return super.read();
    } catch (IOException e) {
      throw said(e);
    } finally {
      blockedSince = 0;
    }
  }

  @Override
  public int read(byte[] b, int off, int len) throws IOException {
    blockedSince = Math.max(1, System.nanoTime());
    try {
      return super.read(b, off, len);
    } catch (IOException e) {
      throw said(e);
    } finally {
      blockedSince = 0;
    }
  }

  @Override
  public void close() throws IOException {
    watchdog.interrupt();
    super.close();
  }
}
