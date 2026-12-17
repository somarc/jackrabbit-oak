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
import org.junit.Test;

import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class BrowserSessionTest {

    private final AtomicLong now = new AtomicLong(1_800_000_000L);

    private BrowserSession session(String token, long ttlSeconds) {
        return new BrowserSession(token, ttlSeconds, now::get, new SecureRandom());
    }

    private static String value(String setCookie) {
        return setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'));
    }

    @Test
    public void aSessionCookieIsHttpOnlyStrictAndSecureOnlyOverTls() {
        BrowserSession session = session("cluster-token", 3600);
        String plain = session.issue(false);
        assertTrue(plain, plain.startsWith("oak-session=v1."));
        assertTrue(plain, plain.endsWith("; Path=/; Max-Age=3600; HttpOnly; SameSite=Strict"));
        String secure = session.issue(true);
        assertTrue(secure, secure.startsWith("__Host-oak-session=v1."));
        assertTrue(secure, secure.endsWith("; Path=/; Max-Age=3600; HttpOnly; SameSite=Strict; Secure"));
        assertEquals("oak-session=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict", session.clear(false));
        assertEquals("__Host-oak-session=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict; Secure", session.clear(true));
        assertNotEquals("every session has its own nonce", value(session.issue(false)), value(session.issue(false)));
        assertFalse("the cookie never carries the token", plain.contains("cluster-token"));
        assertEquals(3600, session.ttlSeconds());
    }

    @Test
    public void aSessionIsValidUntilItExpiresOnEveryValidatorSharingTheToken() {
        String cookie = value(session("cluster-token", 3600).issue(false));
        BrowserSession peer = session("cluster-token", 3600);
        assertTrue(peer.isValid(cookie));
        now.addAndGet(3599);
        assertTrue(peer.isValid(cookie));
        now.addAndGet(1);
        assertFalse("expired", peer.isValid(cookie));
    }

    @Test
    public void anotherTokenOrAShorterLifetimeRefusesTheSession() {
        String cookie = value(session("cluster-token", 3600).issue(false));
        assertFalse("another cluster's token", session("other-token", 3600).isValid(cookie));
        assertFalse("a lifetime shortened after issue", session("cluster-token", 60).isValid(cookie));
    }

    @Test
    public void aTamperedOrMalformedSessionIsRefused() {
        BrowserSession session = session("cluster-token", 3600);
        String cookie = value(session.issue(false));
        String[] parts = cookie.split("\\.");
        String otherExpiry = parts[0] + "." + (Long.parseLong(parts[1]) - 1) + "." + parts[2] + "." + parts[3];
        String otherNonce = parts[0] + "." + parts[1] + "." + "AAAAAAAAAAAAAAAAAAAAAA" + "." + parts[3];
        String forged = parts[0] + "." + parts[1] + "." + parts[2] + "." + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        String v2 = "v2." + parts[1] + "." + parts[2] + "." + parts[3];
        for (String bad : new String[] {otherExpiry, otherNonce, forged, v2, null, "", "v1", "v1.1.2", "v1.x.n.m",
                parts[0] + "." + parts[1] + "." + parts[2] + ".not*base64", cookie + ".extra"}) {
            assertFalse(String.valueOf(bad), session.isValid(bad));
        }
        assertTrue(session.isValid(cookie));
    }

    @Test
    public void aLifetimeThatIsNotPositiveIsRefused() {
        for (long ttl : new long[] {0, -1}) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> session("t", ttl));
            assertEquals("auth.browserSession.ttlSeconds must be positive, not " + ttl, refused.getMessage());
        }
    }

    @Test
    public void theRequestCookieIsTheOneForItsScheme() {
        BrowserSession session = session("cluster-token", 3600);
        String plain = value(session.issue(false));
        assertFalse(session.isSignedIn(request(false)));
        assertTrue(session.isSignedIn(request(false, new Cookie("other", "x"), new Cookie("oak-session", plain))));
        assertFalse("over TLS only the __Host- cookie counts", session.isSignedIn(request(true, new Cookie("oak-session", plain))));
        assertTrue(session.isSignedIn(request(true, new Cookie("__Host-oak-session", value(session.issue(true))))));
        assertFalse(session.isSignedIn(request(false, new Cookie("oak-session", "v1.1.2.3"))));
    }

    @Test
    public void aSessionIsUsedOnlyByThisOriginsPagesOrTopLevelNavigations() {
        assertTrue(allowed("GET", Map.of("Sec-Fetch-Site", "same-origin")));
        assertTrue("typed or bookmarked", allowed("GET", Map.of("Sec-Fetch-Site", "none")));
        assertTrue("a link from another site", allowed("GET", Map.of("Sec-Fetch-Site", "cross-site",
            "Sec-Fetch-Mode", "navigate", "Sec-Fetch-Dest", "document")));
        assertFalse("a cross-site fetch", allowed("GET", Map.of("Sec-Fetch-Site", "cross-site", "Sec-Fetch-Mode", "cors")));
        assertFalse("another port of this host", allowed("GET", Map.of("Sec-Fetch-Site", "same-site", "Sec-Fetch-Mode", "no-cors")));
        assertFalse("a frame", allowed("GET", Map.of("Sec-Fetch-Site", "cross-site", "Sec-Fetch-Mode", "navigate",
            "Sec-Fetch-Dest", "iframe")));
        assertTrue(allowed("POST", Map.of("Sec-Fetch-Site", "same-origin")));
        for (String site : new String[] {"same-site", "cross-site", "none"}) {
            assertFalse(site, allowed("POST", Map.of("Sec-Fetch-Site", site, "Sec-Fetch-Mode", "navigate", "Sec-Fetch-Dest", "document")));
        }

        // Browsers without Fetch Metadata: reads pass, writes need this validator's Origin.
        assertTrue(allowed("GET", Map.of()));
        assertTrue(allowed("DELETE", Map.of("Origin", "http://127.0.0.1:8090", "Host", "127.0.0.1:8090")));
        assertFalse(allowed("DELETE", Map.of("Origin", "http://127.0.0.1:3000", "Host", "127.0.0.1:8090")));
        assertFalse(allowed("POST", Map.of("Host", "127.0.0.1:8090")));
        HttpServletRequest tls = request("POST", Map.of("Origin", "https://validator.example", "Host", "validator.example"));
        when(tls.isSecure()).thenReturn(true);
        assertTrue(BrowserSession.allowsSessionUse(tls));
    }

    @Test
    public void onlyABrowserAskingForAPageIsSentToSignIn() {
        assertTrue(BrowserSession.wantsPage(request("GET", Map.of("Accept", "text/html,application/xhtml+xml,*/*;q=0.8"))));
        assertFalse(BrowserSession.wantsPage(request("GET", Map.of("Accept", "application/json"))));
        assertFalse(BrowserSession.wantsPage(request("GET", Map.of())));
        assertFalse(BrowserSession.wantsPage(request("POST", Map.of("Accept", "text/html"))));
    }

    private static boolean allowed(String method, Map<String, String> headers) {
        return BrowserSession.allowsSessionUse(request(method, headers));
    }

    static HttpServletRequest request(String method, Map<String, String> headers) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn(method);
        headers.forEach((name, value) -> when(request.getHeader(name)).thenReturn(value));
        return request;
    }

    private static HttpServletRequest request(boolean secure, Cookie... cookies) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.isSecure()).thenReturn(secure);
        when(request.getCookies()).thenReturn(cookies.length == 0 ? null : cookies);
        return request;
    }
}
