// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;

/**
 * Where a client gets the access token it signs each call with ({@code Authorization: Bearer}).
 * Asked before every try, so a token the server refreshed meanwhile is used.
 */
@FunctionalInterface
public interface Tokens {
  /**
   * The current token.
   *
   * @throws NeedsSigningIn when the service needs a person to sign it in again
   * @throws NodeError when no token can be had now
   */
  String token() throws NodeError;

  /** The service refused this token (401): the next {@link #token()} should give a fresh one. */
  default void refused(String token) {}

  /**
   * The server's token for a service ({@code host.accessToken(service)}). {@link NeedsSigningIn}
   * passes as it is; any other failure to get a token (the provider's token address could not be
   * reached) becomes an outage, {@link CallFailed.Kind#UNREACHABLE}, as it usually passes by
   * itself.
   */
  static Tokens of(NodeHost<?> host, String service) {
    return () -> {
      try {
        return host.accessToken(service);
      } catch (NeedsSigningIn e) {
        throw e;
      } catch (NodeError e) {
        throw new CallFailed(
            CallFailed.Kind.UNREACHABLE,
            "Could not get a token for the service '" + service + "' now: " + e.getMessage(),
            0,
            null,
            false,
            "",
            e);
      }
    };
  }
}
