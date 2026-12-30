// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.lang.reflect.Array;
import java.lang.reflect.RecordComponent;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Tells whether two sets of settings are the same without keeping either: a salted SHA-256 of a
 * record's fields. The salt is new for each instance and kept nowhere else, so a fingerprint means
 * nothing outside it. It is made from secrets all the same: never write it to a log, an alarm, an
 * error or node context.
 */
final class Fingerprint {
  private final byte[] salt = new byte[16];

  Fingerprint() {
    new SecureRandom().nextBytes(salt);
  }

  /** The fingerprint of these settings. */
  byte[] of(Record settings) {
    try {
      MessageDigest digest = sha256();
      digest.update(salt);
      add(digest, settings);
      return digest.digest();
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("The settings cannot be compared", e);
    }
  }

  /** Each value with its kind and length before it, so no two sets of values read the same. */
  private static void add(MessageDigest digest, Object value) throws ReflectiveOperationException {
    switch (value) {
      case null -> digest.update((byte) 0);
      case Record r -> {
        RecordComponent[] fields = r.getClass().getRecordComponents();
        open(digest, 1, fields.length);
        for (RecordComponent f : fields) {
          f.getAccessor().setAccessible(true);
          add(digest, f.getAccessor().invoke(r));
        }
      }
      case Map<?, ?> m -> {
        open(digest, 2, m.size());
        // sorted, as equal maps may list their entries in another order
        List<byte[]> entries = new ArrayList<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
          MessageDigest one = sha256();
          add(one, e.getKey());
          add(one, e.getValue());
          entries.add(one.digest());
        }
        entries.sort(Arrays::compare);
        entries.forEach(digest::update);
      }
      case Iterable<?> items -> {
        open(digest, 3, 0);
        for (Object item : items) {
          add(digest, item);
        }
        digest.update((byte) 4);
      }
      default -> {
        if (value.getClass().isArray()) {
          int length = Array.getLength(value);
          open(digest, 6, length);
          for (int i = 0; i < length; i++) {
            add(digest, Array.get(value, i));
          }
          return;
        }
        if (value.getClass().getMethod("toString").getDeclaringClass() == Object.class) {
          // its words differ from one reading to the next, which would look like a change
          throw new IllegalStateException("A " + value.getClass() + " cannot be compared");
        }
        byte[] text = value.toString().getBytes(StandardCharsets.UTF_8);
        open(digest, 5, text.length);
        digest.update(text);
      }
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e); // every Java has it
    }
  }

  private static void open(MessageDigest digest, int kind, int length) {
    digest.update((byte) kind);
    digest.update(ByteBuffer.allocate(4).putInt(length).flip());
  }
}
