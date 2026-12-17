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
package org.apache.jackrabbit.oak.segment.http.server.handlers;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.jackrabbit.oak.segment.consensus.config.ConfigProxy;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;

/**
 * The read-only configuration manager at {@code /console/configMgr}, laid out like the Felix Web Console:
 * one row per PID, its properties with value, source and changed-from-default, then the JVM settings.
 */
final class ConfigConsoleView {

    private final ValidatorConfiguration configuration;

    ConfigConsoleView(ValidatorConfiguration configuration) {
        this.configuration = configuration;
    }

    Map<String, String> tokens() {
        List<OsgiConfigApiHandler.PidView> views = OsgiConfigApiHandler.describe(configuration);
        long files = views.stream().filter(v -> v.pid().file() != null).count();
        long properties = 0;
        long changed = 0;
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < views.size(); i++) {
            properties += views.get(i).attributes().size();
            changed += views.get(i).changed();
            renderPid(rows, views.get(i), i);
        }

        Map<String, String> tokens = new LinkedHashMap<>();
        tokens.put("{{CONFIG_DIR_STATLINE}}", configuration.directory() == null
            ? "No configuration directory: every property is at its default."
            : "Configuration read at startup from " + esc(configuration.directory().toString()) + " (" + files
                + " " + ValidatorConfiguration.FILE_SUFFIX + " files). Changes apply on restart.");
        tokens.put("{{CONFIG_STATLINE}}", "Configuration information: " + views.size() + " PIDs, " + files
            + " configured by a file. " + properties + " properties, " + changed + " changed from default.");
        tokens.put("{{CONFIG_ROWS}}", rows.toString());
        tokens.put("{{JVM_ROWS}}", renderJvm(OsgiConfigApiHandler.jvm(System.getProperties(),
            ManagementFactory.getRuntimeMXBean().getInputArguments())));
        return tokens;
    }

    private static void renderPid(StringBuilder html, OsgiConfigApiHandler.PidView view, int index) {
        String zebra = index % 2 == 0 ? "even" : "odd";
        long changed = view.changed();
        html.append("<tr class=\"config-row ").append(zebra).append("\">")
            .append("<td class=\"col_Name\"><span class=\"toggle\" aria-hidden=\"true\"></span>")
            .append("<span class=\"bName\">").append(esc(view.name())).append("</span> ")
            .append("<span class=\"symName\">").append(esc(view.pid().pid())).append("</span></td>")
            .append("<td>").append(view.pid().file() != null ? esc(view.pid().file().getFileName().toString()) : "defaults")
            .append("</td><td class=\"num\">").append(view.attributes().size()).append("</td>")
            .append("<td class=\"num").append(changed > 0 ? " hl" : "").append("\">").append(changed).append("</td></tr>\n");

        html.append("<tr class=\"detail-row ").append(zebra).append("\" hidden><td colspan=\"4\"><div class=\"editor\">");
        if (!view.description().isEmpty()) {
            html.append("<p class=\"configDescription\">").append(esc(view.description())).append("</p>");
        }
        html.append("<table class=\"editorTable\"><tbody>")
            .append(infoRow("PID", "<code>" + esc(view.pid().pid()) + "</code>"))
            .append(infoRow("File", view.pid().file() != null
                ? "<code>" + esc(view.pid().file().toString()) + "</code>"
                : "none: every property is at its default"));
        for (OsgiConfigApiHandler.AttributeView attribute : view.attributes()) {
            renderAttribute(html, attribute);
        }
        html.append("</tbody></table></div></td></tr>\n");
    }

    private static String infoRow(String label, String valueHtml) {
        return "<tr><td class=\"minWidthCell\">" + label + "</td><td class=\"paddedCell\">" + valueHtml + "</td></tr>";
    }

    private static void renderAttribute(StringBuilder html, OsgiConfigApiHandler.AttributeView view) {
        ValidatorConfiguration.Attribute attribute = view.attribute();
        html.append("<tr class=\"prop").append(attribute.changed() ? " changed" : "").append("\">")
            .append("<td class=\"minWidthCell\">").append(esc(view.name())).append("</td><td class=\"paddedCell\">");
        if (attribute.sensitive()) {
            html.append("<span class=\"ro-field redacted\">")
                .append(OsgiConfigApiHandler.isSet(attribute.value()) ? "set (not shown)" : "not set").append("</span>");
        } else {
            html.append("<span class=\"ro-field\">").append(esc(format(attribute.value()))).append("</span>");
        }
        String source = attribute.source().label();
        html.append("<span class=\"flag source-").append(source).append("\">").append(source).append("</span>");
        if (attribute.changed()) {
            html.append("<span class=\"flag changed\">changed from default</span>");
        }
        html.append("<div class=\"topPaddedText\">").append(esc(view.description()))
            .append(" <span class=\"pid\">").append(esc(attribute.id())).append("</span></div>")
            .append("<div class=\"meta\">Type <code>").append(ConfigProxy.typeName(attribute.type()))
            .append("</code> &middot; Default <code>").append(esc(format(attribute.defaultValue())))
            .append("</code></div></td></tr>");
    }

    @SuppressWarnings("unchecked")
    private static String renderJvm(Map<String, Object> jvm) {
        StringBuilder html = new StringBuilder();
        for (Map.Entry<String, Object> property : ((Map<String, Object>) jvm.get("properties")).entrySet()) {
            html.append("<tr><td class=\"minWidthCell\"><code>").append(esc(property.getKey()))
                .append("</code></td><td class=\"paddedCell\"><span class=\"ro-field\">")
                .append(esc(String.valueOf(property.getValue()))).append("</span></td></tr>\n");
        }
        html.append("<tr><td class=\"minWidthCell\">JVM arguments</td><td class=\"paddedCell\">");
        for (String argument : (List<String>) jvm.get("inputArguments")) {
            html.append("<code>").append(esc(argument)).append("</code><br>");
        }
        return html.append("</td></tr>\n").toString();
    }

    static String format(Object value) {
        return value instanceof String[] ? String.join(", ", Arrays.asList((String[]) value)) : String.valueOf(value);
    }

    static String esc(String text) {
        StringBuilder escaped = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            switch (c) {
                case '&': escaped.append("&amp;"); break;
                case '<': escaped.append("&lt;"); break;
                case '>': escaped.append("&gt;"); break;
                case '"': escaped.append("&quot;"); break;
                case '\'': escaped.append("&#39;"); break;
                default: escaped.append(c);
            }
        }
        return escaped.toString();
    }
}
