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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.netflix.tools.json.JsonArray;
import com.netflix.tools.json.JsonNumber;
import com.netflix.tools.json.JsonObject;
import com.netflix.tools.json.JsonString;
import com.netflix.tools.json.JsonValue;

final class InsightJsonOutput {
    private InsightJsonOutput() {}

    static void write(PrintStream out, String format, List<JsonValue> rows, int status, List<JsonValue> diagnostics) {
        var groups = new LinkedHashMap<Location, Group>();
        for (var row : rows) {
            // Source expansions attach file metadata once; the origin identifies every row.
            var location = new Location(row.tryGet("unit").map(JsonValue::asString).orElse(null),
                    fields(row, "origin", "line"), row.tryGet("symbol").isPresent() ? fields(row, "source", "range") : Map.of());
            groups.computeIfAbsent(location, _ -> new Group(row)).add(row);
        }
        var document = new LinkedHashMap<String, JsonValue>();
        document.put("format", JsonString.of(format));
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

    record Declaration(String kind, String symbol, List<Integer> range) {
        String selector() {
            int parameters = kind.equals("method") ? symbol.indexOf('(') : -1;
            return parameters < 0 ? symbol : symbol.substring(0, parameters);
        }

        static Declaration parse(JsonValue value) {
            return new Declaration(value.get("kind").asString(), value.get("symbol").asString(),
                    value.tryGet("range").map(range -> range.asList().stream().map(JsonValue::asInt).toList()).orElse(List.of()));
        }

        JsonValue json() {
            var fields = new LinkedHashMap<String, JsonValue>();
            fields.put("kind", JsonString.of(kind));
            fields.put("symbol", JsonString.of(symbol));
            if (!range.isEmpty()) fields.put("range", JsonArray.of(range.stream().map(JsonNumber::of).toList()));
            return JsonObject.of(fields);
        }
    }

    private record Location(String unit, Map<String, String> origin, Map<String, String> source) {}

    private record SourceLine(int line, String text) {}

    private static final class Group {
        private final Map<String, JsonValue> header = new LinkedHashMap<>();
        private final List<JsonValue> matches = new ArrayList<>();
        private final Set<Declaration> declarations = new LinkedHashSet<>();
        private final Set<SourceLine> sourceLines = new HashSet<>();
        private final StringBuilder block = new StringBuilder();
        private int startLine;
        private int nextLine;

        Group(JsonValue row) {
            copy(row, header, "unit");
            var origin = origin(row);
            if (origin != null) header.put("origin", origin);
        }

        void add(JsonValue row) {
            var sourceInfo = without(row, "source", "range");
            if (sourceInfo != null) header.putIfAbsent("source", sourceInfo);
            row.tryGet("declarations").ifPresent(values -> values.asList().stream()
                    .map(Declaration::parse).forEach(declarations::add));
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
                var content = row.get("content").asString();
                if (!sourceLines.add(new SourceLine(line, content))) return;
                if (line != nextLine) flush();
                if (startLine == 0) startLine = line;
                else block.append('\n');
                block.append(content);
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
            if (!declarations.isEmpty()) group.put("declarations", JsonArray.of(declarations.stream().map(Declaration::json).toList()));
            group.put("matches", JsonArray.of(matches));
            return JsonObject.of(group);
        }
    }
}
