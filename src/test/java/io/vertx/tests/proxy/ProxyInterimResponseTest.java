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

import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.SocketAddress;
import io.vertx.junit5.VertxTestContext;
import io.vertx.tests.TestBase;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.vertx.core.http.HttpMethod.GET;
import static io.vertx.core.http.HttpMethod.POST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Interim responses (1xx other than 101) of the origin server are forwarded to the user agent.
 */
public class ProxyInterimResponseTest extends TestBase {

  private HttpClient client;
  private NetClient netClient;

  @Test
  public void testEarlyHints(VertxTestContext ctx) {
    SocketAddress backend = startHttpBackend(8081, req -> {
      req.response()
        .writeEarlyHints(HttpHeaders.headers().add("link", "</style.css>; rel=preload; as=style"))
        .onComplete(ctx.succeeding(v -> req.response().end("done")));
    });
    startProxy(backend);
    client = vertx.createHttpClient();
    List<MultiMap> earlyHints = new CopyOnWriteArrayList<>();
    client.request(GET, 8080, "localhost", "/")
      .compose(req -> req
        .earlyHintsHandler(earlyHints::add)
        .send()
        .compose(resp -> {
          assertEquals(200, resp.statusCode());
          return resp.body();
        }))
      .onComplete(ctx.succeeding(body -> {
        assertEquals("done", body.toString());
        assertEquals(1, earlyHints.size());
        assertEquals("</style.css>; rel=preload; as=style", earlyHints.get(0).get("link"));
        ctx.completeNow();
      }));
  }

  @Test
  public void testContinue(VertxTestContext ctx) {
    SocketAddress backend = startHttpBackend(8081, req -> {
      assertEquals("100-continue", req.getHeader(HttpHeaders.EXPECT));
      req.response().writeContinue();
      req.body().onComplete(ctx.succeeding(body -> req.response().end(body)));
    });
    startProxy(backend);
    client = vertx.createHttpClient();
    AtomicBoolean continued = new AtomicBoolean();
    client.request(POST, 8080, "localhost", "/")
      .compose(req -> {
        req
          .putHeader(HttpHeaders.EXPECT, "100-continue")
          .setChunked(true)
          .continueHandler(v -> {
            // The body is only sent after the origin server said to continue
            continued.set(true);
            req.end("the-body");
          });
        req.writeHead();
        return req.response().compose(resp -> {
          assertEquals(200, resp.statusCode());
          return resp.body();
        });
      })
      .onComplete(ctx.succeeding(body -> {
        assertEquals("the-body", body.toString());
        assertTrue(continued.get());
        ctx.completeNow();
      }));
  }

  @Test
  public void testExpectationFailed(VertxTestContext ctx) {
    SocketAddress backend = startHttpBackend(8081, req -> {
      assertEquals("100-continue", req.getHeader(HttpHeaders.EXPECT));
      req.response().setStatusCode(417).end();
    });
    startProxy(backend);
    client = vertx.createHttpClient();
    client.request(POST, 8080, "localhost", "/")
      .compose(req -> {
        req
          .putHeader(HttpHeaders.EXPECT, "100-continue")
          .setChunked(true)
          .continueHandler(v -> fail("The origin server did not say to continue"));
        req.writeHead();
        return req.response();
      })
      .onComplete(ctx.succeeding(resp -> {
        // The origin server responds without the body being sent
        assertEquals(417, resp.statusCode());
        ctx.completeNow();
      }));
  }

  @Test
  public void testSeveralInterimResponses(VertxTestContext ctx) {
    testSeveralInterimResponses(ctx, new HttpClientOptions());
  }

  @Test
  public void testSeveralInterimResponsesHttp2Client(VertxTestContext ctx) {
    testSeveralInterimResponses(ctx, new HttpClientOptions()
      .setProtocolVersion(HttpVersion.HTTP_2)
      .setHttp2ClearTextUpgrade(false));
  }

