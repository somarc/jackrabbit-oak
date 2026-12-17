/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.jackrabbit.oak.segment.consensus.mount.http;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.time.Duration;

/**
 * Shared transport wrapper for the HTTP segment-store client.
 *
 * <p>The pool owns a single JDK {@link HttpClient} configured to prefer
 * HTTP/2 while remaining compatible with servers that only negotiate
 * HTTP/1.1. The same client is reused for segment, journal, GC journal, and
 * manifest reads so connection setup and protocol negotiation are amortized
 * across the mount. The client's default executor lets idle threads expire, so
 * a retired mount leaves no threads behind.</p>
 *
 * <p>With a validator token every request carries {@code Authorization: Bearer <token>}, and redirects are not
 * followed, so the token is only ever sent to the configured endpoint.</p>
 */
public class Http2ClientPool {
    
    private static final Logger log = LoggerFactory.getLogger(Http2ClientPool.class);
    
    // Timeouts
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    
    private final HttpClient httpClient;
    @Nullable
    private final String authorization;
    
    /**
     * Creates a pool with the default timeouts and no token.
     */
    public Http2ClientPool() {
        this((String) null);
    }

    /**
     * Creates a pool with the default timeouts.
     *
     * @param authToken the validator token to send, or {@code null} (or blank) to send none
     */
    public Http2ClientPool(@Nullable String authToken) {
        this(HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)  // Prefer HTTP/2, fallback to HTTP/1.1
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(hasText(authToken) ? HttpClient.Redirect.NEVER : HttpClient.Redirect.NORMAL)
            .build(), authToken);
        log.info("HTTP/2 Client Pool initialized (connectTimeout={}s, requestTimeout={}s, HTTP/2 with HTTP/1.1 fallback, token {})",
            CONNECT_TIMEOUT.getSeconds(), REQUEST_TIMEOUT.getSeconds(), authorization != null ? "sent" : "none");
    }

    /**
     * Testing seam that injects a prebuilt client.
     */
    Http2ClientPool(HttpClient httpClient) {
        this(httpClient, null);
    }

    Http2ClientPool(HttpClient httpClient, @Nullable String authToken) {
        this.httpClient = httpClient;
        this.authorization = hasText(authToken) ? "Bearer " + authToken.trim() : null;
    }
    
    /**
     * Fetches a binary resource.
     *
     * @param url the resource URL
     * @return the response body
     * @throws Exception if the request fails or returns a non-200 status
     */
    public byte[] get(String url) throws Exception {
        HttpRequest request = request(url).GET().build();
        
        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        byte[] body = response.body();
        if (response.statusCode() != 200) {
            throw new RuntimeException("HTTP " + response.statusCode() + " for " + url);
        }
        
        return body;
    }
    
    /**
     * Fetches a text resource.
     *
     * @param url the resource URL
     * @return the response body as a string
     * @throws Exception if the request fails or returns a non-200 status
     */
    public String getString(String url) throws Exception {
        HttpRequest request = request(url).GET().build();
        
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new RuntimeException("HTTP " + response.statusCode() + " for " + url);
        }
        
        return response.body();
    }
    
    /**
     * Uses {@code HEAD} to test whether a resource is present without fetching
     * its body.
     *
     * @param url the resource URL
     * @return {@code true} when the endpoint returns HTTP 200, otherwise
     *         {@code false}
     */
    public boolean exists(String url) {
        return exists(url, true);
    }

    /**
     * Variant of {@link #exists(String)} that suppresses warning-level logs
     * when the probe is expected to race startup.
     *
     * @param url the resource URL
     * @return {@code true} when the endpoint returns HTTP 200, otherwise
     *         {@code false}
     */
    public boolean existsQuietly(String url) {
        return exists(url, false);
    }

    /**
     * Status of a {@code HEAD} request, so callers can tell "absent" (404) from a failing endpoint.
     *
     * @param url the resource URL
     * @return the HTTP status code
     * @throws IOException when the request itself fails
     * @throws InterruptedException when interrupted while waiting for the response
     */
    public int headStatus(String url) throws IOException, InterruptedException {
        HttpRequest request = request(url).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
        return httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private HttpRequest.Builder request(String url) {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url)).timeout(REQUEST_TIMEOUT);
        return authorization != null ? builder.header("Authorization", authorization) : builder;
    }

    private static boolean hasText(@Nullable String value) {
        return value != null && !value.trim().isEmpty();
    }

    private boolean exists(String url, boolean warnOnFailure) {
        try {
            return headStatus(url) == 200;
        } catch (Exception e) {
            String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (warnOnFailure) {
                log.warn("HEAD request failed for {}: {}", url, message);
            } else {
                log.debug("HEAD request failed during quiet probe for {}: {}", url, message);
            }
            return false;
        }
    }
}
