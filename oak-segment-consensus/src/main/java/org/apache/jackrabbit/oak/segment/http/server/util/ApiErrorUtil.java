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
package org.apache.jackrabbit.oak.segment.http.server.util;

import jakarta.servlet.http.HttpServletResponse;
import org.apache.jackrabbit.oak.segment.consensus.mount.MountReadFailures;
import org.eclipse.jetty.http.HttpException;

import java.io.IOException;
import java.io.PrintWriter;

import static org.apache.jackrabbit.oak.segment.http.server.util.FormatUtils.escapeJson;

/**
 * Standard JSON error response utility for API endpoints.
 */
public final class ApiErrorUtil {

    private ApiErrorUtil() {
    }

    public static void sendJsonError(HttpServletResponse response, int statusCode, String message) throws IOException {
        sendJsonError(response, statusCode, defaultCode(statusCode), message);
    }

    public static void sendJsonError(HttpServletResponse response, int statusCode, String code, String message) throws IOException {
        if (statusCode == HttpServletResponse.SC_INTERNAL_SERVER_ERROR) {
            MountReadFailures.Answer remote = MountReadFailures.failureAnswer();
            if (remote != null) {
                statusCode = HttpServletResponse.SC_SERVICE_UNAVAILABLE;
                code = remote.code();
                message = remote.message();
                response.setHeader("Retry-After", "1");
            }
        }
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setStatus(statusCode);

        try (PrintWriter writer = response.getWriter()) {
            writer.write(errorJson(statusCode, code, message));
        }
    }

    /** The JSON body of an error response; a null code is derived from the status. */
    public static String errorJson(int statusCode, String code, String message) {
        return "{\"success\":false,"
            + "\"error\":\"" + escapeJson(message) + "\","
            + "\"code\":\"" + escapeJson(code != null ? code : defaultCode(statusCode)) + "\","
            + "\"status\":" + statusCode + ","
            + "\"timestamp\":" + System.currentTimeMillis()
            + "}";
    }

    /**
     * Answers a request that failed with {@code e}: with Jetty's 4xx when Jetty could not parse the request (a
     * malformed form, multipart body or query string), anywhere in the cause chain, otherwise 500 with
     * {@code failure} (if not null) before the exception's message.
     */
    public static void sendFailure(HttpServletResponse response, Throwable e, String failure) throws IOException {
        HttpException malformed = malformedRequest(e);
        if (malformed != null) {
            sendJsonError(response, malformed.getCode(), malformed.getCode() == HttpServletResponse.SC_BAD_REQUEST
                ? "malformed_request" : null, "Malformed request: " + malformed.getReason());
        } else {
            sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                failure != null ? failure + ": " + e.getMessage() : e.getMessage());
        }
    }

    /** Jetty's exception for a request it could not parse, found in the cause chain, or null. */
    public static HttpException malformedRequest(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpException && ((HttpException) t).getCode() >= 400 && ((HttpException) t).getCode() < 500) {
                return (HttpException) t;
            }
        }
        return null;
    }

    private static String defaultCode(int statusCode) {
        switch (statusCode) {
            case HttpServletResponse.SC_BAD_REQUEST:
                return "bad_request";
            case HttpServletResponse.SC_UNAUTHORIZED:
                return "unauthorized";
            case HttpServletResponse.SC_FORBIDDEN:
                return "forbidden";
            case HttpServletResponse.SC_NOT_FOUND:
                return "not_found";
            case HttpServletResponse.SC_CONFLICT:
                return "conflict";
            case HttpServletResponse.SC_GONE:
                return "gone";
            case HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE:
                return "request_too_large";
            case HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE:
                return "unsupported_media_type";
            case HttpServletResponse.SC_SERVICE_UNAVAILABLE:
                return "service_unavailable";
            case HttpServletResponse.SC_INTERNAL_SERVER_ERROR:
                return "internal_error";
            default:
                return "error";
        }
    }
}
