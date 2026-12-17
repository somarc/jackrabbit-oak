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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jackrabbit.oak.segment.http.server.util.ApiErrorUtil;
import java.io.IOException;

/**
 * Simple token-based authentication validator for validator HTTP endpoints.
 * 
 * <p>The token is {@code auth.token} of {@link TokenAuthTuningConfig}, usually
 * {@code $[env:OAK_VALIDATOR_AUTH_TOKEN]}. A validator without a token refuses to start unless
 * {@code auth.required} is {@code false}, which turns authentication off.
 * Clients send the token in the {@code Authorization} header, as the token itself or as
 * {@code Bearer <token>}.
 */
public class AuthTokenValidator {
    
    private static final Logger log = LoggerFactory.getLogger(AuthTokenValidator.class);
    
    private static final String BEARER_PREFIX = "Bearer ";
    
    /**
     * HTTP header name for authorization.
     */
    public static final String AUTHORIZATION_HEADER = "Authorization";
    
    private final String expectedToken;
    private final boolean authEnabled;
    
    /**
     * Initialize the auth token validator from {@link TokenAuthTuningConfig}.
     *
     * @throws IllegalStateException if no token is configured and authentication is required
     */
    public AuthTokenValidator() {
        TokenAuthTuningConfig config = config();
        boolean required = config.auth_required();
        String token = config.auth_token();

        if (token != null && !token.trim().isEmpty()) {
            this.expectedToken = token.trim();
            this.authEnabled = true;
            log.info("🔐 Token-based authentication ENABLED (token configured)");
        } else if (required) {
            throw new IllegalStateException("No validator auth token: set auth.token of "
                + ValidatorConfiguration.pid(TokenAuthTuningConfig.class)
                + " (for example to $[env:OAK_VALIDATOR_AUTH_TOKEN]) to the same value on every validator of the "
                + "cluster, or auth.required to false to run without authentication");
        } else {
            this.expectedToken = null;
            this.authEnabled = false;
            log.warn("🔓 Token-based authentication DISABLED (auth.required=false and no token configured)");
        }
    }

    private static TokenAuthTuningConfig config() {
        return ValidatorConfiguration.current().get(TokenAuthTuningConfig.class);
    }
    
    /**
     * Validate the Authorization header in the request.
     * 
     * <p>If authentication is disabled (no token configured), this always returns true.
     * 
     * @param request HTTP request
     * @param response HTTP response (used to send error if validation fails)
     * @return true if request is authorized, false if authorization failed
     * @throws IOException if an error occurs writing the response
     */
    public boolean validateRequest(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!authEnabled) {
            return true;
        }
        
        // Get Authorization header
        String authHeader = request.getHeader(AUTHORIZATION_HEADER);
        
        if (authHeader == null || authHeader.trim().isEmpty()) {
            log.debug("Missing Authorization header");
            sendUnauthorized(response, "Missing Authorization header");
            return false;
        }
        
        // Compare token (exact match, case-sensitive, constant time)
        String providedToken = presentedToken(authHeader);
        if (!java.security.MessageDigest.isEqual(expectedToken.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                providedToken.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            log.debug("Invalid token provided");
            sendUnauthorized(response, "Invalid credentials");
            return false;
        }
        
        // Token matches
        log.debug("Request authorized");
        return true;
    }
    
    /**
     * Whether a token is required.
     */
    public boolean isEnabled() {
        return authEnabled;
    }

    /** The token in an {@code Authorization} header: the header itself, or what follows {@code Bearer }. */
    static String presentedToken(String authHeader) {
        String value = authHeader.trim();
        if (value.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return value.substring(BEARER_PREFIX.length()).trim();
        }
        return value;
    }

    /**
     * Sends the configured token on a request to another member of this cluster, which shares it. Never use it
     * for another cluster or an external service.
     */
    public static void authorizePeerRequest(java.net.URLConnection connection) {
        String token = config().auth_token();
        if (!token.trim().isEmpty()) {
            // The bare form: members without Bearer support accept only this, so a rolling upgrade keeps working.
            connection.setRequestProperty(AUTHORIZATION_HEADER, token.trim());
        }
    }

    /**
     * Send 401 Unauthorized response.
     */
    private void sendUnauthorized(HttpServletResponse response, String message) throws IOException {
        ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, message);
    }
}
