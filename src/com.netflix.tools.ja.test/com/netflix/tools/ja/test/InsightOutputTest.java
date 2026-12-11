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

package com.netflix.tools.ja.test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.spi.ToolProvider;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.tools.OptionChecker;

import com.netflix.tools.ja.CommandRunner;
import com.netflix.tools.ja.JaInvocation;
import com.netflix.tools.ja.ToolCatalog;
import com.netflix.tools.ja.ToolRuntime;
import com.netflix.tools.ja.project.Project;
import com.netflix.tools.ja.project.ProjectAnchor;
import com.netflix.tools.ja.project.ProjectCatalog;
import com.netflix.tools.ja.project.ProjectContext;
import com.netflix.tools.ja.project.ProjectScope;
import com.netflix.tools.ja.project.ProjectSelection.BuildScope;
import com.netflix.tools.ja.project.ProjectSelection.Origin;
import com.netflix.tools.ja.project.ProjectSelection.SelectedProjects;
import com.netflix.tools.ja.project.ProjectType;
import com.netflix.tools.json.Json;
import com.netflix.tools.json.JsonString;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InsightOutputTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulQueriesRetainDiagnostics(boolean global, @TempDir Path directory) throws Exception {
        for (var query : List.of(List.of("doc", "example.Root"), List.of("describe", "type", "example.Root"),
                List.of("describe", "origin", "example.Root"), List.of("find", "callers", "example.Root.run"))) {
            var jist = new ResultJist("{\"text\":\"class example.Root\",\"symbol\":\"example.Root\"}", "class example.Root\n", "Warning: source unavailable", 0);
            var result = run(directory, global, jist, query);
            assertEquals(0, result.status(), result.error());
            assertEquals("class example.Root\n", result.output());
            assertEquals(global ? "ja: :first/main/compile: Warning: source unavailable\n"
                    + "ja: :second/main/compile: Warning: source unavailable\n" : "Warning: source unavailable\n", result.error());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void originRetainsMatchingPartialResults(boolean global, @TempDir Path directory) throws Exception {
        var jist = new ResultJist("{\"text\":\"class example.Root\",\"symbol\":\"example.Root\"},{\"text\":\"class example.Root.Nested\",\"symbol\":\"example.Root.Nested\"}",
                "class example.Root\nclass example.Root.Nested\n", "Error: query interrupted", 2);
        var result = run(directory, global, jist, List.of("describe", "origin", "example.Root"));
        assertEquals(2, result.status());
        assertEquals("class example.Root\n", result.output());
        assertEquals(global ? "ja: :first/main/compile: Error: query interrupted\n"
                + "ja: :second/main/compile: Error: query interrupted\n" : "Error: query interrupted\n", result.error());
    }

    @ParameterizedTest
    @ValueSource(strings = {"type", "file"})
    void descriptionsPreserveSourceOrder(String subject, @TempDir Path directory) throws Exception {
        var lines = IntStream.rangeClosed(1, 12).mapToObj(line -> "example.Root(Root.java:" + line + "): row " + line).toList();
        var rows = IntStream.rangeClosed(1, 12).mapToObj(line -> "{\"text\":\"" + lines.get(line - 1)
                + "\",\"origin\":{\"kind\":\"source\",\"location\":\"/source/Root.java\",\"line\":" + line + "}}")
                .collect(Collectors.joining(","));
        for (boolean global : List.of(false, true)) {
            var result = run(directory, global, new ResultJist(rows, "", "", 0),
                    List.of("describe", subject, "--source", "unit", subject.equals("file") ? "Root.java" : "example.Root"));
            assertEquals(0, result.status(), result.error());
            assertEquals(String.join("\n", lines) + "\n", result.output());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fileOutlinesIncludeCopyableNamesAndBoundedReadLocations(boolean global, @TempDir Path directory) throws Exception {
        var source = directory.resolve("first/src/Store.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package example;

                @Deprecated
                public class Store {
                    private int value;

                    public int save(int input) {
                        return value = input;
                    }

                    public int save(String input) {
                        return save(input.length());
                    }
                }
                """);
        var lines = Files.readAllLines(source);
        var declarations = """
                [{"kind":"class","symbol":"example.Store","range":[3,14]},\
                {"kind":"field","symbol":"example.Store.value","range":[5,5]},\
                {"kind":"method","symbol":"example.Store.save(int)","range":[7,9]},\
                {"kind":"method","symbol":"example.Store.save(String)","range":[11,13]}]
                """.strip();
        var rows = List.of(3, 4, 5, 7, 11).stream().map(line -> "{\"text\":"
                + JsonString.of("example.Store(Store.java:" + line + "): " + lines.get(line - 1))
                + ",\"unit\":\"example.Store\",\"content\":" + JsonString.of(lines.get(line - 1))
                + ",\"origin\":{\"kind\":\"file\",\"location\":" + JsonString.of(source.toString())
                + ",\"line\":" + line + "}"
                + (line == 3 ? ",\"declarations\":" + declarations + ",\"source\":{\"location\":"
                        + JsonString.of(source.toString())
                        + ",\"lineCount\":14,\"range\":{\"startLine\":3,\"endLine\":3}}" : "")
                + "}").collect(Collectors.joining(","));
        var result = run(directory, global, new ResultJist(rows, "", "", 0),
                List.of("describe", "file", "first/src/Store.java"));
        assertEquals(0, result.status(), result.error());
        assertEquals("", result.error());
        assertEquals("""
                first/src/Store.java (14 lines)
                3-14: class example.Store
                3: @Deprecated
                4: public class Store {
                5: field example.Store.value
                5:     private int value;
                7-9: method example.Store.save
                7:     public int save(int input) {
                11-13: method example.Store.save
                11:     public int save(String input) {
                """, result.output());
        assertEquals(1, result.output().lines().filter(line -> line.contains("first/src/Store.java")).count());
        var structured = run(directory, global, new ResultJist(rows, "", "", 0),
                List.of("describe", "file", "first/src/Store.java", "--format=json"));
        assertEquals(0, structured.status(), structured.error());
        var document = Json.parse(structured.output());
        assertEquals("ja.describe", document.get("format").asString());
        var groups = document.get("results").asList();
        assertEquals(1, groups.size());
        var group = groups.getFirst();
        assertEquals(source.toString(), group.get("source").get("location").asString());
        assertEquals(14, group.get("source").get("lineCount").asInt());
        assertEquals(Json.parse(declarations).toString(), group.get("declarations").toString());
        var matches = group.get("matches").asList();
        assertEquals(List.of(3, 7, 11), matches.stream().map(match -> match.get("line").asInt()).toList());
        assertEquals(String.join("\n", lines.subList(2, 5)), matches.getFirst().get("text").asString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fileOutlinesKeepNestedOwnersAndDeclarationsSharingALine(boolean global, @TempDir Path directory) throws Exception {
        var source = directory.resolve("first/Outer.java");
        Files.createDirectories(source.getParent());
        var lines = List.of("class Outer {", "    static class Inner {", "        int x, y;", "        Inner() {}", "    }", "}");
        Files.writeString(source, String.join("\n", lines) + "\n");
        var declarations = """
                [{"kind":"class","symbol":"Outer","range":[1,6]},\
                {"kind":"class","symbol":"Outer.Inner","range":[2,5]},\
                {"kind":"field","symbol":"Outer.Inner.x","range":[3,3]},\
                {"kind":"field","symbol":"Outer.Inner.y","range":[3,3]},\
                {"kind":"method","symbol":"Outer.Inner.new()","range":[4,4]}]
                """.strip();
        var rows = IntStream.rangeClosed(1, 4).mapToObj(line -> "{\"text\":" + JsonString.of(lines.get(line - 1))
                + ",\"unit\":\"Outer\",\"content\":" + JsonString.of(lines.get(line - 1))
                + ",\"origin\":{\"kind\":\"file\",\"location\":" + JsonString.of(source.toString()) + ",\"line\":" + line + "}"
                + (line == 1 ? ",\"declarations\":" + declarations + ",\"source\":{\"location\":"
                        + JsonString.of(source.toString()) + ",\"lineCount\":6,\"range\":{\"startLine\":1,\"endLine\":1}}" : "")
                + "}").collect(Collectors.joining(","));
        var result = run(directory, global, new ResultJist(rows, "", "", 0),
                List.of("describe", "file", "first/Outer.java", "--context=signature"));
        assertEquals(0, result.status(), result.error());
        assertEquals("""
                first/Outer.java (6 lines)
                1-6: class Outer
                1: class Outer {
                2-5: class Outer.Inner
                2:     static class Inner {
                3: field Outer.Inner.x
                3: field Outer.Inner.y
                3:         int x, y;
                4: method Outer.Inner.new
                4:         Inner() {}
                """, result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fileOutlinesRetainTypesStartingOnTheSameLineAsMembers(boolean global, @TempDir Path directory) throws Exception {
        var source = directory.resolve("first/Pair.java");
        Files.createDirectories(source.getParent());
        var signature = "record Pair(int left, int right) {";
        Files.writeString(source, signature + "\n}\n");
        var declarations = """
                [{"kind":"record","symbol":"example.Pair","range":[1,2]},\
                {"kind":"field","symbol":"example.Pair.left","range":[1,1]},\
                {"kind":"field","symbol":"example.Pair.right","range":[1,1]}]
                """.strip();
        var rows = "{\"text\":" + JsonString.of(signature) + ",\"unit\":\"example.Pair\",\"content\":"
                + JsonString.of(signature) + ",\"origin\":{\"kind\":\"file\",\"location\":" + JsonString.of(source.toString())
                + ",\"line\":1},\"declarations\":" + declarations + ",\"source\":{\"location\":" + JsonString.of(source.toString())
                + ",\"lineCount\":2,\"range\":{\"startLine\":1,\"endLine\":1}}}";
        var result = run(directory, global, new ResultJist(rows, "", "", 0),
                List.of("describe", "file", "first/Pair.java"));
        assertEquals(0, result.status(), result.error());
        assertEquals("""
                first/Pair.java (2 lines)
                1-2: record example.Pair
                1: field example.Pair.left
                1: field example.Pair.right
                1: record Pair(int left, int right) {
                """, result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fileOutlinesDoNotInventNativeReadLocations(boolean global, @TempDir Path directory) throws Exception {
        var source = directory.resolve("unavailable/Store.java");
        var declarations = """
                [{"kind":"class","symbol":"example.Store","range":[3,14]}]
                """.strip();
        for (var location : List.of(source.toString(), "jar:file:///unavailable/sources.jar!/example/Store.java")) {
            for (int lineCount : List.of(0, 14)) {
                var rows = "{\"text\":\"original source text\",\"unit\":\"example.Store\",\"content\":\"class Store {\","
                        + "\"origin\":{\"kind\":\"file\",\"location\":" + JsonString.of(location) + ",\"line\":3},"
                        + "\"declarations\":" + declarations + ",\"source\":{\"location\":" + JsonString.of(location)
                        + ",\"lineCount\":" + lineCount + ",\"range\":{\"startLine\":3,\"endLine\":3}}}";
                var result = run(directory, global, new ResultJist(rows, "", "", 0),
                        List.of("describe", "file", "unavailable/Store.java"));
                assertEquals(0, result.status(), result.error());
                assertEquals("class example.Store\n3: class Store {\n", result.output());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"declarations", "usages", "callers", "callees", "supertypes"})
    void expandedSearchesPreserveNumericSourceOrderAndDeduplicateContexts(String question, @TempDir Path directory) throws Exception {
        var lines = IntStream.rangeClosed(1, 12).mapToObj(line -> "example.Root(Root.java:" + line + "): row " + line).toList();
        var rows = IntStream.rangeClosed(1, 12).mapToObj(line -> "{\"text\":\"" + lines.get(line - 1)
                + "\",\"origin\":{\"kind\":\"source\",\"location\":\"/source/Root.java\",\"line\":" + line + "}}")
                .collect(Collectors.joining(","));
        var result = run(directory, true, new ResultJist(rows, "", "", 0),
                List.of("find", question, "example.Root", "--source"));
        assertEquals(0, result.status(), result.error());
        assertEquals(String.join("\n", lines) + "\n", result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expandedSearchesMergeOverlappingExcerptsButRetainDistinctDefinitions(boolean distinctDefinitions,
            @TempDir Path directory) throws Exception {
        var result = run(directory, true, new SourceExcerptJist(distinctDefinitions),
                List.of("find", "callers", "example.Root", "--source"));
        var lines = IntStream.rangeClosed(1, 12).mapToObj(line -> "example.Root(Root.java:" + line + "): row " + line)
                .collect(Collectors.joining("\n", "", "\n"));
        assertEquals(0, result.status(), result.error());
        assertEquals(lines.repeat(distinctDefinitions ? 2 : 1), result.output());
    }

    @ParameterizedTest
    @ValueSource(strings = {"doc", "describe"})
    void documentationRetainsRepeatedSourceLines(String command, @TempDir Path directory) throws Exception {
        var rows = IntStream.rangeClosed(1, 4).mapToObj(line -> "{\"text\":\"example.Root:  *\","
                + "\"origin\":{\"kind\":\"source\",\"location\":\"/source/Root.java\",\"line\":" + line + "}}")
                .collect(Collectors.joining(","));
        var query = command.equals("doc") ? List.of("doc", "example.Root")
                : List.of("describe", "member", "example.Root.run");
        for (boolean global : List.of(false, true)) {
            var literal = "example.Root:  *\n".repeat(4);
            var result = run(directory, global, new ResultJist(rows, literal, "", 0), query);
            assertEquals(0, result.status(), result.error());
            assertEquals(literal, result.output());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"doc", "describe"})
    void systemDescriptionsRetainImageIdentityAndBlockOrder(String command, @TempDir Path directory) throws Exception {
        var query = command.equals("doc") ? List.of("doc", "java.lang.String") : List.of("describe", "module", "java.base");
        var result = run(directory, true, new SystemJist(), query);
        assertEquals(0, result.status(), result.error());
        assertEquals("""
                java.base@21/module-info(module-info.java:1): module java.base {
                java.base@21/module-info(module-info.java:2): }
                java.base@25/module-info(module-info.java:1): module java.base {
                java.base@25/module-info(module-info.java:2): }
                """, result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void originSelectionUsesUndecoratedSymbolIdentity(boolean global, @TempDir Path directory) throws Exception {
        var text = "class example.lib/example.Root(library.jar)";
        var rows = "{\"text\":\"" + text + "\",\"symbol\":\"example.Root\"},"
                + "{\"text\":\"class example.lib/example.Root.Nested(library.jar)\",\"symbol\":\"example.Root.Nested\"}";
        var jist = new ResultJist(rows, text + "\nclass example.lib/example.Root.Nested(library.jar)\n", "", 0);

        var result = run(directory, global, jist, List.of("describe", "origin", "example.Root"));

        assertEquals(0, result.status(), result.error());
        assertEquals(text + "\n", result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void originDeduplicationRetainsDistinctDefinitions(boolean global, @TempDir Path directory) throws Exception {
        var text = "class example.Root(library.jar)";
        var rows = List.of("first", "second", "first").stream()
                .map(root -> "{\"text\":\"" + text + "\",\"symbol\":\"example.Root\",\"origin\":{\"kind\":\"archive\","
                        + "\"location\":\"jar:file:///sources.jar!/example/Root.java\","
                        + "\"classLocation\":\"jar:file:///" + root + "/library.jar!/example/Root.class\"}}")
                .collect(Collectors.joining(","));
        var result = run(directory, global, new ResultJist(rows, "", "", 0), List.of("describe", "origin", "example.Root"));

        assertEquals(0, result.status(), result.error());
        assertEquals((text + "\n").repeat(2), result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void implementationSelectionUsesUndecoratedSymbolIdentity(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new SelectionJist(), List.of("find", "impl", "example.Root"));

        assertEquals(0, result.status(), result.error());
        assertEquals("class implementation/example.Child\n", result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonGroupsSourceWithoutRepeatingPrefixesAndOrigins(boolean global, @TempDir Path directory) throws Exception {
        var rows = IntStream.rangeClosed(1, 12).mapToObj(line -> "{\"text\":\"decorated row " + line
                + "\",\"unit\":\"example.Root\",\"content\":\"row " + line
                + "\",\"origin\":{\"kind\":\"file\",\"location\":\"/source/Root.java\","
                + "\"classLocation\":\"/source/Root.java\",\"line\":" + line + "}}")
                .collect(Collectors.joining(","));
        var result = run(directory, global, new ResultJist(rows, "", "", 0),
                List.of("find", "declarations", "Root", "--context", "--format", "json"));
        assertEquals(0, result.status(), result.error());
        var output = Json.parse(result.output());
        assertEquals("ja.find", output.get("format").asString());
        assertEquals(1, output.get("version").asInt());
        assertEquals(0, output.get("exitCode").asInt());
        assertTrue(output.get("diagnostics").asList().isEmpty(), result.output());
        var groups = output.get("results").asList();
        assertEquals(1, groups.size(), result.output());
        var group = groups.getFirst();
        assertEquals("example.Root", group.get("unit").asString());
        assertFalse(group.get("origin").tryGet("line").isPresent());
        assertTrue(group.get("origin").tryGet("classLocation").isEmpty(), result.output());
        var blocks = group.get("matches").asList();
        assertEquals(1, blocks.size(), result.output());
        assertEquals(1, blocks.getFirst().get("line").asInt());
        assertEquals(IntStream.rangeClosed(1, 12).mapToObj(line -> "row " + line).collect(Collectors.joining("\n")),
                blocks.getFirst().get("text").asString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonKeepsSelectedDeclarationsSeparateFromExpandedSource(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new ResultJist(sourceDeclarationRows(), "", "", 0),
                List.of("find", "declarations", "run", "--context=unit", "--format", "json"));
        assertEquals(0, result.status(), result.error());
        var groups = Json.parse(result.output()).get("results").asList();
        assertEquals(1, groups.size(), result.output());
        var group = groups.getFirst();
        assertEquals("example.Outer", group.get("unit").asString());
        var declarations = group.get("declarations").asList();
        assertEquals(2, declarations.size(), result.output());
        assertEquals(List.of("example.Outer.Inner.run()", "example.Outer.Inner.run(int)"),
                declarations.stream().map(value -> value.get("symbol").asString()).toList());
        for (int index = 0; index < declarations.size(); index++) {
            var declaration = declarations.get(index);
            assertEquals("method", declaration.get("kind").asString());
            assertEquals(4 + index * 4, declaration.get("range").get(0).asInt());
            assertEquals(6 + index * 4, declaration.get("range").get(1).asInt());
        }
        var blocks = group.get("matches").asList();
        assertEquals(1, blocks.size(), result.output());
        assertEquals(1, blocks.getFirst().get("line").asInt());
        assertEquals(IntStream.rangeClosed(1, 12).mapToObj(line -> "row " + line).collect(Collectors.joining("\n")),
                blocks.getFirst().get("text").asString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void declarationMetadataDoesNotChangeTextOrDeduplication(boolean global, @TempDir Path directory) throws Exception {
        var expected = IntStream.rangeClosed(1, 12).mapToObj(line -> "decorated row " + line + "\n")
                .collect(Collectors.joining());
        var result = run(directory, global, new ResultJist(sourceDeclarationRows(), expected, "", 0),
                List.of("find", "declarations", "run", "--context=unit"));
        assertEquals(0, result.status(), result.error());
        assertEquals(expected, result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memberDescriptionsIdentifyReusableSelectorsBeforeTheirSource(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new ResultJist(memberDescriptionRows(), "", "", 0),
                List.of("describe", "member", "example.Outer"));
        assertEquals(0, result.status(), result.error());
        assertEquals("""
                method example.Outer.Inner.new
                example.Outer(Outer.java:4): /** Construct. */
                example.Outer(Outer.java:5): public Inner() {}
                method example.Outer.Inner.run
                example.Outer(Outer.java:8): /** Run. */
                example.Outer(Outer.java:9): public void run() {}
                example.Outer(Outer.java:12): /** Run with input. */
                example.Outer(Outer.java:13): public void run(String input) {}
                field example.Outer.Inner.VALUE
                example.Outer(Outer.java:16): public static int VALUE;
                """, result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonKeepsFileMetadataWithTheWholeSourceExcerpt(boolean global, @TempDir Path directory) throws Exception {
        for (int metadataLine : List.of(1, 2)) {
            var content = "\"content\":\"row " + metadataLine + "\"";
            var rows = sourceDeclarationRows().replace(content, content + ",\"source\":{\"location\":\"/source/Outer.java\","
                    + "\"lineCount\":12,\"range\":{\"startLine\":" + metadataLine + ",\"endLine\":" + metadataLine + "}}");
            var result = run(directory, global, new ResultJist(rows, "", "", 0),
                    List.of("find", "declarations", "run", "--context=unit", "--format=json"));
            assertEquals(0, result.status(), result.error());
            var groups = Json.parse(result.output()).get("results").asList();
            assertEquals(1, groups.size(), result.output());
            var group = groups.getFirst();
            assertEquals("/source/Outer.java", group.get("source").get("location").asString());
            assertEquals(12, group.get("source").get("lineCount").asInt());
            assertEquals(2, group.get("declarations").asList().size());
            var matches = group.get("matches").asList();
            assertEquals(1, matches.size(), result.output());
            assertEquals(1, matches.getFirst().get("line").asInt());
            assertEquals(IntStream.rangeClosed(1, 12).mapToObj(line -> "row " + line).collect(Collectors.joining("\n")),
                    matches.getFirst().get("text").asString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expandedMemberDescriptionsIdentifySelectionWithoutChangingTheUnit(boolean global, @TempDir Path directory) throws Exception {
        for (var scope : List.of("type", "unit")) {
            var result = run(directory, global, new ResultJist(sourceDeclarationRows(), "", "", 0),
                    List.of("describe", "member", "example.Outer.Inner.run", "--context=" + scope));
            assertEquals(0, result.status(), result.error());
            var source = IntStream.rangeClosed(1, 12).mapToObj(line -> "decorated row " + line + "\n")
                    .collect(Collectors.joining());
            assertEquals("method example.Outer.Inner.run\n" + source, result.output());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memberSelectorsRetainDistinctResolutionOrigins(boolean global, @TempDir Path directory) throws Exception {
        var rows = List.of("first", "second").stream()
                .map(root -> memberDescriptionRows().replace("/source/Outer.java", "/" + root + "/Outer.java"))
                .collect(Collectors.joining(","));
        var result = run(directory, global, new ResultJist(rows, "", "", 0),
                List.of("describe", "member", "example.Outer"));
        assertEquals(0, result.status(), result.error());
        for (var label : List.of("method example.Outer.Inner.new", "method example.Outer.Inner.run", "field example.Outer.Inner.VALUE")) {
            assertEquals(2, result.output().lines().filter(label::equals).count(), result.output());
        }
        assertEquals(20, result.output().lines().count(), result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memberSelectorsRetainPartialResultsAndFailureStatus(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new ResultJist(memberDescriptionRows(), "", "search interrupted", 2),
                List.of("describe", "member", "example.Outer"));
        assertEquals(2, result.status());
        assertTrue(result.error().contains("search interrupted"), result.error());
        assertTrue(result.output().startsWith("method example.Outer.Inner.new\n"), result.output());
        assertTrue(result.output().endsWith("example.Outer(Outer.java:16): public static int VALUE;\n"), result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonMemberDescriptionsRetainDocsOverloadsAndNestedSelectors(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new ResultJist(memberDescriptionRows(), "", "", 0),
                List.of("describe", "member", "--format", "json", "example.Outer"));
        assertEquals(0, result.status(), result.error());
        var document = Json.parse(result.output());
        assertEquals("ja.describe", document.get("format").asString());
        assertEquals(1, document.get("version").asInt());
        assertEquals(0, document.get("exitCode").asInt());
        assertTrue(document.get("diagnostics").asList().isEmpty());
        var groups = document.get("results").asList();
        assertEquals(1, groups.size());
        var group = groups.getFirst();
        assertEquals("example.Outer", group.get("unit").asString());
        assertEquals("/source/Outer.java", group.get("origin").get("location").asString());
        assertEquals(List.of("example.Outer.Inner.new()", "example.Outer.Inner.run()",
                "example.Outer.Inner.run(String)", "example.Outer.Inner.VALUE"),
                group.get("declarations").asList().stream().map(value -> value.get("symbol").asString()).toList());
        var matches = group.get("matches").asList();
        assertEquals(List.of(4, 8, 12, 16), matches.stream().map(value -> value.get("line").asInt()).toList());
        assertEquals("/** Construct. */\npublic Inner() {}", matches.getFirst().get("text").asString());
        assertEquals(List.of(13, 13), group.get("declarations").get(2).get("range").asList().stream()
                .map(value -> value.asInt()).toList());
        assertFalse(result.output().contains("example.Outer(Outer.java:"), result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonMemberExpansionReusesTheFindGrouping(boolean global, @TempDir Path directory) throws Exception {
        for (var scope : List.of("definition", "type", "unit")) {
            var description = run(directory, global, new ResultJist(sourceDeclarationRows(), "", "", 0),
                    List.of("describe", "member", "example.Outer.Inner.run", "--context=" + scope, "--format=json"));
            var search = run(directory, global, new ResultJist(sourceDeclarationRows(), "", "", 0),
                    List.of("find", "declarations", "run", "--context=" + scope, "--format=json"));
            assertEquals(0, description.status(), description.error());
            assertEquals(0, search.status(), search.error());
            var groups = Json.parse(description.output()).get("results");
            assertEquals(Json.parse(search.output()).get("results").toString(), groups.toString());
            assertEquals(2, groups.get(0).get("declarations").asList().size());
            assertEquals(12, groups.get(0).get("matches").get(0).get("text").asString().lines().count());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonDescriptionsRetainPartialResultsAndDiagnostics(boolean global, @TempDir Path directory) throws Exception {
        for (int status : List.of(0, 2)) {
            var result = run(directory, global, new ResultJist(memberDescriptionRows(), "", "search interrupted", status),
                    List.of("describe", "member", "example.Outer", "--format", "json"));
            assertEquals(status, result.status());
            assertTrue(result.error().contains("search interrupted"), result.error());
            var document = Json.parse(result.output());
            assertEquals(status, document.get("exitCode").asInt());
            assertFalse(document.get("results").asList().isEmpty());
            var diagnostics = document.get("diagnostics").asList();
            assertFalse(diagnostics.isEmpty());
            assertTrue(diagnostics.stream().allMatch(value -> value.get("kind").asString().equals(status == 0 ? "warning" : "error")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonDescriptionsReportInvalidProviderOutput(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new ResultJist("invalid", "", "", 0),
                List.of("describe", "member", "example.Outer", "--format=json"));
        assertEquals(2, result.status());
        var document = Json.parse(result.output());
        assertEquals(2, document.get("exitCode").asInt());
        assertTrue(document.get("results").asList().isEmpty());
        assertTrue(document.get("diagnostics").get(0).get("message").asString().contains("Invalid jist JSON"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void describeFormatsSupportEverySubjectWithoutChangingDefaultText(boolean global, @TempDir Path directory) throws Exception {
        var rows = "{\"text\":\"example.Root\",\"symbol\":\"example.Root\",\"kind\":\"class\"}";
        for (var subject : List.of("module", "type", "member", "file", "types", "origin")) {
            var provider = new ResultJist(rows, "example.Root\n", "", 0);
            var implicit = run(directory, global, provider, List.of("describe", subject, "example.Root"));
            var explicit = run(directory, global, provider, List.of("describe", subject, "--format=text", "example.Root"));
            assertEquals(0, implicit.status(), implicit.error());
            assertEquals(implicit, explicit);
            var structured = run(directory, global, provider, List.of("describe", subject, "example.Root", "--format=json"));
            assertEquals(0, structured.status(), structured.error());
            var document = Json.parse(structured.output());
            assertEquals("ja.describe", document.get("format").asString());
            assertEquals("example.Root", document.get("results").get(0).get("matches").get(0).get("symbol").asString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonSimpleTypeDescriptionsRetainResolvedSymbolsAndFailures(boolean global, @TempDir Path directory) throws Exception {
        var rows = "{\"text\":\"example.Root\",\"symbol\":\"example.Root\",\"kind\":\"class\"}";
        for (int status : List.of(0, 2)) {
            var result = run(directory, global, new ResultJist(rows, "", status == 0 ? "" : "lookup failed", status),
                    List.of("describe", "type", "Root", "--format=json"));
            assertEquals(status, result.status(), result.error());
            var document = Json.parse(result.output());
            assertEquals("ja.describe", document.get("format").asString());
            assertEquals(status, document.get("exitCode").asInt());
            assertEquals("example.Root", document.get("results").get(0).get("matches").get(0).get("symbol").asString());
            assertEquals(status != 0, !document.get("diagnostics").asList().isEmpty());
        }
    }

    private static String memberDescriptionRows() {
        var lines = List.of(4, 5, 8, 9, 12, 13, 16);
        var contents = List.of("/** Construct. */", "public Inner() {}", "/** Run. */", "public void run() {}",
                "/** Run with input. */", "public void run(String input) {}", "public static int VALUE;");
        var declarations = """
                [{"kind":"method","symbol":"example.Outer.Inner.new()","range":[5,5]},\
                {"kind":"method","symbol":"example.Outer.Inner.run()","range":[9,9]},\
                {"kind":"method","symbol":"example.Outer.Inner.run(String)","range":[13,13]},\
                {"kind":"field","symbol":"example.Outer.Inner.VALUE","range":[16,16]}]
                """.strip();
        return IntStream.range(0, lines.size()).mapToObj(index -> "{\"text\":\"example.Outer(Outer.java:" + lines.get(index)
                + "): " + contents.get(index) + "\",\"unit\":\"example.Outer\",\"content\":\"" + contents.get(index)
                + "\",\"origin\":{\"kind\":\"file\",\"location\":\"/source/Outer.java\",\"line\":" + lines.get(index) + "}"
                + (index == 0 ? ",\"declarations\":" + declarations : "") + "}").collect(Collectors.joining(","));
    }

    private static String sourceDeclarationRows() {
        var rows = new ArrayList<String>();
        for (int line = 1; line <= 12; line++) {
            rows.add("{\"text\":\"decorated row " + line + "\",\"unit\":\"example.Outer\",\"content\":\"row " + line
                    + "\",\"origin\":{\"kind\":\"file\",\"location\":\"/source/Outer.java\",\"line\":" + line + "}"
                    + (line == 1 ? ",\"declarations\":[{\"kind\":\"method\",\"symbol\":\"example.Outer.Inner.run()\",\"range\":[4,6]}]" : "")
                    + "}");
        }
        rows.add(rows.getFirst().replace("run()", "run(int)").replace("[4,6]", "[8,10]"));
        return String.join(",", rows);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonRetainsCallDirectionAndPartialFailures(boolean global, @TempDir Path directory) throws Exception {
        var row = """
                {"text":"decorated call","unit":"example.Caller","caller":"example.Caller.run()",\
                "callee":"example.Target.work()","origin":{"kind":"file","location":"/source/Caller.java","line":4}}
                """;
        var result = run(directory, global, new ResultJist(row, "", "search interrupted", 2),
                List.of("find", "callers", "example.Target.work", "--format=json"));
        assertEquals(2, result.status());
        var output = Json.parse(result.output());
        assertEquals(2, output.get("exitCode").asInt());
        var match = output.get("results").get(0).get("matches").get(0);
        assertEquals("example.Caller.run()", match.get("caller").asString());
        assertEquals("example.Target.work()", match.get("callee").asString());
        assertEquals(4, match.get("line").asInt());
        assertTrue(match.tryGet("text").isEmpty(), result.output());
        var diagnostics = output.get("diagnostics").asList();
        assertEquals(global ? 2 : 1, diagnostics.size(), result.output());
        assertEquals("error", diagnostics.getFirst().get("kind").asString());
        assertEquals("search interrupted", diagnostics.getFirst().get("message").asString());
        if (global) assertEquals(":first/main/compile", diagnostics.getFirst().get("project").asString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonKeepsDeclarationRangesAndDistinctDefinitions(boolean global, @TempDir Path directory) throws Exception {
        var rows = List.of("first", "second").stream().map(root -> "{\"text\":\"decorated symbol\",\"kind\":\"method\","
                + "\"symbol\":\"example.Root.work()\",\"origin\":{\"kind\":\"archive\",\"location\":\"/" + root + "/library.jar\"},"
                + "\"source\":{\"location\":\"jar:file:///sources.jar!/example/Root.java\",\"lineCount\":40,"
                + "\"range\":{\"startLine\":12,\"endLine\":17}}}").collect(Collectors.joining(","));
        var result = run(directory, global, new ResultJist(rows, "", "", 0),
                List.of("find", "declarations", "work", "--format", "json"));
        assertEquals(0, result.status(), result.error());
        var groups = Json.parse(result.output()).get("results").asList();
        assertEquals(2, groups.size(), result.output());
        for (var group : groups) {
            assertEquals(40, group.get("source").get("lineCount").asInt());
            var matches = group.get("matches").asList();
            assertEquals(1, matches.size(), result.output());
            assertEquals("example.Root.work()", matches.getFirst().get("symbol").asString());
            assertEquals("method", matches.getFirst().get("kind").asString());
            assertEquals(12, matches.getFirst().get("range").get(0).asInt());
            assertEquals(17, matches.getFirst().get("range").get(1).asInt());
            assertTrue(matches.getFirst().tryGet("text").isEmpty(), result.output());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonEmptySearchIsACompleteSuccessfulDocument(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new ResultJist("", "", "", 0),
                List.of("find", "usages", "example.Root", "--format", "json"));
        assertEquals(0, result.status(), result.error());
        var output = Json.parse(result.output());
        assertTrue(output.get("results").asList().isEmpty());
        assertTrue(output.get("diagnostics").asList().isEmpty());
        assertEquals(0, output.get("exitCode").asInt());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitTextFormatRetainsExistingRendering(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new ResultJist("{\"text\":\"existing text\"}", "existing text\n", "", 0),
                List.of("find", "callers", "example.Root.run", "--format", "text"));
        assertEquals(0, result.status(), result.error());
        assertEquals("existing text\n", result.output());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonRetainsSourceGapsEmptyLinesAndEscapes(boolean global, @TempDir Path directory) throws Exception {
        var rows = List.of(
                "{\"text\":\"first\",\"unit\":\"Root\",\"content\":\"\",\"origin\":{\"kind\":\"file\",\"line\":1}}",
                "{\"text\":\"second\",\"unit\":\"Root\",\"content\":\"same\",\"origin\":{\"kind\":\"file\",\"line\":2}}",
                "{\"text\":\"fourth\",\"unit\":\"Root\",\"content\":\"same\",\"origin\":{\"kind\":\"file\",\"line\":4}}",
                "{\"text\":\"fifth\",\"unit\":\"Root\",\"content\":\"a \\\"quote\\\" and \\\\ slash\",\"origin\":{\"kind\":\"file\",\"line\":5}}");
        var result = run(directory, global, new ResultJist(String.join(",", rows), "", "", 0),
                List.of("find", "usages", "Root", "--context", "--format", "json"));
        assertEquals(0, result.status(), result.error());
        var matches = Json.parse(result.output()).get("results").get(0).get("matches").asList();
        assertEquals(2, matches.size(), result.output());
        assertEquals(1, matches.getFirst().get("line").asInt());
        assertEquals("\nsame", matches.getFirst().get("text").asString());
        assertEquals(4, matches.getLast().get("line").asInt());
        assertEquals("same\na \"quote\" and \\ slash", matches.getLast().get("text").asString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonImplementationSearchReportsLookupFailures(boolean global, @TempDir Path directory) throws Exception {
        var result = run(directory, global, new ResultJist("", "", "lookup failed", 9),
                List.of("find", "impl", "example.Root", "--format", "json"));
        assertEquals(9, result.status());
        var output = Json.parse(result.output());
        assertEquals(9, output.get("exitCode").asInt());
        assertTrue(output.get("results").asList().isEmpty());
        assertEquals("lookup failed", output.get("diagnostics").get(0).get("message").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"impl", "callers"})
    void jsonPreservesImplementationSelectionAndSystemImageIdentity(String question, @TempDir Path directory) throws Exception {
        var result = run(directory, true, question.equals("impl") ? new SelectionJist() : new SystemJist(),
                List.of("find", question, "example.Root", "--format", "json"));
        assertEquals(0, result.status(), result.error());
        var groups = Json.parse(result.output()).get("results").asList();
        if (question.equals("impl")) {
            assertEquals(1, groups.size(), result.output());
            assertEquals("example.Child", groups.getFirst().get("matches").get(0).get("symbol").asString());
        } else {
            assertEquals(2, groups.size(), result.output());
            assertEquals(List.of("21", "25"), groups.stream().map(group -> group.get("origin").get("version").asString()).toList());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jsonRetainsDistinctBinaryOriginsForSharedSource(boolean global, @TempDir Path directory) throws Exception {
        var rows = List.of("first", "second", "first").stream().map(root -> "{\"text\":\"same source\",\"unit\":\"Root\","
                + "\"content\":\"class Root {}\",\"origin\":{\"kind\":\"archive\",\"location\":\"jar:file:///sources.jar!/Root.java\","
                + "\"classLocation\":\"jar:file:///" + root + "/library.jar!/Root.class\",\"line\":4}}")
                .collect(Collectors.joining(","));
        var result = run(directory, global, new ResultJist(rows, "", "", 0),
                List.of("find", "declarations", "Root", "--context", "--format", "json"));
        assertEquals(0, result.status(), result.error());
        var groups = Json.parse(result.output()).get("results").asList();
        assertEquals(2, groups.size(), result.output());
        assertEquals(List.of("jar:file:///first/library.jar!/Root.class", "jar:file:///second/library.jar!/Root.class"),
                groups.stream().map(group -> group.get("origin").get("classLocation").asString()).toList());
    }

    private static final class SelectionJist implements ToolProvider, OptionChecker {
        @Override public String name() { return "jist"; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--class-path", "--format" -> 1;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            boolean selection = arguments.contains("-l");
            if (!selection) {
                assertEquals("example.Root", arguments.get(arguments.indexOf("--subtypes") + 1));
            }
            var text = selection ? "class example.lib@1.2.3/example.Root(library.jar)" : "class implementation/example.Child";
            if (arguments.contains("--format")) {
                out.println("{\"format\":\"jist\",\"version\":1,\"results\":[{\"text\":\"" + text + "\",\"symbol\":\""
                        + (selection ? "example.Root" : "example.Child") + "\"}],\"exitCode\":0}");
            } else {
                out.println(text);
            }
            return 0;
        }
    }

    private static Result run(Path directory, boolean global, ToolProvider jist, List<String> arguments) throws Exception {
        var first = new Project(":first", Files.createDirectories(directory.resolve("first")),
                List.of(new ProjectScope.Gradle("main", "compile")));
        var second = new Project(":second", Files.createDirectories(directory.resolve("second")),
                List.of(new ProjectScope.Gradle("main", "compile")));
        var context = new ProjectContext(new ProjectCatalog(new ProjectAnchor(ProjectType.GRADLE, directory), List.of(first, second)),
                global ? new BuildScope() : new SelectedProjects(first.targets(), Origin.REQUESTED));
        var parsed = JaInvocation.parse(directory, arguments.toArray(String[]::new));
        var invocation = new JaInvocation(parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(), parsed.requestedProjects(), Optional.of(context));
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        int status = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new ResolutionJig(), jist),
                new ToolCatalog(List.of()), () -> null).run(invocation, InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));
        return new Result(status, output.toString(), errors.toString());
    }

    private record Result(int status, String output, String error) {}

    private record ResultJist(String rows, String text, String diagnostic, int status) implements ToolProvider, OptionChecker {
        @Override public String name() { return "jist"; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--class-path", "--format" -> 1;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            if (List.of(args).contains("--format")) {
                out.println("{\"format\":\"jist\",\"version\":1,\"results\":[" + rows + "],\"exitCode\":" + status + "}");
            } else {
                out.print(text);
            }
            if (!diagnostic.isEmpty()) err.println(diagnostic);
            return status;
        }
    }

    private record SourceExcerptJist(boolean distinctDefinitions) implements ToolProvider, OptionChecker {
        @Override public String name() { return "jist"; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--class-path", "--format" -> 1;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            boolean first = arguments.get(arguments.indexOf("--class-path") + 1).equals(":first");
            String definition = distinctDefinitions ? first ? "first" : "second" : "shared";
            int start = distinctDefinitions || !first ? 1 : 7;
            int end = distinctDefinitions || first ? 12 : 9;
            var rows = IntStream.rangeClosed(start, end).mapToObj(line -> "{\"text\":\"example.Root(Root.java:" + line
                    + "): row " + line + "\",\"origin\":{\"kind\":\"source\",\"location\":\"/source/Root.java\","
                    + "\"classLocation\":\"/" + definition + "/Root.class\",\"line\":" + line + "}}")
                    .collect(Collectors.joining(","));
            return new ResultJist(rows, "", "", 0).run(out, err, args);
        }
    }

    private static final class SystemJist implements ToolProvider, OptionChecker {
        @Override public String name() { return "jist"; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--class-path", "--format" -> 1;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            var version = arguments.get(arguments.indexOf("--class-path") + 1).equals(":first") ? "21" : "25";
            var origin = "\"origin\":{\"kind\":\"system\",\"system\":\"jdk-" + version + "\",\"module\":\"java.base\",\"version\":\"" + version + "\"}";
            out.println("{\"format\":\"jist\",\"version\":1,\"results\":["
                    + "{\"text\":\"java.base@" + version + "/module-info(module-info.java:1): module java.base {\"," + origin + "},"
                    + "{\"text\":\"java.base@" + version + "/module-info(module-info.java:2): }\"," + origin + "}]}");
            return 0;
        }
    }

    private static final class ResolutionJig implements ToolProvider {
        @Override public String name() { return "jig"; }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            out.println("--class-path\n" + arguments.get(arguments.indexOf("--project-path") + 1));
            return 0;
        }
    }
}
