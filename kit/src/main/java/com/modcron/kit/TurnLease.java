// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.Attachment;
import com.modcron.node.MemoryLease;
import java.time.Duration;

/** The lease of a reader that has the turn: the turn ends as the memory goes back, not before. */
final class TurnLease implements MemoryLease {
  private final MemoryLease lease;
  private final Runnable ended;

  TurnLease(MemoryLease lease, Runnable ended) {
    this.lease = lease;
    this.ended = ended;
  }

  @Override
  public long bytes() {
    return lease.bytes();
  }

  @Override
  public void grow(long more) {
    lease.grow(more);
  }

  @Override
  public void grow(long more, Duration wait) {
    lease.grow(more, wait);
  }

  @Override
  public Attachment attachment(String name, String contentType, byte[] bytes) {
    return lease.attachment(name, contentType, bytes);
  }

  @Override
  public void close() {
    lease.close();
    ended.run();
  }
}
