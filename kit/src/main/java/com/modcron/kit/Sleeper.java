// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.time.Duration;

/**
 * How the kit waits between two tries of a call. It must be a wait that a stop ends at once: in a
 * processing node that is {@code host::sleep} (the engine ends it with {@code WaitCancelled} on a
 * reset, deploy or stop, and it does not count towards the time limit per message); in a trigger,
 * which has no {@code host.sleep}, it is the trigger's own wait that {@code stop()} ends ({@code
 * PollingTrigger.waits()}). The kit never sleeps on its own.
 */
@FunctionalInterface
public interface Sleeper {
  /**
   * Waits for this long, or less if the wait is ended.
   *
   * @throws InterruptedException if the wait was ended because the node is stopping
   */
  void sleep(Duration time) throws InterruptedException;
}
