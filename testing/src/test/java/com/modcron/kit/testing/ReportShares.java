// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.engine.HeapShares;
import java.util.Map;

/**
 * Run by {@link SmallServerSharesTest} in a JVM of its own: prints the connections share of a
 * {@link SmallServer} and, beside it, the share a server works out for the same heap with {@code
 * HeapShares}, as the server asks the JVM for it.
 */
public final class ReportShares {
  private ReportShares() {}

  public static void main(String[] args) {
    try (SmallServer server = SmallServer.start()) {
      HeapShares serverShares =
          HeapShares.of(
              Runtime.getRuntime().maxMemory(),
              HeapShares.askedHeap(),
              1,
              0,
              0,
              false,
              Map.of());
      System.out.println("small server connections: " + server.connectionsBytes());
      System.out.println(
          "server connections: " + serverShares.bytes(HeapShares.Share.CONNECTIONS));
      System.out.println("small server work: " + server.workBytes());
      System.out.println("server work: " + serverShares.workBytes(null));
      System.out.println("heap: " + Runtime.getRuntime().maxMemory());
    }
  }
}
