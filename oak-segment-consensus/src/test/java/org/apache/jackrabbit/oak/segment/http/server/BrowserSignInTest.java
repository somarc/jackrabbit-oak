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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jackrabbit.oak.segment.consensus.config.TokenAuthTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.junit.Rule;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class BrowserSignInTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule()
        .set(TokenAuthTuningConfig.class, "auth.token", "cluster-token");

    private final StringWriter body = new StringWriter();

    @Test
    public void afterSignInOnlyAPathOnThisValidatorIsFollowed() {
        assertEquals("/explorer?path=/content", BrowserSignIn.next("/explorer?path=/content"));
        for (String elsewhere : new String[] {null, "", "explorer", "https://evil.example/", "//evil.example",
                "/\\evil.example", "/login", "/login?next=/", "/a\r\nSet-Cookie: x=y", "/a\tb", "/a\u007fb"}) {
            assertEquals(String.valueOf(elsewhere), "/", BrowserSignIn.next(elsewhere));
        }
    }

    @Test
    public void theLifetimeReadsInWholeUnits() {
        assertEquals("8 hours", BrowserSignIn.duration(28_800));
        assertEquals("1 hour", BrowserSignIn.duration(3600));
        assertEquals("90 minutes", BrowserSignIn.duration(5400));
        assertEquals("1 minute", BrowserSignIn.duration(60));
        assertEquals("61 seconds", BrowserSignIn.duration(61));
    }

    @Test
    public void theSignInPageIsAFormThatCannotBeFramedOrCached() throws Exception {
        HttpServletRequest request = request("GET", Map.of());
        when(request.getParameter("next")).thenReturn("/explorer?q=\"><script>alert(1)</script>");
        HttpServletResponse response = response();

        signIn().handlePage(request, response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        verify(response).setHeader("Cache-Control", "no-store");
        verify(response).setHeader("X-Frame-Options", "DENY");
        verify(response).setHeader(eq("Content-Security-Policy"), eq(
            "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"));
        String page = body.toString();
        assertTrue(page.contains("<form method=\"post\" action=\"/login\">"));
        assertTrue(page.contains("value=\"/explorer?q=&quot;&gt;&lt;script&gt;alert(1)&lt;/script&gt;\""));
        assertFalse(page.contains("<script>"));
        assertTrue(page.contains("for 8 hours"));
        assertFalse(page.contains("role=\"alert\""));
    }

    @Test
    public void theRightTokenSetsASessionAndGoesOn() throws Exception {
        AuthTokenValidator auth = new AuthTokenValidator();
        HttpServletRequest request = request("POST", Map.of("Sec-Fetch-Site", "same-origin"));
        when(request.getParameter("token")).thenReturn(" cluster-token\n");
        when(request.getParameter("next")).thenReturn("/explorer");
        HttpServletResponse response = response();

        new BrowserSignIn(auth).handleSignIn(request, response);

        ArgumentCaptor<String> cookie = ArgumentCaptor.forClass(String.class);
        verify(response).addHeader(eq("Set-Cookie"), cookie.capture());
        String value = cookie.getValue().substring("oak-session=".length(), cookie.getValue().indexOf(';'));
        assertTrue(auth.browserSession().isValid(value));
        verify(response).setStatus(HttpServletResponse.SC_SEE_OTHER);
        verify(response).setHeader("Location", "/explorer");
    }

    @Test
    public void aWrongTokenShowsTheFormAgainWithoutASession() throws Exception {
        HttpServletRequest request = request("POST", Map.of("Sec-Fetch-Site", "same-origin"));
        when(request.getParameter("token")).thenReturn("guess");
        HttpServletResponse response = response();

        signIn().handleSignIn(request, response);

        verify(response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        verify(response, never()).addHeader(eq("Set-Cookie"), anyString());
        assertTrue(body.toString().contains("<p class=\"error\" role=\"alert\">That is not this validator&#39;s token.</p>"));
        assertFalse(body.toString().contains("guess"));
    }

    @Test
    public void signInAndOutAreRefusedFromAnotherOrigin() throws Exception {
        for (boolean signOut : new boolean[] {false, true}) {
            HttpServletRequest request = request("POST", Map.of("Sec-Fetch-Site", "cross-site"));
            when(request.getParameter("token")).thenReturn("cluster-token");
            StringWriter refusal = new StringWriter();
            HttpServletResponse response = mock(HttpServletResponse.class);
            when(response.getWriter()).thenReturn(new PrintWriter(refusal));

            if (signOut) {
                signIn().handleSignOut(request, response);
            } else {
                signIn().handleSignIn(request, response);
            }

            verify(response).setStatus(HttpServletResponse.SC_FORBIDDEN);
            verify(response, never()).addHeader(eq("Set-Cookie"), anyString());
            assertTrue(refusal.toString().contains("cross_origin_refused"));
        }
    }

    @Test
    public void signOutClearsTheSessionForTheScheme() throws Exception {
        HttpServletRequest request = request("POST", Map.of("Sec-Fetch-Site", "same-origin"));
        when(request.isSecure()).thenReturn(true);
        HttpServletResponse response = response();

        signIn().handleSignOut(request, response);

        verify(response).addHeader("Set-Cookie", "__Host-oak-session=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict; Secure");
        verify(response).setStatus(HttpServletResponse.SC_SEE_OTHER);
        verify(response).setHeader("Location", "/login");
    }

    @Test
    public void withoutAuthenticationThereIsNothingToSignInTo() throws Exception {
        config.remove(TokenAuthTuningConfig.class, "auth.token").set(TokenAuthTuningConfig.class, "auth.required", false);
        HttpServletResponse response = response();

        signIn().handlePage(request("GET", Map.of()), response);

        verify(response).setStatus(HttpServletResponse.SC_SEE_OTHER);
        verify(response).setHeader("Location", "/");
    }

    @Test
    public void withBrowserSignInOffTheRoutesSayHowToAuthenticate() throws Exception {
        config.set(TokenAuthTuningConfig.class, "auth.browserSession.enabled", false);
        HttpServletResponse response = response();

        signIn().handleSignIn(request("POST", Map.of("Sec-Fetch-Site", "same-origin")), response);

        verify(response).setStatus(HttpServletResponse.SC_NOT_FOUND);
        assertTrue(body.toString().contains("browser_sign_in_off"));
        assertTrue(body.toString().contains("auth.browserSession.enabled"));
    }

    private BrowserSignIn signIn() {
        return new BrowserSignIn(new AuthTokenValidator());
    }

    private HttpServletResponse response() throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        return response;
    }

    private static HttpServletRequest request(String method, Map<String, String> headers) {
        HttpServletRequest request = BrowserSessionTest.request(method, headers);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        return request;
    }
}
