// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The secret values a client knows (passwords, keys, tokens, a token in the base address) and the
 * blanking of them in every text the kit writes: an error, a log line, an error answer it passes
 * on. Each value is also blanked as it appears percent-encoded and in Base64, the ways a secret
 * travels in an address or a Basic sign-in. The engine blanks known secrets in log lines too; this
 * covers the texts the engine never sees, such as an error's words in a message.
 */
final class Secrets {
  static final String BLANK = "*****";

  /** Values shorter than this are not blanked: "a" would blank every word. */
  static final int SHORTEST = 4;

  private final List<String> values;

  private Secrets(List<String> values) {
    this.values = values;
  }

  static Secrets of(Set<String> secrets) {
    Set<String> all = new LinkedHashSet<>();
    for (String s : secrets) {
      if (s == null || s.length() < SHORTEST) {
        continue;
      }
      all.add(s);
      all.add(URLEncoder.encode(s, StandardCharsets.UTF_8));
      all.add(URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"));
      all.add(Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)));
    }
    List<String> sorted = new ArrayList<>(all);
    // The longest first, so a secret that contains another is blanked whole.
    sorted.sort(Comparator.comparingInt(String::length).reversed());
    return new Secrets(List.copyOf(sorted));
  }

  /** The same secrets and these too. */
  Secrets and(Set<String> more) {
    if (more.isEmpty()) {
      return this;
    }
    Set<String> all = new LinkedHashSet<>(values);
    all.addAll(more);
    return of(all);
  }

  /** The text with every known secret blanked; null stays null. */
  String scrub(String text) {
    if (text == null || values.isEmpty()) {
      return text;
    }
    String t = text;
    for (String v : values) {
      if (t.contains(v)) {
        t = t.replace(v, BLANK);
      }
    }
    return t;
  }
}
