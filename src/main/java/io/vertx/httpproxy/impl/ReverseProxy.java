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

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.*;
import io.vertx.core.internal.CloseableResource;
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.internal.http.HttpClientInternal;
import io.vertx.core.internal.logging.Logger;
import io.vertx.core.internal.logging.LoggerFactory;
import io.vertx.core.net.NetSocket;
import io.vertx.core.streams.ReadStream;
import io.vertx.httpproxy.*;
import io.vertx.httpproxy.cache.CacheOptions;
import io.vertx.httpproxy.spi.cache.Cache;

import java.util.*;

import static io.vertx.core.http.HttpHeaders.*;

public class ReverseProxy implements HttpProxy {

  private final static Logger log = LoggerFactory.getLogger(ReverseProxy.class);
  private final HttpClient client;
  private final boolean supportWebSocket;
  private final ForwardedHeadersOptions forwardedHeadersOptions;
  private final TrustedProxies trustedProxies;
  private OriginRequestProvider originRequestProvider = (pc) -> Future.failedFuture("No origin available");
  private final List<ProxyInterceptorEntry> interceptors = new ArrayList<>();

  public ReverseProxy(ProxyOptions options, HttpClient client) {
    CacheOptions cacheOptions = options.getCacheOptions();
    if (cacheOptions != null) {
      Cache cache = newCache(cacheOptions, ((HttpClientInternal) client).vertx());
      addInterceptor(new CachingFilter(cache));
    }
    this.client = client;
    this.supportWebSocket = options.getSupportWebSocket();
    this.forwardedHeadersOptions = options.getForwardedHeadersOptions();
    // Parsed once, so that an invalid entry fails when the proxy is created
    this.trustedProxies = forwardedHeadersOptions == null
      ? TrustedProxies.NONE
      : TrustedProxies.of(forwardedHeadersOptions.getTrustedProxies());
  }

  public Cache newCache(CacheOptions options, Vertx vertx) {
    if (options.isShared()) {
      CloseableResource<CacheImpl> resource = ((VertxInternal) vertx).createSharedResource(
        "__vertx.shared.proxyCache",
        options.getName(),
        () -> new CacheImpl(options));
      return resource.get();
    } else {
      return new CacheImpl(options);
    }
  }

  @Override
  public HttpProxy origin(OriginRequestProvider provider) {
    originRequestProvider = Objects.requireNonNull(provider);
    return this;
  }

  @Override
  public HttpProxy addInterceptor(ProxyInterceptor interceptor, boolean supportsWebSocketUpgrade) {
    interceptors.add(new ProxyInterceptorEntry(Objects.requireNonNull(interceptor), supportsWebSocketUpgrade));
    return this;
  }

  @Override
  public void handle(HttpServerRequest request) {
    request.pause();
    ProxyRequest proxyRequest = new ProxiedRequest(request, forwardedHeadersOptions, trustedProxies);

    // Encoding sanity check
    Boolean chunked = HttpUtils.isChunked(request.headers());
    if (chunked == null) {
      end(proxyRequest, 400);
      return;
    }

    boolean isWebSocket = supportWebSocket && request.canUpgradeToWebSocket();
    Proxy proxy = new Proxy(proxyRequest, isWebSocket);
    proxy.sendRequest()
      .recover(throwable -> {
        log.trace("Error in sending the request", throwable);
        int statusCode = 502;
        if (throwable instanceof ProxyFailure) {
          statusCode = ((ProxyFailure)throwable).code();
        }
        return Future.succeededFuture(proxyRequest.release().response().setStatusCode(statusCode));
      })
      .compose(proxy::sendProxyResponse)
      .recover(throwable -> {
        log.trace("Error in sending the response", throwable);
        int statusCode = 502;
        if (throwable instanceof ProxyFailure) {
          statusCode = ((ProxyFailure)throwable).code();
        }
        return proxy
          .response()
          .release()
          .setStatusCode(statusCode)
          .send();
      });
  }

  private void end(ProxyRequest proxyRequest, int sc) {
    proxyRequest
      .response()
      .release()
      .setStatusCode(sc)
      .putHeader(HttpHeaders.CONTENT_LENGTH, "0")
      .setBody(null)
      .send();
  }

  private Future<HttpClientRequest> resolveOrigin(ProxyContext proxyContext) {
    return originRequestProvider.create(proxyContext);
  }

  private class Proxy implements ProxyContext {

    private final ProxyRequest request;
    private ProxyResponse response;
    private final Map<String, Object> attachments = new HashMap<>();
    private final ListIterator<ProxyInterceptorEntry> filters;
    private final boolean isWebSocket;

    private Proxy(ProxyRequest request, boolean isWebSocket) {
      this.request = request;
      this.isWebSocket = isWebSocket;
      this.filters = interceptors.listIterator();
    }

    @Override
    public boolean isWebSocket() {
      return isWebSocket;
    }

    @Override
    public void set(String name, Object value) {
      attachments.put(name, value);
    }

    @Override
    public <T> T get(String name, Class<T> type) {
      Object o = attachments.get(name);
      return type.isInstance(o) ? type.cast(o) : null;
    }

