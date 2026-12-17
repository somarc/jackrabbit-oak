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
package org.apache.jackrabbit.oak.segment.http.server;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Browser sessions for the validator's pages. A browser signs in once with the validator token and gets a cookie
 * holding an expiry and a nonce, signed with HMAC-SHA256 under a key derived from the token: every validator that
 * shares the token accepts it, a restart keeps it valid, and changing the token ends every session. The cookie is
 * HttpOnly and SameSite=Strict; over TLS it is also Secure and {@code __Host-} prefixed.
 */
final class BrowserSession {

    static final String COOKIE = "oak-session";
    static final String SECURE_COOKIE = "__Host-oak-session";

    private static final String VERSION = "v1";
    private static final String ALGORITHM = "HmacSHA256";
    private static final byte[] KEY_LABEL = "oak-validator browser session v1".getBytes(StandardCharsets.UTF_8);
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final byte[] key;
    private final long ttlSeconds;
    private final LongSupplier epochSeconds;
    private final SecureRandom random;

    BrowserSession(String token, long ttlSeconds, LongSupplier epochSeconds, SecureRandom random) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("auth.browserSession.ttlSeconds must be positive, not " + ttlSeconds);
        }
        this.key = hmac(token.getBytes(StandardCharsets.UTF_8), KEY_LABEL);
        this.ttlSeconds = ttlSeconds;
        this.epochSeconds = epochSeconds;
        this.random = random;
    }

    static BrowserSession create(String token, long ttlSeconds) {
        return new BrowserSession(token, ttlSeconds, () -> System.currentTimeMillis() / 1000, new SecureRandom());
    }

    long ttlSeconds() {
        return ttlSeconds;
    }

    /** The {@code Set-Cookie} value of a new session. */
    String issue(boolean secure) {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String payload = VERSION + "." + (epochSeconds.getAsLong() + ttlSeconds) + "." + ENCODER.encodeToString(nonce);
        return cookie(secure, payload + "." + ENCODER.encodeToString(hmac(key, bytes(payload))), ttlSeconds);
    }

    /** The {@code Set-Cookie} value that removes the session. */
    String clear(boolean secure) {
        return cookie(secure, "", 0);
    }

    /** Whether the request carries a session this validator signed that has not expired. */
    boolean isSignedIn(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        String name = name(request.isSecure());
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName()) && isValid(cookie.getValue())) {
                return true;
            }
        }
        return false;
    }

    boolean isValid(String value) {
        String[] parts = value == null ? new String[0] : value.split("\\.", -1);
        if (parts.length != 4 || !VERSION.equals(parts[0])) {
            return false;
        }
        long expires;
        byte[] presented;
        try {
            expires = Long.parseLong(parts[1]);
            presented = Base64.getUrlDecoder().decode(parts[3]);
        } catch (IllegalArgumentException e) {
            return false;
        }
        long now = epochSeconds.getAsLong();
        // A lifetime shortened since the cookie was issued applies to it too.
        if (expires <= now || expires > now + ttlSeconds) {
            return false;
        }
        return MessageDigest.isEqual(hmac(key, bytes(parts[0] + "." + parts[1] + "." + parts[2])), presented);
    }

    /**
     * Whether a request may use the session cookie (a Fetch Metadata resource isolation policy): reads from this
     * origin, typed or bookmarked URLs, and top-level page navigations; anything else (a write, a fetch or an embed)
     * only from this origin. Browsers without Fetch Metadata are checked by their {@code Origin} on writes.
     */
    static boolean allowsSessionUse(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        boolean safe = SAFE_METHODS.contains(request.getMethod());
        if (site == null) {
            return safe || ownOrigin(request).equalsIgnoreCase(String.valueOf(request.getHeader("Origin")));
        }
        if ("same-origin".equals(site)) {
            return true;
        }
        return safe && ("none".equals(site) || isPageNavigation(request));
    }

    /** Whether the request is a browser asking for a page, which is sent to sign in rather than refused. */
    static boolean wantsPage(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return "GET".equals(request.getMethod()) && accept != null && accept.contains("text/html");
    }

    private static boolean isPageNavigation(HttpServletRequest request) {
        return "navigate".equals(request.getHeader("Sec-Fetch-Mode"))
            && "document".equals(request.getHeader("Sec-Fetch-Dest"));
    }

    private static String ownOrigin(HttpServletRequest request) {
        return (request.isSecure() ? "https://" : "http://") + request.getHeader("Host");
    }

    private static String name(boolean secure) {
        return secure ? SECURE_COOKIE : COOKIE;
    }

    private static String cookie(boolean secure, String value, long maxAge) {
        return name(secure) + "=" + value + "; Path=/; Max-Age=" + maxAge + "; HttpOnly; SameSite=Strict"
            + (secure ? "; Secure" : "");
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(ALGORITHM + " is not available", e);
        }
    }
}
