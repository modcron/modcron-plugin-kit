// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The fixtures of the JSON tree estimate: one table of JSON texts and the figure the estimate must
 * give for each, shared by the Node API, the standard plugin and this kit so both are pinned to the same
 * numbers. A line of {@code json-tree-fixtures.txt} is {@code name TAB figure TAB text}; the text
 * may use {@code <<N*piece>>} (the piece N times), {@code <<nl>>} and {@code <<tab>>}. A figure of
 * {@code -} means no figure: the text does not read whole as JSON (the estimate gives empty).
 */
final class JsonTreeFixtures {
  private JsonTreeFixtures() {}

  /** One line of the table. */
  record Fixture(String name, long figure, String text) {
    /** The figure {@code -}: no figure, the text does not read whole as JSON. */
    static final long NONE = -1;

    /** Whether the table says this text gives no figure. */
    boolean none() {
      return figure == NONE;
    }

    @Override
    public String toString() {
      return name;
    }
  }

  static final String FILE = "json-tree-fixtures.txt";

  /** The table as it is on file, with the figures written there. */
  static List<Fixture> read() throws IOException {
    try (InputStream in = JsonTreeFixtures.class.getResourceAsStream(FILE)) {
      if (in == null) throw new IOException(FILE + " not found");
      return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  static List<Fixture> parse(String table) {
    List<Fixture> all = new ArrayList<>();
    for (String line : table.split("\n", -1)) {
      if (line.isBlank() || line.startsWith("#")) continue;
      String[] f = line.split("\t", 3);
      String figure = f[1].strip();
      long n = figure.equals("-") ? Fixture.NONE : Long.parseLong(figure);
      all.add(new Fixture(f[0], n, expand(f.length > 2 ? f[2] : "")));
    }
    return all;
  }

  static String expand(String template) {
    StringBuilder out = new StringBuilder();
    int i = 0;
    while (i < template.length()) {
      int open = template.indexOf("<<", i);
      if (open < 0) break;
      int close = template.indexOf(">>", open);
      out.append(template, i, open);
      String body = template.substring(open + 2, close);
      int star = body.indexOf('*');
      if (body.equals("nl")) out.append('\n');
      else if (body.equals("tab")) out.append('\t');
      else out.append(body.substring(star + 1).repeat(Integer.parseInt(body.substring(0, star))));
      i = close + 2;
    }
    return out.append(template, i, template.length()).toString();
  }
}
