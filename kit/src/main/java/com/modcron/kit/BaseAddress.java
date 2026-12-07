// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * A service's base address, such as {@code https://api.example.com/v1}, and the rule that every
 * call stays under it: the same scheme, host and port, a path under the base path, no {@code ..} or
 * {@code .} segment (also percent-encoded), no encoded slash or backslash ({@code %2f}, {@code
 * %5c}) or literal backslash, which a proxy or server could turn into a separator, and no user
 * info. Credentials only ever go to the service itself, so this is checked before every try.
 */
public final class BaseAddress {
  private final String base;
  private final String scheme;
  private final String host;
  private final int port;
  private final String path;

  private BaseAddress(String base, String scheme, String host, int port, String path) {
    this.base = base;
    this.scheme = scheme;
    this.host = host;
    this.port = port;
    this.path = path;
  }

  /**
   * Parses a base address: http or https, a host, no user info, no query and no fragment; trailing
   * slashes are dropped.
   *
   * @throws IllegalArgumentException in words if it is not one
   */
  public static BaseAddress of(String address) {
    if (address == null || address.isBlank()) {
      throw new IllegalArgumentException("The base address is empty");
    }
    String b = address.strip();
    while (b.endsWith("/")) {
      b = b.substring(0, b.length() - 1);
    }
    URI u;
    try {
      u = new URI(b);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("The base address is not valid: " + e.getReason());
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
    if (!(scheme.equals("http") || scheme.equals("https")) || u.getHost() == null) {
      throw new IllegalArgumentException("The base address must start with http:// or https://");
    }
    if (u.getRawUserInfo() != null) {
      throw new IllegalArgumentException(
          "The base address holds a user or password: give them as sign-in settings instead");
    }
    if (u.getRawQuery() != null || u.getRawFragment() != null) {
      throw new IllegalArgumentException("The base address has no place for a query or a #");
    }
    String p = u.getRawPath() == null ? "" : u.getRawPath();
    if (!cleanPath(p)) {
      throw new IllegalArgumentException(
          "The base address's path has a '.' or '..' segment or an encoded slash");
    }
    return new BaseAddress(b, scheme, u.getHost().toLowerCase(Locale.ROOT), port(u), p);
  }

  /** The base address as given, without trailing slashes. */
  @Override
  public String toString() {
    return base;
  }

  /** scheme://host:port, the default port filled in. */
  public String origin() {
    return scheme + "://" + host + ":" + port;
  }

  /**
   * Whether a path, such as {@code /messages?top=10}, stays under a base address when it is put
   * after it: it starts with a single {@code /}, holds no scheme and no {@code #}, and its part
   * before the query has no encoded slash or backslash, no backslash, and no {@code .} or {@code
   * ..} segment. For a node type's {@code validate}, and checked again before each call.
   */
  public static boolean staysUnder(String path) {
    if (path == null || !path.startsWith("/") || path.startsWith("//") || path.indexOf('#') >= 0) {
      return false;
    }
    int q = path.indexOf('?');
    String p = q < 0 ? path : path.substring(0, q);
    return !p.contains("://") && cleanPath(p);
  }

  /**
   * The whole address of a call: a path under the base (starting with {@code /}), or a whole
   * address the service gave (a next page's link), which must be under the base too. The query's
   * names and values are percent-encoded.
   *
   * @throws IllegalArgumentException in words if it is not under the base address
   */
  public URI resolve(String pathOrAddress, Map<String, String> query) {
    if (pathOrAddress == null) {
      throw new IllegalArgumentException("There is no path");
    }
    String full;
    if (pathOrAddress.startsWith("/")) {
      if (!staysUnder(pathOrAddress)) {
        throw new IllegalArgumentException(
            "The path must start with a single / and stay under "
                + base
                + " (no scheme, no '..', no '#', no %2f, %5c or \\)");
      }
      full = base + pathOrAddress;
    } else {
      full = pathOrAddress;
    }
    full = withQuery(full, query);
    URI u;
    try {
      u = new URI(full);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("The address is not valid: " + e.getReason());
    }
    check(u);
    return u;
  }

  /**
   * Checks a whole address: no user info, the base's scheme, host and port, and a path under the
   * base path with no {@code .} or {@code ..} segment and no encoded slash.
   *
   * @throws IllegalArgumentException in words if it is not under the base address
   */
  public void check(URI u) {
    if (u.getRawUserInfo() != null) {
      throw new IllegalArgumentException("An address with a user or password in it is refused");
    }
    String s = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
    String h = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
    if (!s.equals(scheme) || !h.equals(host) || port(u) != port) {
      throw new IllegalArgumentException(
          "Calls go to " + origin() + " only, not to " + s + "://" + h + ":" + port(u));
    }
    String p = u.getRawPath() == null ? "" : u.getRawPath();
    if (!cleanPath(p)) {
      throw new IllegalArgumentException(
          "The address has a '.' or '..' segment or an encoded slash; calls stay under " + base);
    }
    if (!(p.equals(path) || p.startsWith(path + "/") || (path.isEmpty() && p.isEmpty()))) {
      throw new IllegalArgumentException("The address is not under " + base);
    }
  }

  private static String withQuery(String address, Map<String, String> query) {
    if (query == null || query.isEmpty()) {
      return address;
    }
    StringBuilder b = new StringBuilder(address);
    char sep = address.indexOf('?') >= 0 ? '&' : '?';
    for (Map.Entry<String, String> e : query.entrySet()) {
      if (e.getValue() == null) {
        continue;
      }
      b.append(sep).append(encode(e.getKey())).append('=').append(encode(e.getValue()));
      sep = '&';
    }
    return b.toString();
  }

  private static String encode(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
  }

  /**
   * No backslash, no encoded slash or backslash, and no {@code .} or {@code ..} segment, also
   * written with {@code %2e} or followed by a {@code ;parameter}, which some servers drop.
   */
  private static boolean cleanPath(String p) {
    String lower = p.toLowerCase(Locale.ROOT);
    if (lower.contains("%2f") || lower.contains("%5c") || p.indexOf('\\') >= 0) {
      return false;
    }
    for (String segment : lower.split("/", -1)) {
      int semicolon = segment.indexOf(';');
      String s = (semicolon >= 0 ? segment.substring(0, semicolon) : segment).replace("%2e", ".");
      if (s.equals(".") || s.equals("..")) {
        return false;
      }
    }
    return true;
  }

  private static int port(URI u) {
    if (u.getPort() >= 0) {
      return u.getPort();
    }
    return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
  }
}
