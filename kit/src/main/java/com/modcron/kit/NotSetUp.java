// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.NodeError;

/**
 * The service the node uses has not been given what it needs yet (a token, a key, a secret): that
 * is waiting for a person, not a failure. A {@link PollingTrigger} that gets one from its poll
 * puts these words as they are in the node's status (no alarm, no event), waits with a growing pause
 * (at most {@link PollingTrigger#MAX_NOT_SET_UP_WAIT}) and never counts it towards giving up. The
 * status is cleared at the first poll that works. The words say what is missing and where it comes from
 * ("Telegram is not set up yet: the bot service 'My bot' needs its bot token."); never a class name.
 */
public class NotSetUp extends NodeError {
  private static final long serialVersionUID = 1L;

  /** @param words what is missing, in a sentence of its own (a status line is cut at 120 characters) */
  public NotSetUp(String words) {
    super(words);
  }
}