    @Override
    public HttpClient client() {
      return client;
    }

    @Override
    public ProxyRequest request() {
      return request;
    }

    @Override
    public Future<ProxyResponse> sendRequest() {
      if (filters.hasNext()) {
        ProxyInterceptorEntry next = filters.next();
        if (isWebSocket && !next.supportsWebSocketUpgrade) {
          return sendRequest();
        }
        return next.interceptor.handleProxyRequest(this);
      } else {
        if (isWebSocket) {
          return sendWebSocketRequest();
        }
        return sendProxyRequest(request);
      }
    }

    @Override
    public ProxyResponse response() {
      return response;
    }

    @Override
    public Future<Void> sendResponse() {
      if (filters.hasPrevious()) {
        ProxyInterceptorEntry previous = filters.previous();
        if (isWebSocket && !previous.supportsWebSocketUpgrade) {
          return sendResponse();
        }
        return previous.interceptor.handleProxyResponse(this);
      } else {
        if (isWebSocket) {
          return sendWebSocketResponse();
        }
        return response.send();
      }
    }

    private Future<ProxyResponse> sendProxyRequest(ProxyRequest proxyRequest) {
      return resolveOrigin(this).compose(proxyRequest::send);
    }

    private Future<Void> sendProxyResponse(ProxyResponse response) {

      this.response = response;

      // Check validity
      Boolean chunked = HttpUtils.isChunked(response.headers());
      if (chunked == null) {
        // response.request().release(); // Is it needed ???
        end(response.request(), 501);
        return Future.succeededFuture(); // should use END future here ???
      }

      return sendResponse();
    }

    private Future<ProxyResponse> sendWebSocketRequest() {
      HttpServerRequest proxiedRequest = request().proxiedRequest();
      return resolveOrigin(this).compose(request -> {
        // The client and backend sockets are only joined once the backend answers 101: a client that goes away
        // before that would leave the request to the backend open. The handler is set before the check, so a client
        // closing in between is caught by one or the other.
        HttpServerResponse clientResponse = proxiedRequest.response();
        clientResponse.exceptionHandler(throwable -> request.reset(0L, throwable));
        if (clientResponse.closed()) {
          request.reset();
          return Future.failedFuture(new HttpClosedException("Client connection closed"));
        }
        request.setMethod(request().getMethod());
        request.setURI(request().getURI());
        for (Map.Entry<String, String> header : request().headers()) {
          String name = header.getKey();
          if (name.equalsIgnoreCase(CONNECTION.toString())) {
            request.headers().set(CONNECTION, UPGRADE);
          } else if (name.equalsIgnoreCase(CONTENT_LENGTH.toString())) {
            // A tunnel request cannot declare a content-length, the body (e.g. WebSocket V00 key3) is written
            // to the tunnel instead and the backend infers its length from the WebSocket handshake headers
          } else if (!name.equalsIgnoreCase(HOST.toString())) {
            request.headers().add(name, header.getValue());
          }
        }
        Future<HttpClientResponse> responseFuture = request.connect();
        ReadStream<Buffer> readStream = request().getBody().stream();
        readStream.handler(request::write);
        readStream.resume();
        proxiedRequest.resume();
        return responseFuture;
      }).map(response -> new ProxiedResponse((ProxiedRequest) request(), request().proxiedRequest().response(), response));
    }

    private Future<Void> sendWebSocketResponse() {
      HttpClientResponse proxiedResponse = response().proxiedResponse();
      if (response.getStatusCode() == 101) {
        HttpServerResponse clientResponse = request().proxiedRequest().response();
        clientResponse.setStatusCode(101);
        clientResponse.headers().addAll(response.headers());
        Future<NetSocket> otherso = request.proxiedRequest().toNetSocket();
        otherso.onComplete(ar3 -> {
          if (ar3.succeeded()) {
            NetSocket responseSocket = ar3.result();
            NetSocket proxyResponseSocket = proxiedResponse.netSocket();
            responseSocket.handler(proxyResponseSocket::write);
            proxyResponseSocket.handler(responseSocket::write);
            responseSocket.closeHandler(v -> proxyResponseSocket.close());
            proxyResponseSocket.closeHandler(v -> responseSocket.close());
            responseSocket.exceptionHandler(t -> {
              log.trace("Client WebSocket error", t);
              proxyResponseSocket.close();
            });
            proxyResponseSocket.exceptionHandler(t -> {
              log.trace("Backend WebSocket error", t);
              responseSocket.close();
            });
          } else {
            log.trace("Could not upgrade the client connection", ar3.cause());
            proxiedResponse.netSocket().close();
          }
        });
      } else {
        request().proxiedRequest().resume();
        end(request(), proxiedResponse.statusCode());
      }
      return Future.succeededFuture();
    }
  }

  private static class ProxyInterceptorEntry {

    final ProxyInterceptor interceptor;
    final boolean supportsWebSocketUpgrade;

    ProxyInterceptorEntry(ProxyInterceptor interceptor, boolean supportsWebSocketUpgrade) {
      this.interceptor = interceptor;
      this.supportsWebSocketUpgrade = supportsWebSocketUpgrade;
    }
  }
}
