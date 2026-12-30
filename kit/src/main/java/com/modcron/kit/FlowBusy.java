// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.HttpReply;
import com.modcron.node.Logger;
import com.modcron.node.Overloaded;
import com.modcron.node.WebSocketConnection;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * What an inbound trigger (a webhook, a WebSocket) tells its caller when the engine refuses an emit
 * because it has no room for it ({@link Overloaded}): over HTTP, 503 with {@code Retry-After: 5}
 * and the JSON error code {@code flow-busy}, so a caller can tell it from a stopped or disabled
 * trigger ("Unavailable"); over a WebSocket, a close with 1013 (try again later) or the same error
 * as a text frame. The caller is never told which node has no room (the address may be public);
 * the node log is, at most once in ten seconds per node, with a count of the refusals in between.
 * The same answer HTTP In and WebSocket In give.
 *
 * <p>Keep one per node instance:
 *
 * <pre>{@code
 * private final FlowBusy busy = new FlowBusy();
 * ...
 * try {
 *   host.emit("out", message.withReplyHandle(reply));
 * } catch (Overloaded e) {
 *   reply.send(busy.answer(host.log(), e));
 * }
 * }</pre>
 */
public final class FlowBusy {
  /** The error code callers see. */
  public static final String CODE = "flow-busy";

  /** The seconds a caller is asked to wait. */
  public static final String RETRY_AFTER_SECONDS = "5";

  /** The reason a WebSocket client is given with 1013. */
  public static final String CLOSE_REASON = "the flow is busy: try again shortly";

  /** The WebSocket close code for "try again later". */
  public static final int TRY_AGAIN_LATER = 1013;

  private static final String BODY =
      "{\"error\":{\"code\":\""
          + CODE
          + "\",\"message\":\"The flow is not taking messages now; try again later.\"}}";

  /** At most one log line in this long. */
  static final long LOG_EVERY_NANOS = TimeUnit.SECONDS.toNanos(10);

  private final LongSupplier nanos;
  private long lastLogged;
  private boolean logged;
  private int unlogged;

  public FlowBusy() {
    this(System::nanoTime);
  }

  /** With a clock of its own, for tests. */
  public FlowBusy(LongSupplier nanos) {
    this.nanos = nanos;
  }

  /** The HTTP answer: 503, {@code Retry-After: 5}, the {@code flow-busy} JSON error. */
  public static HttpReply reply() {
    return new HttpReply(
        503,
        Map.of("Content-Type", "application/json", "Retry-After", RETRY_AFTER_SECONDS),
        BODY.getBytes(StandardCharsets.UTF_8));
  }

  /** The same error as a WebSocket text frame. */
  public static String text() {
    return BODY;
  }

  /**
   * Writes the full reason as one warn line, unless one was written in the last ten seconds. Only
   * the engine's words say why: it refuses for a full or closed inbox, for want of working memory,
   * and for a message that can never fit, and one line here stands for all of them.
   */
  public void note(Logger log, Overloaded e) {
    String line;
    synchronized (this) {
      long now = nanos.getAsLong();
      if (logged && now - lastLogged < LOG_EVERY_NANOS) {
        unlogged++;
        return;
      }
      line =
          "A message was refused: "
              + Why.of(e)
              + (unlogged == 0 ? "" : " (" + unlogged + " more refused since the last line)");
      logged = true;
      lastLogged = now;
      unlogged = 0;
    }
    log.warn(line);
  }

  /** Notes it and returns the HTTP answer. */
  public HttpReply answer(Logger log, Overloaded e) {
    note(log, e);
    return reply();
  }

  /** Notes it and closes the client's connection with 1013 and {@link #CLOSE_REASON}. */
  public void close(Logger log, Overloaded e, WebSocketConnection connection) {
    note(log, e);
    connection.close(TRY_AGAIN_LATER, CLOSE_REASON);
  }
}