  private void testSeveralInterimResponses(VertxTestContext ctx, HttpClientOptions options) {
    SocketAddress backend = startHttpBackend(8081, req -> {
      req.response().writeInterimResponse(102);
      req.response().writeInterimResponse(103, HttpHeaders.headers().add("link", "</a.css>; rel=preload"));
      req.response().writeInterimResponse(103, HttpHeaders.headers().add("link", "</b.css>; rel=preload"));
      req.response().end("done");
    });
    startProxy(backend);
    client = vertx.createHttpClient(options);
    List<String> events = new CopyOnWriteArrayList<>();
    client.request(GET, 8080, "localhost", "/")
      .compose(req -> req
        .interimResponseHandler(interim -> {
          String link = interim.getHeader("link");
          events.add(interim.statusCode() + (link != null ? " " + link : ""));
        })
        .send()
        .compose(resp -> {
          assertEquals(options.getProtocolVersion(), resp.version());
          events.add("" + resp.statusCode());
          return resp.body();
        }))
      .onComplete(ctx.succeeding(body -> {
        assertEquals("done", body.toString());
        assertEquals(Arrays.asList("102", "103 </a.css>; rel=preload", "103 </b.css>; rel=preload", "200"), events);
        ctx.completeNow();
      }));
  }

  @Test
  public void testHopByHopHeadersAreNotForwarded(VertxTestContext ctx) {
    SocketAddress backend = startHttpBackend(8081, req -> {
      req.response().writeInterimResponse(103, HttpHeaders.headers()
        .add("link", "</style.css>; rel=preload")
        .add("connection", "keep-alive")
        .add("keep-alive", "timeout=5")
        .add("x-custom", "value"));
      req.response().end("done");
    });
    startProxy(backend);
    client = vertx.createHttpClient();
    List<MultiMap> interims = new CopyOnWriteArrayList<>();
    client.request(GET, 8080, "localhost", "/")
      .compose(req -> req
        .interimResponseHandler(interim -> interims.add(interim.headers()))
        .send()
        .compose(HttpClientResponse::body))
      .onComplete(ctx.succeeding(body -> {
        assertEquals(1, interims.size());
        MultiMap headers = interims.get(0);
        assertEquals("</style.css>; rel=preload", headers.get("link"));
        assertEquals("value", headers.get("x-custom"));
        assertFalse(headers.contains("connection"));
        assertFalse(headers.contains("keep-alive"));
        ctx.completeNow();
      }));
  }

  @Test
  public void testNoInterimResponse(VertxTestContext ctx) {
    SocketAddress backend = startHttpBackend(8081, req -> req.response().end("done"));
    startProxy(backend);
    client = vertx.createHttpClient();
    client.request(GET, 8080, "localhost", "/")
      .compose(req -> req
        .interimResponseHandler(interim -> fail("Unexpected interim response " + interim.statusCode()))
        .send()
        .compose(HttpClientResponse::body))
      .onComplete(ctx.succeeding(body -> {
        assertEquals("done", body.toString());
        ctx.completeNow();
      }));
  }

  @Test
  public void testInterimResponseIsNotForwardedToHttp10Client(VertxTestContext ctx) {
    AtomicBoolean backendInterim = new AtomicBoolean();
    SocketAddress backend = startHttpBackend(8081, req -> {
      req.response()
        .writeEarlyHints(HttpHeaders.headers().add("link", "</style.css>; rel=preload"))
        .onComplete(ctx.succeeding(v -> {
          backendInterim.set(true);
          req.response().end("done");
        }));
    });
    startProxy(backend);
    netClient = vertx.createNetClient();
    netClient.connect(8080, "localhost").onComplete(ctx.succeeding(so -> {
      Buffer received = Buffer.buffer();
      so.handler(received::appendBuffer);
      so.closeHandler(v -> {
        String response = received.toString();
        String statusLine = response.substring(0, response.indexOf("\r\n"));
        assertTrue(statusLine.startsWith("HTTP/1."), response);
        assertTrue(statusLine.contains(" 200 "), response);
        assertFalse(response.contains(" 103 "), response);
        assertTrue(response.endsWith("done"), response);
        assertTrue(backendInterim.get());
        ctx.completeNow();
      });
      so.write("GET / HTTP/1.0\r\n\r\n");
    }));
  }
}
