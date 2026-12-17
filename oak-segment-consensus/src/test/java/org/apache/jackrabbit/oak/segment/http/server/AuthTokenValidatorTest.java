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

import org.apache.jackrabbit.oak.segment.consensus.config.TokenAuthTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.junit.Rule;
import org.junit.Test;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URLConnection;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class AuthTokenValidatorTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void testValidateRequestAllowsAllWhenAuthIsNotRequiredAndNoTokenIsConfigured() throws Exception {
        withConfig(null, "false", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            assertFalse(validator.isEnabled());

            boolean allowed = validator.validateRequest(mock(HttpServletRequest.class), mock(HttpServletResponse.class));

            assertTrue(allowed);
        });
    }

    @Test
    public void testNoTokenRefusesToStartUnlessAuthIsExplicitlyNotRequired() throws Exception {
        for (Object required : new Object[] {null, true, "true", " TRUE "}) {
            withConfig(null, required, () -> {
                IllegalStateException refused = assertThrows(IllegalStateException.class, AuthTokenValidator::new);
                assertTrue(refused.getMessage().contains("auth.token of " + TokenAuthTuningConfig.class.getName()));
                assertTrue(refused.getMessage().contains("OAK_VALIDATOR_AUTH_TOKEN"));
                assertTrue(refused.getMessage().contains("auth.required to false"));
            });
        }
        withConfig(null, " False ", () -> assertFalse(new AuthTokenValidator().isEnabled()));
        withConfig("secret-token", null, () -> assertTrue(new AuthTokenValidator().isEnabled()));
    }

    @Test
    public void testAnUnreadableRequiredValueFailsStartupEvenWithAToken() throws Exception {
        for (String required : new String[] {"yes", ""}) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> ValidatorConfiguration.of(Map.of(TokenAuthTuningConfig.class,
                    Map.of("auth.token", "secret-token", "auth.required", required))));
            assertEquals("auth.required must be true or false, not " + required, refused.getMessage());
        }
    }

    @Test
    public void testValidateRequestAcceptsTheBearerForm() throws Exception {
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            for (String header : new String[] {"Bearer secret-token", "bearer secret-token", " BEARER   secret-token "}) {
                HttpServletRequest request = mock(HttpServletRequest.class);
                when(request.getHeader(AuthTokenValidator.AUTHORIZATION_HEADER)).thenReturn(header);
                assertTrue(header, validator.validateRequest(request, mock(HttpServletResponse.class)));
            }
        });
    }

    @Test
    public void testValidateRequestRejectsABearerHeaderWithoutTheToken() throws Exception {
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            for (String header : new String[] {"Bearer wrong-token", "Bearer", "Bearer ", "Bearersecret-token", "Basic secret-token"}) {
                HttpServletRequest request = mock(HttpServletRequest.class);
                when(request.getHeader(AuthTokenValidator.AUTHORIZATION_HEADER)).thenReturn(header);
                HttpServletResponse response = responseWithBody(new StringWriter());
                assertFalse(header, validator.validateRequest(request, response));
                verify(response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            }
        });
    }

    @Test
    public void testValidateRequestRejectsMissingAuthorizationHeader() throws Exception {
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            HttpServletRequest request = mock(HttpServletRequest.class);
            StringWriter body = new StringWriter();
            HttpServletResponse response = responseWithBody(body);

            boolean allowed = validator.validateRequest(request, response);

            assertFalse(allowed);
            verify(response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            assertTrue(body.toString().contains("Missing Authorization header"));
        });
    }

    @Test
    public void testValidateRequestRejectsInvalidToken() throws Exception {
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getHeader(AuthTokenValidator.AUTHORIZATION_HEADER)).thenReturn("wrong-token");
            StringWriter body = new StringWriter();
            HttpServletResponse response = responseWithBody(body);

            boolean allowed = validator.validateRequest(request, response);

            assertFalse(allowed);
            verify(response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            assertTrue(body.toString().contains("Invalid credentials"));
        });
    }

    @Test
    public void testValidateRequestAcceptsExactTokenMatch() throws Exception {
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getHeader(AuthTokenValidator.AUTHORIZATION_HEADER)).thenReturn("secret-token");

            boolean allowed = validator.validateRequest(request, mock(HttpServletResponse.class));

            assertTrue(allowed);
        });
    }

    @Test
    public void aBrowserSessionStandsInForTheHeaderOnThisValidatorsOwnPages() throws Exception {
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            String cookie = validator.browserSession().issue(false);
            Cookie session = new Cookie("oak-session", cookie.substring(cookie.indexOf('=') + 1, cookie.indexOf(';')));

            HttpServletRequest page = BrowserSessionTest.request("GET", Map.of("Sec-Fetch-Site", "same-origin"));
            when(page.getCookies()).thenReturn(new Cookie[] {session});
            assertTrue(validator.validateRequest(page, mock(HttpServletResponse.class)));

            HttpServletRequest crossSiteWrite = BrowserSessionTest.request("POST", Map.of("Sec-Fetch-Site", "cross-site"));
            when(crossSiteWrite.getCookies()).thenReturn(new Cookie[] {session});
            StringWriter body = new StringWriter();
            HttpServletResponse refused = responseWithBody(body);
            assertFalse(validator.validateRequest(crossSiteWrite, refused));
            verify(refused).setStatus(HttpServletResponse.SC_FORBIDDEN);
            assertTrue(body.toString(), body.toString().contains("cross_origin_refused"));
        });
    }

    @Test
    public void aBrowserWithoutASessionIsSentToSignInAndAnApiClientIsRefused() throws Exception {
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            HttpServletRequest page = BrowserSessionTest.request("GET", Map.of("Accept", "text/html"));
            when(page.getRequestURI()).thenReturn("/explorer");
            when(page.getQueryString()).thenReturn("path=/content&tab=json");
            HttpServletResponse redirected = mock(HttpServletResponse.class);
            assertFalse(validator.validateRequest(page, redirected));
            verify(redirected).setStatus(HttpServletResponse.SC_SEE_OTHER);
            verify(redirected).setHeader("Location", "/login?next=%2Fexplorer%3Fpath%3D%2Fcontent%26tab%3Djson");

            HttpServletRequest api = BrowserSessionTest.request("GET", Map.of("Accept", "application/json"));
            HttpServletResponse refused = responseWithBody(new StringWriter());
            assertFalse(validator.validateRequest(api, refused));
            verify(refused).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        });
    }

    @Test
    public void withBrowserSignInOffOnlyTheHeaderCounts() throws Exception {
        config.set(TokenAuthTuningConfig.class, "auth.browserSession.enabled", false);
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            assertNull(validator.browserSession());
            HttpServletRequest page = BrowserSessionTest.request("GET", Map.of("Accept", "text/html", "Sec-Fetch-Site", "none"));
            when(page.getCookies()).thenReturn(new Cookie[] {new Cookie("oak-session", "v1.1.2.3")});
            HttpServletResponse refused = responseWithBody(new StringWriter());
            assertFalse(validator.validateRequest(page, refused));
            verify(refused).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        });
    }

    @Test
    public void theTokenIsComparedExactly() throws Exception {
        withToken("secret-token", () -> {
            AuthTokenValidator validator = new AuthTokenValidator();
            assertTrue(validator.tokenMatches("secret-token"));
            assertFalse(validator.tokenMatches("secret-token "));
            assertFalse(validator.tokenMatches("SECRET-TOKEN"));
            assertFalse(validator.tokenMatches(null));
        });
        withConfig(null, "false", () -> {
            AuthTokenValidator open = new AuthTokenValidator();
            assertFalse("nothing to sign in to", open.tokenMatches("anything"));
            assertNull(open.browserSession());
        });
    }

    @Test
    public void aSessionLifetimeThatIsNotPositiveFailsStartup() throws Exception {
        config.set(TokenAuthTuningConfig.class, "auth.browserSession.ttlSeconds", 0);
        withToken("secret-token", () -> assertThrows(IllegalArgumentException.class, AuthTokenValidator::new));
    }

    /** HttpURLConnection hides Authorization from getRequestProperty, so the call itself is checked. */
    @Test
    public void peerRequestCarriesTheTokenOnlyWhenOneIsConfigured() throws Exception {
        withToken(" cluster-token ", () -> {
            URLConnection connection = mock(URLConnection.class);
            AuthTokenValidator.authorizePeerRequest(connection);
            verify(connection).setRequestProperty(AuthTokenValidator.AUTHORIZATION_HEADER, "cluster-token");
        });
        withToken(null, () -> {
            URLConnection connection = mock(URLConnection.class);
            AuthTokenValidator.authorizePeerRequest(connection);
            verifyNoInteractions(connection);
        });
    }

    private void withConfig(String token, Object required, ThrowingRunnable runnable) throws Exception {
        if (required == null) {
            config.remove(TokenAuthTuningConfig.class, "auth.required");
        } else {
            config.set(TokenAuthTuningConfig.class, "auth.required", required);
        }
        withToken(token, runnable);
    }

    private void withToken(String token, ThrowingRunnable runnable) throws Exception {
        if (token == null) {
            config.remove(TokenAuthTuningConfig.class, "auth.token");
        } else {
            config.set(TokenAuthTuningConfig.class, "auth.token", token);
        }
        runnable.run();
    }

    private static HttpServletResponse responseWithBody(StringWriter body) throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        return response;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
