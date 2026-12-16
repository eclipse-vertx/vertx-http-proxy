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
package io.vertx.tests.proxy;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.*;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.httpproxy.ForwardedHeadersOptions;
import io.vertx.httpproxy.HttpProxy;
import io.vertx.httpproxy.ProxyOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Load test measuring the cost of forwarded headers handling, including {@code trustedProxies}.
 * <p>
 * Disabled by default, run it with:
 * <pre>
 * mvn test -Dtest=ForwardedHeadersLoadTest -Dvertx.loadTest=true
 * </pre>
 * The origin, the proxy and the load generator run in the same JVM, on loopback, so the numbers are only
 * meaningful relative to each other. Scenarios are interleaved over several rounds to limit drift (JIT, GC,
 * CPU frequency), and the median of the rounds is reported.
 * <p>
 * Options are built from JSON so that this class also compiles and runs on a branch without
 * {@code trustedProxies}, where the key is ignored: run it on both branches to compare.
 * <p>
 * Tunables: {@code -Dvertx.loadTest.requests} (per scenario and round, default 30000),
 * {@code -Dvertx.loadTest.concurrency} (default 32), {@code -Dvertx.loadTest.rounds} (default 5).
 */
@EnabledIfSystemProperty(named = "vertx.loadTest", matches = "true")
public class ForwardedHeadersLoadTest {

  private static final int ORIGIN_PORT = 8091;
  private static final int PROXY_PORT = 8090;

  private static final int REQUESTS = Integer.getInteger("vertx.loadTest.requests", 30_000);
  private static final int CONCURRENCY = Integer.getInteger("vertx.loadTest.concurrency", 32);
  private static final int ROUNDS = Integer.getInteger("vertx.loadTest.rounds", 5);
  private static final int WARMUP_REQUESTS = Integer.getInteger("vertx.loadTest.warmup", 50_000);

  /** Headers of a typical browser request. */
  private static final Map<String, String> COMMON_HEADERS = new LinkedHashMap<>();
  /** Forwarded headers forged by the client. */
  private static final Map<String, String> SPOOFED_HEADERS = new LinkedHashMap<>();

  static {
    COMMON_HEADERS.put("User-Agent",
      "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36");
    COMMON_HEADERS.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
    COMMON_HEADERS.put("Accept-Encoding", "gzip, deflate, br");
    COMMON_HEADERS.put("Accept-Language", "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7");
    COMMON_HEADERS.put("Cookie", "session=3f1a9c0e7b2d4e6f8a0b1c2d3e4f5a6b; theme=dark");
    COMMON_HEADERS.put("Cache-Control", "no-cache");
    COMMON_HEADERS.put("X-Request-Id", "5b1f3e2a-8c4d-4f6e-9a0b-1c2d3e4f5a6b");

    SPOOFED_HEADERS.put("X-Forwarded-For", "10.0.0.1");
    SPOOFED_HEADERS.put("X-Forwarded-Proto", "https");
    SPOOFED_HEADERS.put("X-Forwarded-Host", "evil.example.com");
    SPOOFED_HEADERS.put("X-Real-IP", "10.0.0.1");
  }

  /**
   * @param forwarded forwarded headers options as JSON, {@code null} to disable them
   * @param spoofed whether the client sends forged forwarded headers
   */
  static final class Scenario {
    final String name;
    final JsonObject forwarded;
    final boolean spoofed;

    Scenario(String name, JsonObject forwarded, boolean spoofed) {
      this.name = name;
      this.forwarded = forwarded;
      this.spoofed = spoofed;
    }
  }

  private static List<Scenario> scenarios() {
    JsonArray manyRanges = new JsonArray();
    for (int i = 0; i < 100; i++) {
      manyRanges.add("10." + i + ".0.0/16");
    }
    // Worst case: the peer matches the last entry
    manyRanges.add("127.0.0.0/8").add("::1");

    return List.of(
      new Scenario("forwarded headers disabled", null, true),
      new Scenario("enabled, untrusted peer, no forwarded headers", enabled(new JsonArray()), false),
      new Scenario("enabled, untrusted peer, spoofed headers", enabled(new JsonArray().add("10.0.0.0/8")), true),
      new Scenario("enabled, trusted peer (2 entries)", enabled(new JsonArray().add("127.0.0.1").add("::1")), true),
      new Scenario("enabled, trusted peer (102 entries, last matches)", enabled(manyRanges), true)
    );
  }

  private static JsonObject enabled(JsonArray trustedProxies) {
    return new JsonObject().put("enabled", true).put("trustedProxies", trustedProxies);
  }

  static final class Result {
    final double throughput;
    final double p50;
    final double p90;
    final double p99;

    Result(double throughput, double p50, double p90, double p99) {
      this.throughput = throughput;
      this.p50 = p50;
      this.p90 = p90;
      this.p99 = p99;
    }
  }

  private Vertx vertx;
  private HttpServer origin;
  private HttpClient loadClient;

  @BeforeEach
  public void setUp() {
    vertx = Vertx.vertx();
    origin = vertx.createHttpServer()
      .requestHandler(req -> req.response().end("OK"))
      .listen(ORIGIN_PORT)
      .await();
    loadClient = vertx.createHttpClient(new HttpClientOptions().setKeepAlive(true),
      new PoolOptions().setHttp1MaxSize(CONCURRENCY));
  }

  @AfterEach
  public void tearDown() {
    vertx.close().await();
  }

