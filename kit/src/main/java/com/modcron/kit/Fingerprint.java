// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.lang.reflect.RecordComponent;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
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
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(salt);
      add(digest, settings);
      return digest.digest();
    } catch (NoSuchAlgorithmException | ReflectiveOperationException e) {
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
        for (Map.Entry<?, ?> e : m.entrySet()) {
          add(digest, e.getKey());
          add(digest, e.getValue());
        }
      }
      case Iterable<?> items -> {
        open(digest, 3, 0);
        for (Object item : items) {
          add(digest, item);
        }
        digest.update((byte) 4);
      }
      default -> {
        byte[] text = value.toString().getBytes(StandardCharsets.UTF_8);
        open(digest, 5, text.length);
        digest.update(text);
      }
    }
  }

  private static void open(MessageDigest digest, int kind, int length) {
    digest.update((byte) kind);
    digest.update(ByteBuffer.allocate(4).putInt(length).flip());
  }
}
