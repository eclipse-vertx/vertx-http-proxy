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
package io.vertx.tests.impl;

import io.vertx.core.net.SocketAddress;
import io.vertx.httpproxy.impl.TrustedProxies;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class TrustedProxiesTest {

  private static SocketAddress peer(String ip) {
    return SocketAddress.inetSocketAddress(12345, ip);
  }

  @Test
  public void testEmptyTrustsNobody() {
    assertTrue(TrustedProxies.of(List.of()).isEmpty());
    assertTrue(TrustedProxies.of(null).isEmpty());
    assertFalse(TrustedProxies.NONE.isTrusted(peer("127.0.0.1")));
  }

  @Test
  public void testExactIpv4() {
    TrustedProxies trusted = TrustedProxies.of(List.of("10.0.0.5"));
    assertTrue(trusted.isTrusted(peer("10.0.0.5")));
    assertFalse(trusted.isTrusted(peer("10.0.0.6")));
  }

  @Test
  public void testIpv4Cidr() {
    TrustedProxies trusted = TrustedProxies.of(List.of("10.0.0.0/8", "192.168.1.0/28"));
    assertTrue(trusted.isTrusted(peer("10.255.3.4")));
    assertFalse(trusted.isTrusted(peer("11.0.0.1")));
    assertTrue(trusted.isTrusted(peer("192.168.1.15")));
    assertFalse(trusted.isTrusted(peer("192.168.1.16")));
  }

  @Test
  public void testTrustEverything() {
    TrustedProxies trusted = TrustedProxies.of(List.of("0.0.0.0/0", "::/0"));
    assertTrue(trusted.isTrusted(peer("203.0.113.7")));
    assertTrue(trusted.isTrusted(peer("2001:db8::1")));
  }

  @Test
  public void testIpv6() {
    TrustedProxies trusted = TrustedProxies.of(List.of("::1", "fd00::/8"));
    assertTrue(trusted.isTrusted(peer("0:0:0:0:0:0:0:1")));
    assertTrue(trusted.isTrusted(peer("fd12:3456::1")));
    assertFalse(trusted.isTrusted(peer("fe80::1")));
  }

  @Test
  public void testIpv4MappedIpv6PeerMatchesIpv4Entry() {
    TrustedProxies trusted = TrustedProxies.of(List.of("10.0.0.0/8"));
    assertTrue(trusted.isTrusted(peer("::ffff:10.1.2.3")));
  }

  @Test
  public void testIpv4EntryDoesNotMatchIpv6Peer() {
    TrustedProxies trusted = TrustedProxies.of(List.of("0.0.0.0/0"));
    assertFalse(trusted.isTrusted(peer("2001:db8::1")));
  }

  @Test
  public void testUnixDomainSocketIsNotTrusted() {
    TrustedProxies trusted = TrustedProxies.of(List.of("0.0.0.0/0", "::/0"));
    assertFalse(trusted.isTrusted(SocketAddress.domainSocketAddress("/tmp/proxy.sock")));
    assertFalse(trusted.isTrusted(null));
  }

  @ParameterizedTest
  @ValueSource(strings = {
    "", "localhost", "example.com", "10.0.0.0/33", "::/129", "10.0.0.0/-1", "10.0.0.0/abc", "10.0.0.256"
  })
  public void testInvalidEntriesAreRejected(String entry) {
    assertThrows(IllegalArgumentException.class, () -> TrustedProxies.of(List.of(entry)));
  }
}
