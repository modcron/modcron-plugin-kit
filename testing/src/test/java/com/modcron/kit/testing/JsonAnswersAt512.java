// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.kit.testing.FakeService.Answer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * JSON answers on a server of a 512 MB heap, the smallest Modcron is proven on: the fake service
 * runs in this JVM, the server ({@link JsonAnswersChild}) in a JVM of its own with the options the
 * image gives a server of that heap (G1). As a {@code main}, prints one row per case and run:
 * the exit code, what was delivered, the words.
 *
 * <p>Arguments of {@code main}: the cases ({@code shape:bytes:pollers[:tree]}, comma-separated)
 * and the runs of each.
 */
public final class JsonAnswersAt512 {

  /** The exit code of a JVM that ran out of memory with {@code -XX:+ExitOnOutOfMemoryError}. */
  static final int OUT_OF_MEMORY = 3;

  private JsonAnswersAt512() {}

  /** What one run did: its exit code, the items sent, the words of each refusal, all it wrote. */
  record Run(int exit, int sent, List<String> words, String output) {
    boolean outOfMemory() {
      return exit == OUT_OF_MEMORY || output.contains("OutOfMemoryError");
    }
  }

  /**
   * A JSON body of exactly {@code bytes} bytes of this shape (padded with spaces at the end); a
   * shape {@code led-<shape>} is that shape after one vertical tab, which the kit's mapper refuses.
   */
  static String body(String shape, int bytes) {
    if (shape.startsWith("led-")) {
      return "\u000B" + body(shape.substring(4), bytes - 1);
    }
    StringBuilder b = new StringBuilder(bytes);
    if (shape.equals("text")) {
      b.append("{\"text\":\"");
      b.append("x".repeat(bytes - 11));
      b.append("\"}");
      return b.toString();
    }
    String element =
        switch (shape) {
          case "tiny" -> "{\"a\":1}";
          case "numbers" -> "1";
          case "strings" -> "\"ab\"";
          case "records" -> "{\"id\":123456,\"name\":\"abcdef\",\"on\":true}";
          case "nested" -> "{\"a\":{\"b\":[1,{\"c\":null}]}}";
          default -> throw new IllegalArgumentException(shape);
        };
    b.append('[').append(element);
    while (b.length() + 1 + element.length() + 1 <= bytes) {
      b.append(',').append(element);
    }
    while (b.length() + 1 < bytes) {
      b.append(' ');
    }
    b.append(']');
    return b.toString();
  }

  /**
   * {@code pollers} pollers on one server of 512 MB, each reading this answer once and parsing it;
   * {@code sendTree}: each sends the parsed tree on as its item (else a few figures about it).
   */
  static Run run(String shape, int bytes, int pollers, boolean sendTree, int waitSeconds)
      throws Exception {
    String json = body(shape, bytes);
    return run(Answer.json(json), pollers, sendTree, waitSeconds);
  }

  /** The same with this answer. */
  static Run run(Answer answer, int pollers, boolean sendTree, int waitSeconds) throws Exception {
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    try (FakeService fake = FakeService.start()) {
      for (int i = 1; i <= pollers; i++) {
        fake.on("GET", "/f" + i, s -> answer);
      }
      List<String> cmd = new ArrayList<>(List.of(java));
      cmd.addAll(Heap512.OPTIONS);
      cmd.addAll(
          List.of(
              "-cp",
              System.getProperty("java.class.path"),
              JsonAnswersChild.class.getName(),
              fake.base(),
              String.valueOf(pollers),
              String.valueOf(waitSeconds),
              sendTree ? "tree" : "figures"));
      Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      byte[] all = proc.getInputStream().readAllBytes();
      boolean done = proc.waitFor(waitSeconds + 60L, TimeUnit.SECONDS);
      if (!done) proc.destroyForcibly();
      String out = new String(all, StandardCharsets.UTF_8);
      int sent = 0;
      List<String> words = new ArrayList<>();
      for (String line : out.split("\n")) {
        if (line.startsWith("Words: ")) words.add(line.substring(7));
        if (line.startsWith("Sent: ")) sent = Integer.parseInt(line.substring(6).split(" ")[0]);
      }
      return new Run(done ? proc.exitValue() : -1, sent, words, out);
    }
  }

  public static void main(String[] args) throws Exception {
    int runs = Integer.parseInt(args[1]);
    for (String c : args[0].split(",")) {
      String[] p = c.split(":");
      boolean sendTree = p.length > 3 && p[3].equals("tree");
      for (int n = 1; n <= runs; n++) {
        long t0 = System.nanoTime();
        Run r = run(p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2]), sendTree, 90);
        System.out.printf(
            "ROW %s %s B x%s%s run %d: exit %d%s, sent %d of %s, %d ms, words: %s%n",
            p[0], p[1], p[2], sendTree ? " sent on" : "", n, r.exit(),
            r.outOfMemory() ? " (OOM)" : "", r.sent(), p[2], (System.nanoTime() - t0) / 1_000_000,
            r.words().isEmpty() ? "-" : String.join(" | ", r.words()));
        if ((r.exit() != 0 && r.exit() != 1) || System.getenv("VERBOSE") != null) {
          System.out.println("---- output of that run:\n" + r.output() + "\n----");
        }
      }
    }
  }
}
