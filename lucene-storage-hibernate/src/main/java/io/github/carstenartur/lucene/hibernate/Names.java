/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.hibernate;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

/** Round-trip UTF-16 code units even on databases with case- or accent-insensitive collations. */
final class Names {
  private Names() {}

  private static byte[] bytes(String name) {
    byte[] bytes = new byte[Math.multiplyExact(2, name.length())];
    ByteBuffer.wrap(bytes).asCharBuffer().put(name);
    return bytes;
  }

  static String key(String name) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(name)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  static String encode(String name) {
    if (name.length() > 1499) {
      throw new IllegalArgumentException("File name exceeds 1499 UTF-16 code units");
    }
    // A nonempty prefix also preserves the empty name on Oracle.
    return "." + Base64.getEncoder().withoutPadding().encodeToString(bytes(name));
  }

  static String decode(String encoded) {
    return ByteBuffer.wrap(Base64.getDecoder().decode(encoded.substring(1))).asCharBuffer().toString();
  }
}
