// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

/**
 * What a client does before every try of a call, the first and each one sent again: a service's own
 * rate limit, for instance, where a try must take its turn however many times a call is repeated.
 * It waits as {@link Sleeper} does: a wait that a stop ends at once.
 */
@FunctionalInterface
public interface BeforeTry {
  /**
   * Runs before a try is sent.
   *
   * @param request the call being made
   * @param attempt which try this is, from 1
   * @throws InterruptedException if the wait was ended because the node is stopping
   */
  void before(KitRequest request, int attempt) throws InterruptedException;
}
