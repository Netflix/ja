/*
 * Copyright 2026 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.netflix.tools.ja;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.netflix.tools.json.JsonArray;
import com.netflix.tools.json.JsonNumber;
import com.netflix.tools.json.JsonObject;
import com.netflix.tools.json.JsonString;
import com.netflix.tools.json.JsonValue;

final class FindJsonOutput {
    private FindJsonOutput() {}

    static void write(PrintStream out, List<JsonValue> rows, int status, List<JsonValue> diagnostics) {
        var groups = new LinkedHashMap<Location, Group>();
        for (var row : rows) {
            var location = new Location(row.tryGet("unit").map(JsonValue::asString).orElse(null),
                    fields(row, "origin", "line"), fields(row, "source", "range"));
            groups.computeIfAbsent(location, _ -> new Group(row)).add(row);
        }
        var document = new LinkedHashMap<String, JsonValue>();
        document.put("format", JsonString.of("ja.find"));
        document.put("version", JsonNumber.of(1));
        document.put("results", JsonArray.of(groups.values().stream().map(Group::json).toList()));
        document.put("exitCode", JsonNumber.of(status));
        document.put("diagnostics", JsonArray.of(diagnostics));
        out.println(JsonObject.of(document));
    }

    // These flat location fields need Java value equality rather than JSON object identity.
    private static Map<String, String> fields(JsonValue row, String field, String excluded) {
        var fields = new LinkedHashMap<String, String>();
        row.tryGet(field).ifPresent(value -> value.asMap().forEach((name, member) -> {
            if (!name.equals(excluded)) fields.put(name, member instanceof JsonString ? member.asString()
                    : Integer.toString(member.asInt()));
        }));
        return Map.copyOf(fields);
    }

    private static JsonValue without(JsonValue row, String field, String excluded) {
        return row.tryGet(field).map(value -> {
            var fields = new LinkedHashMap<>(value.asMap());
            fields.remove(excluded);
            return (JsonValue) JsonObject.of(fields);
        }).orElse(null);
    }

    private static JsonValue origin(JsonValue row) {
        var origin = without(row, "origin", "line");
        if (origin == null) return null;
        var fields = new LinkedHashMap<>(origin.asMap());
        var location = fields.get("location");
        var classLocation = fields.get("classLocation");
        if (location != null && classLocation != null && location.asString().equals(classLocation.asString())) {
            fields.remove("classLocation");
        }
        return JsonObject.of(fields);
    }

    private static void copy(JsonValue from, Map<String, JsonValue> to, String field) {
        from.tryGet(field).ifPresent(value -> to.put(field, value));
    }

    private record Location(String unit, Map<String, String> origin, Map<String, String> source) {}

    private static final class Group {
        private final Map<String, JsonValue> header = new LinkedHashMap<>();
        private final List<JsonValue> matches = new ArrayList<>();
        private final StringBuilder block = new StringBuilder();
        private int startLine;
        private int nextLine;

        Group(JsonValue row) {
            copy(row, header, "unit");
            var origin = origin(row);
            if (origin != null) header.put("origin", origin);
            var source = without(row, "source", "range");
            if (source != null) header.put("source", source);
        }

        void add(JsonValue row) {
            int line = row.tryGet("origin").flatMap(origin -> origin.tryGet("line")).map(JsonValue::asInt).orElse(0);
            var match = new LinkedHashMap<String, JsonValue>();
            if (row.tryGet("symbol").isPresent()) {
                copy(row, match, "symbol");
                copy(row, match, "kind");
                row.tryGet("source").ifPresent(source -> {
                    var range = source.get("range");
                    match.put("range", JsonArray.of(List.of(range.get("startLine"), range.get("endLine"))));
                });
            } else if (row.tryGet("caller").isPresent()) {
                match.put("caller", row.get("caller"));
                match.put("callee", row.get("callee"));
            } else if (line > 0 && row.tryGet("content").isPresent()) {
                if (line != nextLine) flush();
                if (startLine == 0) startLine = line;
                else block.append('\n');
                block.append(row.get("content").asString());
                nextLine = line + 1;
                return;
            } else {
                match.put("text", row.tryGet("content").orElseGet(() -> row.get("text")));
            }
            flush();
            if (line > 0) match.put("line", JsonNumber.of(line));
            matches.add(JsonObject.of(match));
        }

        private void flush() {
            if (startLine == 0) return;
            var match = new LinkedHashMap<String, JsonValue>();
            match.put("line", JsonNumber.of(startLine));
            match.put("text", JsonString.of(block.toString()));
            matches.add(JsonObject.of(match));
            block.setLength(0);
            startLine = 0;
            nextLine = 0;
        }

        JsonValue json() {
            flush();
            var group = new LinkedHashMap<>(header);
            group.put("matches", JsonArray.of(matches));
            return JsonObject.of(group);
        }
    }
}
