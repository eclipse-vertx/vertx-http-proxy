/*
 * Copyright (c) 2011-2026 Contributors to the Eclipse Foundation
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0, or the Apache License, Version 2.0
 * which is available at https://www.apache.org/licenses/LICENSE-2.0.
 *
 * SPDX-License-Identifier: EPL-2.0 OR Apache-2.0
 */
package io.vertx.httpproxy.impl;

import io.netty.util.NetUtil;
import io.vertx.core.net.SocketAddress;

import java.util.List;

/**
 * Immutable matcher for the trusted proxies of {@link io.vertx.httpproxy.ForwardedHeadersOptions}.
 * <p>
 * Entries are IP literals or CIDR ranges. They are parsed once, without any DNS lookup.
 */
public final class TrustedProxies {

  public static final TrustedProxies NONE = new TrustedProxies(new byte[0][], new int[0]);

  private final byte[][] networks;
  private final int[] prefixLengths;

  private TrustedProxies(byte[][] networks, int[] prefixLengths) {
    this.networks = networks;
    this.prefixLengths = prefixLengths;
  }

  /**
   * @param entries IP addresses or CIDR ranges, may be {@code null}
   * @throws IllegalArgumentException when an entry is not an IP literal or a valid CIDR range
   */
  public static TrustedProxies of(List<String> entries) {
    if (entries == null || entries.isEmpty()) {
      return NONE;
    }
    byte[][] networks = new byte[entries.size()][];
    int[] prefixLengths = new int[entries.size()];
    for (int i = 0; i < entries.size(); i++) {
      String entry = entries.get(i);
      if (entry == null) {
        throw new IllegalArgumentException("Invalid trusted proxy: null");
      }
      entry = entry.trim();
      int slash = entry.indexOf('/');
      byte[] address = parseAddress(slash < 0 ? entry : entry.substring(0, slash));
      if (address == null) {
        throw new IllegalArgumentException("Invalid trusted proxy, expected an IP address or a CIDR range: " + entry);
      }
      int maxPrefix = address.length * 8;
      int prefix = maxPrefix;
      if (slash >= 0) {
        try {
          prefix = Integer.parseInt(entry.substring(slash + 1));
        } catch (NumberFormatException e) {
          prefix = -1;
        }
        if (prefix < 0 || prefix > maxPrefix) {
          throw new IllegalArgumentException("Invalid CIDR prefix length in trusted proxy: " + entry);
        }
      }
      networks[i] = address;
      prefixLengths[i] = prefix;
    }
    return new TrustedProxies(networks, prefixLengths);
  }

  public boolean isEmpty() {
    return networks.length == 0;
  }

  /**
   * @return whether the peer is trusted; {@code false} for a non-IP peer, such as a Unix domain socket
   */
  public boolean isTrusted(SocketAddress peer) {
    if (networks.length == 0 || peer == null) {
      return false;
    }
    String host = peer.hostAddress();
    if (host == null) {
      return false;
    }
    byte[] address = parseAddress(host);
    if (address == null) {
      return false;
    }
    for (int i = 0; i < networks.length; i++) {
      if (matches(networks[i], prefixLengths[i], address)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matches(byte[] network, int prefixLength, byte[] address) {
    if (network.length != address.length) {
      return false;
    }
    int fullBytes = prefixLength / 8;
    for (int i = 0; i < fullBytes; i++) {
      if (network[i] != address[i]) {
        return false;
      }
    }
    int remainingBits = prefixLength % 8;
    if (remainingBits == 0) {
      return true;
    }
    int mask = (0xFF << (8 - remainingBits)) & 0xFF;
    return (network[fullBytes] & mask) == (address[fullBytes] & mask);
  }

  /**
   * Parse an IP literal, mapping IPv4-mapped IPv6 addresses ({@code ::ffff:a.b.c.d}) to IPv4.
   *
   * @return the address bytes, or {@code null} when the value is not an IP literal
   */
  private static byte[] parseAddress(String value) {
    if (value.startsWith("[") && value.endsWith("]")) {
      value = value.substring(1, value.length() - 1);
    }
    int scope = value.indexOf('%');
    if (scope >= 0) {
      value = value.substring(0, scope);
    }
    byte[] bytes = NetUtil.createByteArrayFromIpAddressString(value);
    if (bytes != null && bytes.length == 16 && isIpv4Mapped(bytes)) {
      byte[] ipv4 = new byte[4];
      System.arraycopy(bytes, 12, ipv4, 0, 4);
      return ipv4;
    }
    return bytes;
  }

  private static boolean isIpv4Mapped(byte[] bytes) {
    for (int i = 0; i < 10; i++) {
      if (bytes[i] != 0) {
        return false;
      }
    }
    return bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF;
  }
}
