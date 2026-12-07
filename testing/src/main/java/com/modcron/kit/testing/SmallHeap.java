// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs a limit test in a JVM of its own with a small heap, as the smallest server Modcron is made
 * for: {@code -Xmx128m -XX:+ExitOnOutOfMemoryError}, so running out of memory ends that JVM at once
 * (exit code 3) instead of leaving a test half broken. The class given has a {@code main} that does
 * the work (two pollers fed answers at the cap, say) and returns normally when all went well; it
 * runs on this test's class path.
 *
 * <pre>{@code
 * SmallHeap.Result r = SmallHeap.run(TwoPollersAtTheCap.class);
 * assertThat(r.exitCode()).as(r.output()).isZero();
 * }</pre>
 */
public final class SmallHeap {
  /** The heap of the smallest server Modcron is made for. */
  public static final String HEAP = "-Xmx128m";

  /** The exit code of a JVM that ran out of memory with {@code -XX:+ExitOnOutOfMemoryError}. */
  public static final int OUT_OF_MEMORY = 3;

  private SmallHeap() {}

  /** What the forked JVM did: its exit code and everything it wrote. */
  public record Result(int exitCode, String output) {
    /** Whether it ran out of memory. */
    public boolean outOfMemory() {
      return exitCode == OUT_OF_MEMORY || output.contains("java.lang.OutOfMemoryError");
    }
  }

  /** Runs {@code main} with a 128 MB heap, at most 5 minutes. */
  public static Result run(Class<?> main, String... args) throws IOException, InterruptedException {
    return run(HEAP, 300, main, args);
  }

  /** Runs {@code main} with this heap option (such as {@code -Xmx96m}), at most this long. */
  public static Result run(String heap, long timeoutSeconds, Class<?> main, String... args)
      throws IOException, InterruptedException {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add(heap);
    command.add("-XX:+ExitOnOutOfMemoryError");
    // Proxy sign-in on a tunnel, as the server and the harness have it.
    command.add("-Djdk.http.auth.tunneling.disabledSchemes=none");
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(main.getName());
    command.addAll(List.of(args));
    Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
    StringBuilder out = new StringBuilder();
    Thread reader =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    out.append(
                        new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                  } catch (IOException e) {
                    out.append("(reading its output failed: ").append(e).append(')');
                  }
                });
    if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      p.waitFor();
      reader.join(5000);
      return new Result(-1, out + "\n(stopped after " + timeoutSeconds + " s)");
    }
    reader.join(5000);
    return new Result(p.exitValue(), out.toString());
  }
}
