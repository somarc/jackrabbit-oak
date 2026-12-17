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
import org.apache.jackrabbit.oak.segment.http.server.util.ApiErrorUtil;
import org.apache.jackrabbit.oak.segment.http.server.util.FormatUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** {@code GET|POST /login} and {@code POST /logout}: browser sign-in with the validator token. */
final class BrowserSignIn {

    private static final Logger log = LoggerFactory.getLogger(BrowserSignIn.class);

    static final String LOGIN_PATH = "/login";
    static final String LOGOUT_PATH = "/logout";
    private static final String PAGE_POLICY =
        "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'";

    private final AuthTokenValidator auth;

    BrowserSignIn(AuthTokenValidator auth) {
        this.auth = auth;
    }

    void handlePage(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (unavailable(response)) {
            return;
        }
        writePage(response, HttpServletResponse.SC_OK, next(request.getParameter("next")), null);
    }

    void handleSignIn(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (unavailable(response) || crossOrigin(request, response)) {
            return;
        }
        String next = next(request.getParameter("next"));
        String token = request.getParameter("token");
        if (!auth.tokenMatches(token == null ? null : token.trim())) {
            log.info("Browser sign-in with a wrong token from {}", request.getRemoteAddr());
            writePage(response, HttpServletResponse.SC_UNAUTHORIZED, next, "That is not this validator's token.");
            return;
        }
        response.addHeader("Set-Cookie", auth.browserSession().issue(request.isSecure()));
        redirect(response, next);
    }

    void handleSignOut(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (unavailable(response) || crossOrigin(request, response)) {
            return;
        }
        response.addHeader("Set-Cookie", auth.browserSession().clear(request.isSecure()));
        redirect(response, LOGIN_PATH);
    }

    /** Where to go after signing in: a path on this validator, else {@code /}. */
    static String next(String requested) {
        if (requested == null || !requested.startsWith("/") || requested.startsWith("//")
                || requested.startsWith(LOGIN_PATH)) {
            return "/";
        }
        for (int i = 0; i < requested.length(); i++) {
            char c = requested.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '\\') {
                return "/";
            }
        }
        return requested;
    }

    /** Sends a request away when there is nothing to sign in to; {@code true} when it did. */
    private boolean unavailable(HttpServletResponse response) throws IOException {
        if (!auth.isEnabled()) {
            redirect(response, "/");
            return true;
        }
        if (auth.browserSession() == null) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_NOT_FOUND, "browser_sign_in_off",
                "Browser sign-in is off (auth.browserSession.enabled); send the token in the Authorization header");
            return true;
        }
        return false;
    }

    private static boolean crossOrigin(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (BrowserSession.allowsSessionUse(request)) {
            return false;
        }
        ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_FORBIDDEN, "cross_origin_refused",
            "Sign in and out from this validator's own pages");
        return true;
    }

    private void writePage(HttpServletResponse response, int status, String next, String error) throws IOException {
        String page = template()
            .replace("{{TTL}}", duration(auth.browserSession().ttlSeconds()))
            .replace("{{NEXT}}", FormatUtils.escapeHtml(next))
            .replace("{{ERROR}}", error == null ? "" : "<p class=\"error\" role=\"alert\">" + FormatUtils.escapeHtml(error) + "</p>");
        response.setStatus(status);
        response.setContentType("text/html; charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Security-Policy", PAGE_POLICY);
        response.setHeader("X-Frame-Options", "DENY");
        response.getWriter().write(page);
    }

    static String duration(long seconds) {
        if (seconds % 3600 == 0) {
            return plural(seconds / 3600, "hour");
        }
        return seconds % 60 == 0 ? plural(seconds / 60, "minute") : plural(seconds, "second");
    }

    private static String plural(long count, String unit) {
        return count + " " + unit + (count == 1 ? "" : "s");
    }

    private static void redirect(HttpServletResponse response, String location) {
        response.setStatus(HttpServletResponse.SC_SEE_OTHER);
        response.setHeader("Location", location);
    }

    private String template() throws IOException {
        try (InputStream in = BrowserSignIn.class.getResourceAsStream("/login-template.html")) {
            if (in == null) {
                throw new IOException("Template not found: /login-template.html");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
