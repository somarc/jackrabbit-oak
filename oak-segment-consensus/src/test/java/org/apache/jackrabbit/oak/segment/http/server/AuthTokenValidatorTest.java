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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URLConnection;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
