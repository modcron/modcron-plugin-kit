// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;

/**
 * Run by {@link SmallHeapJvmOptionsTest} in a JVM of its own: prints the names of the collectors
 * this JVM runs (one {@code gc:} line each) and the options it was started with (one {@code arg:}
 * line each).
 */
public final class ReportJvm {
  private ReportJvm() {}

  public static void main(String[] args) {
    for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans())
      System.out.println("gc: " + b.getName());
    for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments())
      System.out.println("arg: " + a);
  }
}