  @Test
  public void measureForwardedHeadersOverhead() throws IOException {
    List<Scenario> scenarios = scenarios();
    Map<Scenario, List<Result>> results = new LinkedHashMap<>();
    scenarios.forEach(s -> results.put(s, new ArrayList<>()));

    // Warm up every code path before measuring
    System.out.printf("warmup: %d requests%n", WARMUP_REQUESTS);
    for (Scenario scenario : scenarios) {
      run(scenario, WARMUP_REQUESTS / scenarios.size());
    }
    for (int round = 0; round < ROUNDS; round++) {
      for (Scenario scenario : scenarios) {
        Result result = run(scenario, REQUESTS);
        results.get(scenario).add(result);
        // Logged between two measurements, so it does not affect them
        System.out.printf(Locale.ROOT, "round %d/%d | %-50s | %,7.0f req/s | p50 %5.0f µs | p99 %5.0f µs%n",
          round + 1, ROUNDS, scenario.name, result.throughput, result.p50, result.p99);
      }
    }

    String report = report(results);
    System.out.println(report);
    Path file = Path.of("target", "load-test", "forwarded-headers.md");
    Files.createDirectories(file.getParent());
    Files.writeString(file, report);

    // Loose guard against a gross regression only: precise thresholds would be flaky on shared machines
    double baseline = median(results.get(scenarios.get(0)), r -> r.p50);
    for (Scenario scenario : scenarios) {
      double p50 = median(results.get(scenario), r -> r.p50);
      assertTrue(p50 < baseline * 1.5,
        scenario.name + ": p50 " + p50 + " µs vs " + baseline + " µs without forwarded headers");
    }
  }

  private Result run(Scenario scenario, int requests) {
    ProxyOptions proxyOptions = new ProxyOptions();
    if (scenario.forwarded != null) {
      proxyOptions.setForwardedHeadersOptions(new ForwardedHeadersOptions(scenario.forwarded));
    }
    HttpClient proxyClient = vertx.createHttpClient(new HttpClientOptions().setKeepAlive(true),
      new PoolOptions().setHttp1MaxSize(CONCURRENCY));
    HttpProxy proxy = HttpProxy.reverseProxy(proxyOptions, proxyClient).origin(ORIGIN_PORT, "127.0.0.1");
    HttpServer proxyServer = vertx.createHttpServer().requestHandler(proxy).listen(PROXY_PORT).await();
    try {
      long[] latencies = new long[requests];
      AtomicInteger next = new AtomicInteger();
      List<Future<Void>> workers = new ArrayList<>();
      long start = System.nanoTime();
      for (int i = 0; i < CONCURRENCY; i++) {
        Promise<Void> done = Promise.promise();
        sendNext(scenario, next, latencies, done);
        workers.add(done.future());
      }
      Future.all(workers).await();
      long elapsed = System.nanoTime() - start;

      Arrays.sort(latencies);
      return new Result(
        requests / (elapsed / 1e9),
        percentile(latencies, 0.50),
        percentile(latencies, 0.90),
        percentile(latencies, 0.99));
    } finally {
      proxyServer.close().await();
      proxyClient.close().await();
    }
  }

  private void sendNext(Scenario scenario, AtomicInteger next, long[] latencies, Promise<Void> done) {
    int index = next.getAndIncrement();
    if (index >= latencies.length) {
      done.tryComplete();
      return;
    }
    long start = System.nanoTime();
    loadClient.request(HttpMethod.GET, PROXY_PORT, "127.0.0.1", "/")
      .compose(req -> {
        COMMON_HEADERS.forEach(req::putHeader);
        if (scenario.spoofed) {
          SPOOFED_HEADERS.forEach(req::putHeader);
        }
        return req.send();
      })
      .compose(resp -> {
        if (resp.statusCode() != 200) {
          return Future.failedFuture("Unexpected status " + resp.statusCode());
        }
        return resp.body();
      })
      .onComplete(ar -> {
        if (ar.failed()) {
          done.tryFail(ar.cause());
          return;
        }
        latencies[index] = System.nanoTime() - start;
        sendNext(scenario, next, latencies, done);
      });
  }

  /** @return the percentile in microseconds */
  private static double percentile(long[] sortedNanos, double percentile) {
    int index = (int) Math.ceil(percentile * sortedNanos.length) - 1;
    return sortedNanos[Math.max(0, index)] / 1000.0;
  }

  private static double median(List<Result> results, java.util.function.ToDoubleFunction<Result> metric) {
    double[] values = results.stream().mapToDouble(metric).sorted().toArray();
    return values[values.length / 2];
  }

  private static String report(Map<Scenario, List<Result>> results) {
    StringBuilder sb = new StringBuilder();
    sb.append(String.format(
      "%nForwarded headers load test: %d requests x %d rounds per scenario, concurrency %d, median of rounds%n%n",
      REQUESTS, ROUNDS, CONCURRENCY));
    sb.append("| Scenario | req/s | p50 (µs) | p90 (µs) | p99 (µs) |\n");
    sb.append("|---|---:|---:|---:|---:|\n");
    results.forEach((scenario, rs) -> sb.append(String.format(Locale.ROOT, "| %s | %,.0f | %.0f | %.0f | %.0f |%n",
      scenario.name,
      median(rs, r -> r.throughput),
      median(rs, r -> r.p50),
      median(rs, r -> r.p90),
      median(rs, r -> r.p99))));
    return sb.toString();
  }
}
