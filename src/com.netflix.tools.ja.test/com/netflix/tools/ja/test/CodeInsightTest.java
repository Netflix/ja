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
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.spi.ToolProvider;
import javax.tools.OptionChecker;

import com.netflix.tools.cli.CommandLine.Completion;
import com.netflix.tools.cli.CommandLine.CompletionRequest;
import com.netflix.tools.cli.CommandLine.ToolInvocation;
import com.netflix.tools.ja.Command;
import com.netflix.tools.ja.Command.Category;
import com.netflix.tools.ja.CommandRunner;
import com.netflix.tools.ja.ToolCatalog;
import com.netflix.tools.ja.Ja;
import com.netflix.tools.ja.JaInvocation;
import com.netflix.tools.ja.ToolRuntime;
import com.netflix.tools.ja.project.Project;
import com.netflix.tools.ja.project.ProjectAnchor;
import com.netflix.tools.ja.project.ProjectCatalog;
import com.netflix.tools.ja.project.ProjectContext;
import com.netflix.tools.ja.project.ProjectScope;
import com.netflix.tools.ja.project.ProjectSelection.BuildScope;
import com.netflix.tools.ja.project.ProjectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodeInsightTest {
    @Test
    void describesExplicitSubjectKindsAndFindsExplicitRelationships() throws Exception {
        for (var command : List.of("describe", "find")) {
            var subjects = command.equals("describe") ? List.of("module", "type", "member", "file", "types", "origin")
                    : List.of("declarations", "usages", "callers", "callees", "impl", "supertypes");
            for (var subject : subjects) {
                var invocation = JaInvocation.parse(Path.of(""), new String[] {"-p", ":client", command, subject, "example.Store"});
                assertEquals(command, invocation.command().commandName());
                assertEquals(Category.DEVELOPMENT, invocation.command().category());
                assertEquals(List.of(":client"), invocation.requestedProjects());
                assertEquals(List.of(), invocation.rootModules());
            }
        }
    }

    @Test
    void requiresAnExplicitQuestionAndSingleSubject() {
        for (var arguments : List.of(List.of("describe"), List.of("describe", "example.Store"), List.of("describe", "type"),
                List.of("describe", "--module", "example.app"), List.of("find", "implementations", "example.Store"),
                List.of("find", "impl"), List.of("find", "usages", "One", "Two"), List.of("find", "--callers", "example.Store.run"))) {
            assertThrows(IllegalArgumentException.class, () -> JaInvocation.parse(Path.of(""), arguments.toArray(String[]::new)), arguments.toString());
        }
    }

    @Test
    void completesSubjectKindsAndQuestions() {
        assertEquals(List.of("file", "member", "module", "origin", "type", "types"), complete(List.of("describe"), ""));
        assertEquals(List.of("callees", "callers", "declarations", "impl", "supertypes", "usages"), complete(List.of("find"), ""));
        assertEquals(List.of("impl"), complete(List.of("find"), "im"));
    }

    @Test
    void findSourceOptionsPreserveTheSelectedQuestionAndSubject() throws Exception {
        for (var question : List.of("declarations", "usages", "callers", "callees", "impl", "supertypes")) {
            var scopes = question.equals("usages") ? List.of("body", "signature", "doc", "definition", "type", "unit")
                    : List.of("none", "body", "signature", "doc", "definition", "symbol", "type", "unit");
            var options = new ArrayList<>(List.of(List.of("--context"), List.of("-c"), List.of("--source"), List.of("-s")));
            for (var scope : scopes) {
                for (var option : List.of("--context", "-c", "--source", "-s")) {
                    options.add(List.of(option, scope));
                    options.add(List.of(option + "=" + scope));
                }
            }
            for (var option : options) {
                for (boolean before : List.of(false, true)) {
                    var arguments = new ArrayList<>(List.of("find", question, "--project-only"));
                    if (before) arguments.addAll(option);
                    arguments.add("example.Store.save");
                    if (!before) arguments.addAll(option);
                    var invocation = JaInvocation.parse(Path.of(""), arguments.toArray(String[]::new));
                    var request = assertInstanceOf(Command.Find.class, invocation.command()).request();
                    assertEquals(question, request.question().name().toLowerCase());
                    assertEquals("example.Store.save", request.target());
                    String scope = option.size() == 2 ? option.getLast()
                            : option.getFirst().contains("=") ? option.getFirst().split("=", 2)[1] : "definition";
                    assertEquals(Optional.of(scope), request.sourceScope());
                }
            }
        }
    }

    @Test
    void completesFindSourceScopesAndSubjects(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        for (var question : List.of("declarations", "usages", "callers", "callees", "impl", "supertypes")) {
            assertEquals(List.of("type"), complete(List.of("find", question, "--context"), "ty"));
            var scope = new CompletionRequest(new ToolInvocation(directory, List.of("find", question)), "--context=def");
            assertEquals(List.of("--context=definition"), Ja.complete(scope, ToolRuntime.of()).stream()
                    .map(Completion::value).toList(), question);
            if (question.equals("declarations")) continue;
            for (var options : List.of(List.of("--source"), List.of("-s"), List.of("--source=type"),
                    List.of("--project-only", "--source", "definition"))) {
                var arguments = new ArrayList<>(List.of("find", question));
                arguments.addAll(options);
                var jist = new Probe("jist");
                var request = new CompletionRequest(new ToolInvocation(directory, arguments), "java.lang.Str");
                assertEquals(List.of("java.lang.String"), Ja.complete(request, ToolRuntime.of(new Probe("jig"), jist)).stream()
                        .map(Completion::value).toList(), arguments.toString());
                assertEquals("java.lang.Str", jist.arguments.getLast());
            }
        }
    }

    @Test
    void findFormatsDoNotChangeTheQuestionSubjectOrSourceScope() throws Exception {
        for (var question : List.of("declarations", "usages", "callers", "callees", "impl", "supertypes")) {
            for (var format : List.of("text", "json")) {
                for (var option : List.of(List.of("--format", format), List.of("--format=" + format))) {
                    for (boolean before : List.of(false, true)) {
                        var arguments = new ArrayList<>(List.of("find", question, "--project-only", "-c", "type"));
                        if (before) arguments.addAll(option);
                        arguments.add("example.Store.save");
                        if (!before) arguments.addAll(option);
                        var parsed = JaInvocation.parse(Path.of(""), arguments.toArray(String[]::new));
                        var request = assertInstanceOf(Command.Find.class, parsed.command()).request();
                        assertEquals(format.toUpperCase(java.util.Locale.ROOT), request.format().name());
                        assertEquals("example.Store.save", request.target());
                        assertEquals(Optional.of("type"), request.sourceScope());
                        assertEquals("PROJECT", request.search().name());
                    }
                }
            }
            assertEquals(List.of("json"), complete(List.of("find", question, "--format"), "j"));
            var request = new CompletionRequest(new ToolInvocation(List.of("find", question)), "--format=j");
            assertEquals(List.of("--format=json"), Ja.complete(request, ToolRuntime.of()).stream().map(Completion::value).toList());
        }
    }

    @Test
    void advertisesContextWithoutAdvertisingCompatibilityAliases() {
        for (var command : List.of(List.of("describe", "member"), List.of("find", "callers"))) {
            var request = new CompletionRequest(new ToolInvocation(command), "-");
            var names = Ja.complete(request, ToolRuntime.of()).stream().map(Completion::value).toList();
            assertTrue(names.containsAll(List.of("--context", "-c")), names.toString());
            assertFalse(names.contains("--source"), names.toString());
            assertFalse(names.contains("-s"), names.toString());
        }
    }

    @Test
    void completesFileSubjectsRelativeToTheWorkingDirectory(@TempDir Path directory) throws Exception {
        Files.createDirectories(directory.resolve("src/example"));
        Files.writeString(directory.resolve("src/example/Store.java"), "class Store {}");
        Files.writeString(directory.resolve("src/example/ignored.txt"), "text");
        for (var prefix : List.of("src/example/", "./src/example/", directory.resolve("src/example") + "/")) {
            var request = new CompletionRequest(new ToolInvocation(directory, List.of("describe", "file")), prefix);
            assertEquals(List.of(prefix + "Store.java"), Ja.complete(request, ToolRuntime.of()).stream().map(Completion::value).toList());
        }
        var request = new CompletionRequest(new ToolInvocation(directory, List.of("describe", "file")), "");
        assertEquals(List.of("src/"), Ja.complete(request, ToolRuntime.of()).stream().map(Completion::value).toList());
    }

    @Test
    void delegatesQuestionsWithTheSelectedCompilationContext(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        Files.writeString(directory.resolve("module-info.hash"), "");
        for (var query : List.of(
                List.of("describe", "module", "java.base"), List.of("describe", "type", "java.lang.String"),
                List.of("describe", "member", "java.lang.String.repeat"), List.of("describe", "file", "Example.java"),
                List.of("describe", "types", "Example.java"), List.of("describe", "origin", "java.lang.String"),
                List.of("find", "usages", "java.lang.String"),
                List.of("find", "callers", "java.lang.String.repeat"), List.of("find", "callees", "java.lang.String.repeat"),
                List.of("find", "impl", "java.lang.Runnable"), List.of("find", "supertypes", "java.lang.String"))) {
            var jist = new Probe("jist");
            var jig = new Probe("jig");
            var tools = ToolRuntime.of(jig, jist);
            var output = new ByteArrayOutputStream();
            var errors = new ByteArrayOutputStream();
            int result = new CommandRunner(ModuleLayer.boot(), tools, new ToolCatalog(List.of()), () -> null).run(
                    JaInvocation.parse(directory, query.toArray(String[]::new)), InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));
            assertEquals(0, result, errors.toString());
            var expected = new ArrayList<>(List.of("--module-source-path", "example.app=" + directory, "--module", "example.app"));
            if (query.getFirst().equals("describe")) {
                if (!query.get(1).equals("types")) expected.addAll(List.of("--format", "json"));
                if (query.get(1).equals("types")) expected.add("--referenced-types");
                else if (query.get(1).equals("origin")) expected.addAll(List.of("-l", "--source", "none", "--show-origin", "--visibility", "all"));
                else {
                    if (query.get(1).equals("module")) expected.addAll(List.of("--kind", "module"));
                    else if (query.get(1).equals("member")) expected.addAll(List.of("--kind", "method", "--kind", "field", "--visibility", "all"));
                    else expected.addAll(List.of("--kind", "type", "--kind", "method", "--kind", "field"));
                    expected.addAll(List.of("--source", switch (query.get(1)) {
                        case "module" -> "definition";
                        case "member" -> "doc";
                        default -> "signature";
                    }));
                }
            } else {
                expected.add("--exclude-system-modules");
                if (query.get(1).equals("impl")) expected.addAll(List.of("--visibility", "all"));
                expected.add(query.get(1).equals("impl") ? "--subtypes" : "--" + query.get(1));
            }
            boolean sourceFile = query.get(1).equals("file") || query.get(1).equals("types") && query.getLast().endsWith(".java");
            expected.add(sourceFile ? directory.resolve("Example.java").toString() : query.getLast());
            assertEquals(expected, jist.arguments, query.toString());
            assertEquals(query.get(1).equals("impl") ? 2 : 1, jist.invocations.size(), query.toString());
        }
    }

    @Test
    void usageKindsFilterContainingDeclarationsAndPreserveContext(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        for (var kindOptions : List.of(List.of("--kind", "method"), List.of("--kind=method"),
                List.of("--kind", "method", "--kind", "field"))) {
            for (var format : List.of("text", "json")) {
                var arguments = new ArrayList<>(List.of("find", "usages", "--project-only", "--context", "signature",
                        "--format", format));
                arguments.addAll(kindOptions);
                arguments.add("example.Marker");
                var parsed = JaInvocation.parse(directory, arguments.toArray(String[]::new));
                var request = assertInstanceOf(Command.Find.class, parsed.command()).request();
                var kinds = kindOptions.size() == 4 ? List.of("method", "field") : List.of("method");
                assertEquals(kinds, request.kinds());
                var jist = new Probe("jist");
                var errors = new ByteArrayOutputStream();
                int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist),
                        new ToolCatalog(List.of()), () -> null).run(parsed, InputStream.nullInputStream(),
                                new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors));
                assertEquals(0, result, errors.toString());
                var expected = new ArrayList<>(List.of("--usages", "example.Marker"));
                kinds.forEach(kind -> expected.addAll(List.of("--kind", kind)));
                expected.addAll(List.of("--source", "signature"));
                assertEquals(expected, jist.arguments.subList(jist.arguments.indexOf("--usages"), jist.arguments.size()));
            }
        }
    }

    @Test
    void completesUsageKindsAndTargetsIndependently(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        assertEquals(List.of("method"), complete(List.of("find", "usages", "--kind"), "met"));
        assertEquals(List.of("signature"), complete(List.of("find", "usages", "--context"), "sig"));
        for (var options : List.of(List.of("--kind", "method"), List.of("--kind=method", "--context", "signature"))) {
            var arguments = new ArrayList<>(List.of("find", "usages"));
            arguments.addAll(options);
            var jist = new Probe("jist");
            var request = new CompletionRequest(new ToolInvocation(directory, arguments), "java.lang.Str");
            assertEquals(List.of("java.lang.String"), Ja.complete(request, ToolRuntime.of(new Probe("jig"), jist)).stream()
                    .map(Completion::value).toList());
            assertEquals(List.of("--usages", "java.lang.Str"), jist.arguments.subList(jist.arguments.size() - 2, jist.arguments.size()));
        }
    }

    @Test
    void bareSourceReadsTheSelectedDeclaration(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        for (var subject : List.of("module", "type", "member", "file")) {
            String target = subject.equals("file") ? "Store.java" : "example.Store.save";
            for (var option : List.of("--source", "-s")) {
                for (var tail : List.of(List.of(option, target), List.of(target, option))) {
                    var arguments = new ArrayList<>(List.of("describe", subject));
                    arguments.addAll(tail);
                    var jist = new Probe("jist");
                    var errors = new ByteArrayOutputStream();
                    int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist),
                            new ToolCatalog(List.of()), () -> null).run(
                                    JaInvocation.parse(directory, arguments.toArray(String[]::new)),
                                    InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors));
                    assertEquals(0, result, errors.toString());
                    assertEquals(List.of("--source", "definition", subject.equals("file") ? directory.resolve(target).toString() : target),
                            jist.arguments.subList(jist.arguments.size() - 3, jist.arguments.size()), arguments.toString());
                }
            }
        }
    }

    @Test
    void sourceScopesExpandTheSelectedSubjectInItsCompilationContext(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        for (var subject : List.of("module", "type", "member", "file")) {
            String target = subject.equals("file") ? "Example.java" : "example.Store.run";
            for (var scope : List.of("none", "body", "signature", "doc", "definition", "symbol", "type", "unit")) {
                for (var options : List.of(List.of("--source", scope), List.of("--source=" + scope), List.of("-s", scope), List.of("-s=" + scope))) {
                    for (boolean optionsFirst : List.of(true, false)) {
                        var query = new ArrayList<>(List.of("describe", subject));
                        if (!optionsFirst) query.add(target);
                        query.addAll(options);
                        if (optionsFirst) query.add(target);
                        var jist = new Probe("jist");
                        var errors = new ByteArrayOutputStream();

                        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist),
                                new ToolCatalog(List.of()), () -> null).run(
                                        JaInvocation.parse(directory, query.toArray(String[]::new)),
                                        InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()),
                                        new PrintStream(errors));

                        assertEquals(0, result, errors.toString());
                        var expected = new ArrayList<>(List.of("--module-source-path", "example.app=" + directory,
                                "--module", "example.app", "--format", "json"));
                        expected.addAll(switch (subject) {
                            case "module" -> List.of("--kind", "module");
                            case "member" -> List.of("--kind", "method", "--kind", "field", "--visibility", "all");
                            default -> List.of("--kind", "type", "--kind", "method", "--kind", "field");
                        });
                        expected.addAll(List.of("--source", scope,
                                subject.equals("file") ? directory.resolve(target).toString() : target));
                        assertEquals(expected, jist.arguments, query.toString());
                    }
                }
            }
        }
    }

    @Test
    void readsAttachedDependencySourceAtTheSelectedScope(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}\n");
        var sources = Files.createDirectories(directory.resolve("dependency-sources"));
        var source = Files.createDirectories(sources.resolve("dependency")).resolve("Library.java");
        Files.writeString(source, """
                package dependency;
                import java.util.List;
                public class Library {
                    /** Read the attached values. */
                    public List<String> load() {
                        return List.of("attached");
                    }
                }
                class Companion {}
                """);
        var classes = Files.createDirectories(directory.resolve("dependency-classes"));
        var errors = new ByteArrayOutputStream();
        var diagnostics = new PrintWriter(errors, true);
        assertEquals(0, ToolProvider.findFirst("javac").orElseThrow()
                .run(diagnostics, diagnostics, "-d", classes.toString(), source.toString()), errors.toString());
        var archive = directory.resolve("library.jar");
        var sourceArchive = directory.resolve("library-sources.jar");
        var jar = ToolProvider.findFirst("jar").orElseThrow();
        assertEquals(0, jar.run(diagnostics, diagnostics, "--create", "--file", archive.toString(),
                "-C", classes.toString(), "."), errors.toString());
        assertEquals(0, jar.run(diagnostics, diagnostics, "--create", "--file", sourceArchive.toString(),
                "-C", sources.toString(), "."), errors.toString());
        var jig = new Probe("jig");
        jig.resolvedArguments = List.of("--class-path", archive.toString(), "--source-path", sourceArchive.toString());
        var tools = ToolRuntime.of(jig, ToolProvider.findFirst("jist").orElseThrow());

        for (List<String> options : List.of(List.<String>of(), List.of("--source"), List.of("-s"),
                List.of("--source", "definition"), List.of("--source", "type"), List.of("--source", "unit"))) {
            String scope = options.isEmpty() ? "doc" : options.size() == 1 ? "definition" : options.getLast();
            var arguments = new ArrayList<>(List.of("describe", "member", "dependency.Library.load"));
            arguments.addAll(options);
            var output = new ByteArrayOutputStream();
            int result = new CommandRunner(ModuleLayer.boot(), tools, new ToolCatalog(List.of()), () -> null).run(
                    JaInvocation.parse(directory, arguments.toArray(String[]::new)),
                    InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));

            assertEquals(0, result, errors.toString());
            assertEquals("", errors.toString());
            var text = output.toString();
            assertTrue(text.contains("Read the attached values."), text);
            assertEquals(!scope.equals("doc"), text.contains("return List.of(\"attached\");"), text);
            assertEquals(scope.equals("type") || scope.equals("unit"), text.contains("public class Library {"), text);
            assertEquals(scope.equals("unit"), text.contains("import java.util.List;"), text);
            assertEquals(scope.equals("unit"), text.contains("class Companion {}"), text);
        }
    }

    @Test
    void validatesSourceScopeSelection() {
        for (var tail : List.of(
                List.of("member", "--source", "unknown", "example.Store.run"),
                List.of("member", "--source"),
                List.of("member", "--source="),
                List.of("member", "--source", "definition", "--source", "unit", "example.Store.run"),
                List.of("types", "--source", "definition", "example.Store"),
                List.of("origin", "--source", "definition", "example.Store"))) {
            var arguments = new ArrayList<>(List.of("describe"));
            arguments.addAll(tail);
            assertThrows(IllegalArgumentException.class,
                    () -> JaInvocation.parse(Path.of(""), arguments.toArray(String[]::new)), arguments.toString());
        }
    }

    @Test
    void completesSourceScopesAndSubjects(@TempDir Path directory) throws Exception {
        var scopes = List.of("body", "definition", "doc", "none", "signature", "symbol", "type", "unit");
        for (var subject : List.of("module", "type", "member", "file")) {
            for (var option : List.of("--source", "-s")) {
                assertEquals(scopes, complete(List.of("describe", subject, option), ""));
                assertEquals(scopes, complete(List.of("describe", subject, "example.Store", option), ""));
                assertEquals(List.of("definition", "doc"), complete(List.of("describe", subject, option), "d"));
            }
        }
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        var jist = new Probe("jist");
        var tools = ToolRuntime.of(new Probe("jig"), jist);
        Files.writeString(directory.resolve("Store.java"), "class Store {}");
        for (var options : List.of(List.of("--source"), List.of("-s"), List.of("--source", "definition"),
                List.of("--source=type"), List.of("-s", "unit"), List.of("-s=definition"))) {
            var arguments = new ArrayList<>(List.of("-p", "app", "describe", "member"));
            arguments.addAll(options);
            var request = new CompletionRequest(new ToolInvocation(directory, arguments), "java.lang.Str");
            assertEquals(List.of("java.lang.String"), Ja.complete(request, tools).stream().map(Completion::value).toList());
            assertEquals(List.of("__complete", "--module-source-path", "example.app=" + directory,
                    "--module", "example.app", "-C", directory.toString(),
                    "--kind", "method", "--kind", "field", "--visibility", "all", "java.lang.Str"), jist.arguments);

            arguments = new ArrayList<>(List.of("describe", "file"));
            arguments.addAll(options);
            request = new CompletionRequest(new ToolInvocation(directory, arguments), "Sto");
            assertEquals(List.of("Store.java"), Ja.complete(request, ToolRuntime.of()).stream().map(Completion::value).toList());
        }
    }

    @Test
    void findsDeclarationsByNameAndKind(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        var jist = new Probe("jist");
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        JaInvocation.parse(directory,
                                new String[] {"find", "declarations", "--kind", "type", "Queue"}),
                        InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()),
                        new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals(List.of(
                "--module-source-path", "example.app=" + directory,
                "--module", "example.app",
                "--exclude-system-modules",
                "-l", "--source", "none", "--visibility", "all",
                "--kind", "type", "-e", "\\QQueue\\E"), jist.arguments);
    }

    @Test
    void declarationExpressionsComposeWithOwnersAndCaseOptions(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        for (var options : List.of(
                List.of("-i", "-e", "^get.*Count$", "example.Counter"),
                List.of("example.Counter", "--ignore-case", "--regexp", "^get.*Count$"),
                List.of("--ignore-case", "--regexp=^get.*Count$", "example.Counter"))) {
            var query = new ArrayList<>(List.of("find", "declarations"));
            query.addAll(options);
            var jist = new Probe("jist");
            var errors = new ByteArrayOutputStream();
            int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist),
                    new ToolCatalog(List.of()), () -> null).run(
                            JaInvocation.parse(directory, query.toArray(String[]::new)),
                            InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()),
                            new PrintStream(errors));
            assertEquals(0, result, errors.toString());
            assertEquals(List.of("--module-source-path", "example.app=" + directory,
                    "--module", "example.app", "--exclude-system-modules",
                    "-l", "--source", "none", "--visibility", "all", "-i", "-e", "^get.*Count$",
                    "example.Counter"), jist.arguments);
        }
    }

    @Test
    void declarationExpressionOptionsAreCompleted() {
        for (var prefix : List.of("--reg", "--ignore-")) {
            var request = new CompletionRequest(new ToolInvocation(List.of("find", "declarations")), prefix);
            assertEquals(List.of(prefix.equals("--reg") ? "--regexp" : "--ignore-case"),
                    Ja.complete(request, ToolRuntime.of()).stream().map(Completion::value).toList());
        }
    }

    @Test
    void describeFormatOptionsAreParsedAndCompleted() throws Exception {
        for (var subject : List.of("module", "type", "member", "file", "types", "origin")) {
            for (var format : List.of("json", "text")) {
                for (var options : List.of(List.of("--format", format), List.of("--format=" + format))) {
                    for (boolean before : List.of(false, true)) {
                        var arguments = new ArrayList<>(List.of("describe", subject));
                        if (before) arguments.addAll(options);
                        arguments.add("example.Store");
                        if (!before) arguments.addAll(options);
                        var parsed = JaInvocation.parse(Path.of(""), arguments.toArray(String[]::new));
                        var request = assertInstanceOf(Command.Describe.class, parsed.command()).request();
                        assertEquals("example.Store", request.target());
                        assertEquals(format.toUpperCase(java.util.Locale.ROOT), request.format().name());
                    }
                }
            }
            assertEquals(List.of("json", "text"), complete(List.of("describe", subject, "--format"), ""));
            var completion = new CompletionRequest(new ToolInvocation(List.of("describe", subject)), "--format=j");
            assertEquals(List.of("--format=json"), Ja.complete(completion, ToolRuntime.of()).stream().map(Completion::value).toList());
            for (var arguments : List.of(List.of("describe", subject, "--format", "yaml", "example.Store"),
                    List.of("describe", subject, "--format"))) {
                assertThrows(IllegalArgumentException.class, () -> JaInvocation.parse(Path.of(""), arguments.toArray(String[]::new)));
            }
        }
    }

    @Test
    void describeTargetsAreCompletedAfterFormatOptions(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        Files.writeString(directory.resolve("module-info.hash"), "");
        for (var subject : List.of("module", "type", "member", "types", "origin")) {
            for (var options : List.of(List.of("--format", "json"), List.of("--format=json"))) {
                var arguments = new ArrayList<>(List.of("describe", subject));
                arguments.addAll(options);
                var request = new CompletionRequest(new ToolInvocation(directory, arguments), "java.lang.Str");
                assertEquals(List.of("java.lang.String"), Ja.complete(request, ToolRuntime.of(new Probe("jig"), new Probe("jist")))
                        .stream().map(Completion::value).toList());
            }
        }
    }

    @Test
    void findSearchBoundariesAreExplicitAndComplete() throws Exception {
        for (var question : List.of("declarations", "usages", "callers", "callees", "impl", "supertypes")) {
            for (var option : List.of("", "--project-only", "--all")) {
                var arguments = new ArrayList<>(List.of("find", question));
                if (!option.isEmpty()) arguments.add(option);
                arguments.add("example.Store");
                var parsed = JaInvocation.parse(Path.of(""), arguments.toArray(String[]::new));
                var request = assertInstanceOf(Command.Find.class, parsed.command()).request();
                assertEquals(switch (option) {
                    case "--project-only" -> "PROJECT";
                    case "--all" -> "ALL";
                    default -> "APPLICATION";
                }, request.search().name(), arguments.toString());
            }
            var completion = new CompletionRequest(new ToolInvocation(List.of("find", question)), "--p");
            assertEquals(List.of("--project-only"), Ja.complete(completion, ToolRuntime.of()).stream()
                    .map(Completion::value).toList());
        }
    }

    @Test
    void findSearchOptionsRestrictProjectOrIncludeSystemCode(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        for (var query : List.of(
                List.of("find", "callers", "example.Target.run"),
                List.of("find", "callers", "--project-only", "example.Target.run"),
                List.of("find", "callers", "--all", "example.Target.run"))) {
            var jist = new Probe("jist");
            var errors = new ByteArrayOutputStream();

            int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist),
                    new ToolCatalog(List.of()), () -> null).run(
                            JaInvocation.parse(directory, query.toArray(String[]::new)),
                            InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()),
                            new PrintStream(errors));

            assertEquals(0, result, errors.toString());
            assertEquals(query.contains("--project-only"), jist.arguments.contains("--exclude-application-classes"), query.toString());
            assertEquals(!query.contains("--all"), jist.arguments.contains("--exclude-system-modules"), query.toString());
        }
    }

    @Test
    void semanticCompletionUsesTheSelectedProjectContext(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        Files.writeString(directory.resolve("module-info.hash"), "");
        var jist = new Probe("jist");
        var tools = ToolRuntime.of(new Probe("jig"), jist);
        for (var query : List.of(
                List.of("describe", "module", "--kind", "module"), List.of("describe", "type", "--kind", "type"),
                List.of("describe", "member", "--kind", "method", "--kind", "field", "--visibility", "all"),
                List.of("describe", "types", "--kind", "type"), List.of("describe", "origin"),
                List.of("find", "usages", "--usages"),
                List.of("find", "callers", "--callers"), List.of("find", "callees", "--callees"),
                List.of("find", "impl", "--kind", "type", "--kind", "method"),
                List.of("find", "supertypes", "--supertypes"))) {
            var arguments = new ArrayList<>(List.of("-p", "app"));
            arguments.addAll(query.subList(0, 2));
            var request = new CompletionRequest(new ToolInvocation(directory, arguments), "java.lang.Str");
            assertEquals(List.of("java.lang.String"), Ja.complete(request, tools).stream().map(Completion::value).toList());
            var expected = new ArrayList<>(List.of("__complete", "--module-source-path", "example.app=" + directory, "--module", "example.app", "-C", directory.toString()));
            expected.addAll(query.subList(2, query.size()));
            expected.add("java.lang.Str");
            assertEquals(expected, jist.arguments, query.toString());
        }
    }

    @Test
    void buildInsightQueriesEveryContextConcurrentlyAndMergesResults(@TempDir Path directory) throws Exception {
        var first = Files.createDirectories(directory.resolve("first"));
        var second = Files.createDirectories(directory.resolve("second"));
        var context = new ProjectContext(
                new ProjectCatalog(
                        new ProjectAnchor(ProjectType.GRADLE, directory),
                        List.of(
                                new Project(":first", first, List.of(new ProjectScope.Gradle("main", "compile"))),
                                new Project(":second", second, List.of(new ProjectScope.Gradle("main", "compile"))))),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, new String[] {"find", "callers", "example.Target.run"});
        var invocation = new JaInvocation(
                parsed.workingDirectory(),
                parsed.verbose(),
                parsed.command(),
                parsed.moduleSourcePath(),
                parsed.rootModules(),
                parsed.resolutionArguments(),
                parsed.toolArguments(),
                parsed.requestedProjects(),
                Optional.of(context));
        var jist = new ConcurrentJist(2);
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new GlobalJig(), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        invocation, InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals("result :first\nresult :second\nshared result\n", output.toString());
        assertEquals(2, jist.invocations.size());
        for (var arguments : jist.invocations) {
            assertTrue(arguments.contains("--exclude-system-modules"), arguments.toString());
            assertFalse(arguments.contains("--exclude-application-classes"), arguments.toString());
            assertEquals(List.of("--format", "json", "--callers", "example.Target.run"),
                    arguments.subList(arguments.indexOf("--format"), arguments.size()));
        }
    }

    @Test
    void globalDeclarationSearchTreatsNoMatchesAsAnEmptyResult(@TempDir Path directory) throws Exception {
        var first = Files.createDirectories(directory.resolve("first"));
        var second = Files.createDirectories(directory.resolve("second"));
        var context = new ProjectContext(
                new ProjectCatalog(
                        new ProjectAnchor(ProjectType.GRADLE, directory),
                        List.of(
                                new Project(":first", first, List.of(new ProjectScope.Gradle("main", "compile"))),
                                new Project(":second", second, List.of(new ProjectScope.Gradle("main", "compile"))))),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, new String[] {"find", "declarations", "Missing"});
        var invocation = new JaInvocation(
                parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(),
                parsed.requestedProjects(), Optional.of(context));
        var jist = new NotFoundJist();
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new GlobalJig(), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        invocation, InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals("", output.toString());
        assertEquals("", errors.toString());
        assertEquals(2, jist.invocations.size());
    }

    @Test
    void globalDeclarationSearchRendersBoundedSourceLocations(@TempDir Path directory) throws Exception {
        var first = Files.createDirectories(directory.resolve("first"));
        var second = Files.createDirectories(directory.resolve("second"));
        var source = Files.createDirectories(directory.resolve("src/example")).resolve("Root.java");
        Files.writeString(source, """
                package example;
                class Root {
                    void run() {}
                }
                """);
        var context = new ProjectContext(
                new ProjectCatalog(
                        new ProjectAnchor(ProjectType.GRADLE, directory),
                        List.of(
                                new Project(":first", first, List.of(new ProjectScope.Gradle("main", "compile"))),
                                new Project(":second", second, List.of(new ProjectScope.Gradle("main", "compile"))))),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, new String[] {"find", "declarations", "Root"});
        var invocation = new JaInvocation(
                parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(),
                parsed.requestedProjects(), Optional.of(context));
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new GlobalJig(), new SourceRangeJist(source)),
                new ToolCatalog(List.of()), () -> null).run(
                        invocation, InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals("src/example/Root.java:2-4 of 4: class example.Root\n", output.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"find", "origin", "type", "member", "module", "file", "doc"})
    void globalSearchesScanIdenticalExternalAndSystemInputsOnce(String command, @TempDir Path directory) throws Exception {
        boolean origin = command.equals("origin");
        var first = Files.createDirectories(directory.resolve("first"));
        var second = Files.createDirectories(directory.resolve("second"));
        var context = new ProjectContext(
                new ProjectCatalog(
                        new ProjectAnchor(ProjectType.GRADLE, directory),
                        List.of(
                                new Project(":first", first, List.of(new ProjectScope.Gradle("main", "compile"))),
                                new Project(":second", second, List.of(new ProjectScope.Gradle("main", "compile"))))),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, coordinatedQuery(command, "java.lang.String"));
        var invocation = new JaInvocation(
                parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(),
                parsed.requestedProjects(), Optional.of(context));
        var jist = new ConcurrentJist(2, true);
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new SharedResolutionJig(), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        invocation, InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals(origin
                ? "class java.base@25/java.lang.String(jrt:/java.base/java/lang/String.class)\n"
                : "java.base@25/java.lang.String(String.java:4034): java.lang.String.indent(int) -> java.lang.String.repeat(int)\n",
                output.toString());
        assertEquals(2, jist.invocations.size());
        assertEquals(1, jist.invocations.stream().filter(arguments -> arguments.contains("--exclude-application-classes")).count());
        assertEquals(1, jist.invocations.stream().filter(arguments -> arguments.contains("--exclude-system-modules")).count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"find", "origin", "type", "member", "module", "file", "doc"})
    void globalSearchesScanOverlappingPathsOnce(String command, @TempDir Path directory) throws Exception {
        var first = Files.createDirectories(directory.resolve("first"));
        var second = Files.createDirectories(directory.resolve("second"));
        var context = new ProjectContext(
                new ProjectCatalog(
                        new ProjectAnchor(ProjectType.GRADLE, directory),
                        List.of(
                                new Project(":first", first, List.of(new ProjectScope.Gradle("main", "compile"))),
                                new Project(":second", second, List.of(new ProjectScope.Gradle("main", "compile"))))),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, coordinatedQuery(command, "example.Root"));
        var invocation = new JaInvocation(
                parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(),
                parsed.requestedProjects(), Optional.of(context));
        var jist = new ConcurrentJist(2);
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new OverlappingResolutionJig(directory), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        invocation, InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()),
                        new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals(2, jist.invocations.size());
        var excluded = jist.invocations.stream()
                .filter(arguments -> arguments.contains("--exclude-path"))
                .map(arguments -> arguments.get(arguments.indexOf("--exclude-path") + 1))
                .toList();
        assertEquals(List.of(directory + java.io.File.pathSeparator
                + directory.resolve("shared.jar") + java.io.File.pathSeparator
                + directory.resolve("shared-sources.jar")), excluded);
        for (var arguments : jist.invocations) {
            var classPath = arguments.get(arguments.indexOf("--class-path") + 1);
            assertTrue(classPath.contains("shared.jar"), classPath);
            assertTrue(classPath.contains("unique.jar"), classPath);
            assertFalse(arguments.contains("--exclude-application-classes"), arguments.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"find", "origin", "type", "member", "module", "file", "doc"})
    void globalSearchesRetainDistinctSystemImages(String command, @TempDir Path directory) throws Exception {
        boolean origin = command.equals("origin");
        var first = Files.createDirectories(directory.resolve("first"));
        var second = Files.createDirectories(directory.resolve("second"));
        var context = new ProjectContext(
                new ProjectCatalog(
                        new ProjectAnchor(ProjectType.GRADLE, directory),
                        List.of(
                                new Project(":first", first, List.of(new ProjectScope.Gradle("main", "compile"))),
                                new Project(":second", second, List.of(new ProjectScope.Gradle("main", "compile"))))),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, coordinatedQuery(command, "java.lang.String"));
        var invocation = new JaInvocation(
                parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(),
                parsed.requestedProjects(), Optional.of(context));
        var jist = new ConcurrentJist(2, true);
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new DistinctSystemJig(), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        invocation, InputStream.nullInputStream(), new PrintStream(output),
                        new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals(origin ? """
                class java.base@21/java.lang.String(jrt:/java.base/java/lang/String.class)
                class java.base@25/java.lang.String(jrt:/java.base/java/lang/String.class)
                """ : """
                java.base@21/java.lang.String(String.java:3724): java.lang.String.indent(int) -> java.lang.String.repeat(int)
                java.base@25/java.lang.String(String.java:4034): java.lang.String.indent(int) -> java.lang.String.repeat(int)
                """, output.toString());
        assertEquals(0, jist.invocations.stream().filter(arguments -> arguments.contains("--exclude-application-classes")).count());
        assertEquals(0, jist.invocations.stream().filter(arguments -> arguments.contains("--exclude-system-modules")).count());
    }

    @Test
    void referencedTypesRetainIndependentContextResolution(@TempDir Path directory) throws Exception {
        var first = new Project(":first", Files.createDirectories(directory.resolve("first")),
                List.of(new ProjectScope.Gradle("main", "compile")));
        var second = new Project(":second", Files.createDirectories(directory.resolve("second")),
                List.of(new ProjectScope.Gradle("main", "compile")));
        var context = new ProjectContext(new ProjectCatalog(new ProjectAnchor(ProjectType.GRADLE, directory), List.of(first, second)),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, new String[] {"describe", "types", "example.Root"});
        var invocation = new JaInvocation(parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(), parsed.requestedProjects(), Optional.of(context));
        var jist = new ConcurrentJist(2);
        var errors = new ByteArrayOutputStream();
        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new SharedResolutionJig(), jist),
                new ToolCatalog(List.of()), () -> null).run(invocation, InputStream.nullInputStream(),
                        new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors));
        assertEquals(0, result, errors.toString());
        assertEquals(2, jist.invocations.size());
        for (var arguments : jist.invocations) {
            assertEquals(List.of("--class-path", "shared-classes", "--system", "shared-system",
                    "--format", "json", "--referenced-types", "example.Root"), arguments);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Root", "example.Root"})
    void globalImplementationSearchResolvesTheQuestionInEachContext(String target, @TempDir Path directory) throws Exception {
        var first = Files.createDirectories(directory.resolve("first"));
        var second = Files.createDirectories(directory.resolve("second"));
        var context = new ProjectContext(
                new ProjectCatalog(
                        new ProjectAnchor(ProjectType.GRADLE, directory),
                        List.of(
                                new Project(":first", first, List.of(new ProjectScope.Gradle("main", "compile"))),
                                new Project(":second", second, List.of(new ProjectScope.Gradle("main", "compile"))))),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, new String[] {"find", "impl", target});
        var invocation = new JaInvocation(
                parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(),
                parsed.requestedProjects(), Optional.of(context));
        var jist = new ImplementationJist();
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new GlobalJig(), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        invocation, InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals("implementation :first\nimplementation :second\n", output.toString());
        assertEquals(4, jist.invocations.size());
        assertEquals(0, jist.invocations.stream().filter(arguments -> arguments.contains("--exclude-application-classes")).count());
        assertEquals(2, jist.invocations.stream().filter(arguments -> arguments.contains("--exclude-system-modules")).count());
        assertEquals(2, jist.invocations.stream().filter(arguments -> arguments.contains("--subtypes")).count());
    }

    @Test
    void fileInsightNarrowsBuildScopeToItsProject(@TempDir Path directory) throws Exception {
        var first = Files.createDirectories(directory.resolve("first"));
        var second = Files.createDirectories(directory.resolve("second"));
        var source = first.resolve("Example.java");
        Files.writeString(source, "class Example {}");
        var context = new ProjectContext(
                new ProjectCatalog(
                        new ProjectAnchor(ProjectType.GRADLE, directory),
                        List.of(
                                new Project(":first", first, List.of(new ProjectScope.Gradle("main", "compile"))),
                                new Project(":second", second, List.of(new ProjectScope.Gradle("main", "compile"))))),
                new BuildScope());
        var parsed = JaInvocation.parse(directory, new String[] {"describe", "file", source.toString()});
        var invocation = new JaInvocation(
                parsed.workingDirectory(), parsed.verbose(), parsed.command(), parsed.moduleSourcePath(),
                parsed.rootModules(), parsed.resolutionArguments(), parsed.toolArguments(),
                parsed.requestedProjects(), Optional.of(context));
        var jist = new ConcurrentJist(1);
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new GlobalJig(), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        invocation, InputStream.nullInputStream(), new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals("shared result\nresult :first\n", output.toString());
        assertEquals(1, jist.invocations.size());
    }

    @Test
    void implementationSearchUsesReportedTypeKinds(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        for (var kind : List.of("class", "interface", "enum", "record", "annotation")) {
            var jig = new Probe("jig");
            var jist = new Probe("jist");
            jist.symbols = kind + " example.Root\nclass example.Root.Nested\n";
            var output = new ByteArrayOutputStream();
            var errors = new ByteArrayOutputStream();
            int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(jig, jist), new ToolCatalog(List.of()), () -> null).run(
                    JaInvocation.parse(directory, new String[] {"find", "impl", "example.Root"}), InputStream.nullInputStream(),
                    new PrintStream(output), new PrintStream(errors));
            assertEquals(0, result, errors.toString());
            var context = List.of("--module-source-path", "example.app=" + directory, "--module", "example.app");
            var lookup = new ArrayList<>(context);
            lookup.addAll(List.of("--format", "json", "-l", "--kind", "type", "--source", "none", "--visibility", "all", "example.Root"));
            var query = new ArrayList<>(context);
            query.addAll(List.of("--exclude-system-modules", "--visibility", "all", "--subtypes", "example.Root"));
            assertEquals(List.of(lookup, query), jist.invocations, kind);
            assertEquals(1, jig.invocations.size());
            assertEquals("", output.toString());
        }
    }

    @Test
    void implementationSearchUsesAllConcreteMatchesForASimpleTypeName(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        var jist = new Probe("jist");
        jist.symbols = "class first.Root\ninterface second.Root\nclass first.Root.Nested\nclass first.Root\n";
        var errors = new ByteArrayOutputStream();
        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist),
                new ToolCatalog(List.of()), () -> null).run(
                        JaInvocation.parse(directory, new String[] {"find", "impl", "Root"}), InputStream.nullInputStream(),
                        new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors));
        assertEquals(0, result, errors.toString());
        assertEquals(List.of("--subtypes", "first.Root", "--subtypes", "second.Root"),
                jist.arguments.subList(jist.arguments.size() - 4, jist.arguments.size()));
    }

    @Test
    void originReportsOnlyTheExactSymbolAndItsOverloads(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        var jist = new Probe("jist");
        jist.symbols = """
                class example.Root(/classes/example/Root.class)
                method example.Root.run()(/classes/example/Root.class)
                method example.Root.run(int)(/classes/example/Root.class)
                class example.Root.run.Nested(/classes/example/Root$run$Nested.class)
                """;
        jist.symbolNames = List.of("example.Root", "example.Root.run()", "example.Root.run(int)", "example.Root.run.Nested");
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist), new ToolCatalog(List.of()), () -> null).run(
                JaInvocation.parse(directory, new String[] {"describe", "origin", "example.Root.run"}), InputStream.nullInputStream(),
                new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals("""
                method example.Root.run()(/classes/example/Root.class)
                method example.Root.run(int)(/classes/example/Root.class)
                """, output.toString());
    }

    @Test
    void originMatchesModuleQualifiedSymbols(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        var jist = new Probe("jist");
        jist.symbols = """
                class java.base@25/java.lang.String.CaseInsensitiveComparator
                class java.base@25/java.lang.String
                field java.base@25/java.lang.String.value
                """;
        jist.symbolNames = List.of("java.lang.String.CaseInsensitiveComparator", "java.lang.String", "java.lang.String.value");
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist), new ToolCatalog(List.of()), () -> null).run(
                JaInvocation.parse(directory, new String[] {"describe", "origin", "java.lang.String"}), InputStream.nullInputStream(),
                new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals("class java.base@25/java.lang.String\n", output.toString());
    }

    @Test
    void originRetainsJistSimpleNameMatching(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        var jist = new Probe("jist");
        jist.symbols = """
                class example.first.Root(/classes/example/first/Root.class)
                class example.first.Root.Nested(/classes/example/first/Root$Nested.class)
                class example.second.Root(/classes/example/second/Root.class)
                """;
        jist.symbolNames = List.of("example.first.Root", "example.first.Root.Nested", "example.second.Root");
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist), new ToolCatalog(List.of()), () -> null).run(
                JaInvocation.parse(directory, new String[] {"describe", "origin", "Root"}), InputStream.nullInputStream(),
                new PrintStream(output), new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        assertEquals("""
                class example.first.Root(/classes/example/first/Root.class)
                class example.second.Root(/classes/example/second/Root.class)
                """, output.toString());
    }

    @Test
    void implementationSearchLeavesMethodValidationAndInheritanceToJist(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        for (var symbols : List.of("", "class example.Root.run.Nested\n")) {
            var jist = new Probe("jist");
            jist.symbols = symbols;
            var errors = new ByteArrayOutputStream();
            int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist), new ToolCatalog(List.of()), () -> null).run(
                    JaInvocation.parse(directory, new String[] {"find", "impl", "example.Root.run"}), InputStream.nullInputStream(),
                    new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors));
            assertEquals(0, result, errors.toString());
            assertEquals(List.of("--overrides", "example.Root.run"), jist.arguments.subList(jist.arguments.size() - 2, jist.arguments.size()));
            assertEquals(2, jist.invocations.size());
        }
    }

    @Test
    void failedImplementationLookupDoesNotRunARelationshipQuery(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}");
        var jist = new Probe("jist");
        jist.lookupStatus = 9;
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        int result = new CommandRunner(ModuleLayer.boot(), ToolRuntime.of(new Probe("jig"), jist), new ToolCatalog(List.of()), () -> null).run(
                JaInvocation.parse(directory, new String[] {"find", "impl", "java.lang.Runnable"}), InputStream.nullInputStream(),
                new PrintStream(output), new PrintStream(errors));
        assertEquals(9, result);
        assertEquals(1, jist.invocations.size());
        assertEquals("", output.toString());
        assertEquals("lookup failed\n", errors.toString());
    }

    private static String[] coordinatedQuery(String command, String target) {
        return switch (command) {
            case "find" -> new String[] {"find", "callers", "--all", "example.Target.run"};
            case "doc" -> new String[] {"doc", target};
            default -> new String[] {"describe", command, target};
        };
    }

    private static final class GlobalJig implements ToolProvider {
        @Override public String name() { return "jig"; }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            int project = arguments.indexOf("--project-path");
            out.println("--class-path");
            out.println(arguments.get(project + 1));
            return 0;
        }
    }

    private static final class SharedResolutionJig implements ToolProvider {
        @Override public String name() { return "jig"; }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            out.println("--class-path");
            out.println("shared-classes");
            out.println("--system");
            out.println("shared-system");
            return 0;
        }
    }

    private static final class OverlappingResolutionJig implements ToolProvider {
        private final Path directory;

        OverlappingResolutionJig(Path directory) {
            this.directory = directory;
        }

        @Override public String name() { return "jig"; }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            var project = directory.resolve(arguments.get(arguments.indexOf("--project-path") + 1));
            out.println("--class-path");
            out.println(project.resolve("unique.jar") + java.io.File.pathSeparator + project.getParent().resolve("shared.jar"));
            out.println("--source-path");
            out.println(project.getParent().resolve("shared-sources.jar"));
            return 0;
        }
    }

    private static final class DistinctSystemJig implements ToolProvider {
        @Override public String name() { return "jig"; }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            int project = arguments.indexOf("--project-path");
            out.println("--class-path");
            out.println("shared-classes");
            out.println("--system");
            out.println(arguments.get(project + 1) + "-system");
            return 0;
        }
    }

    private static final class SourceRangeJist implements ToolProvider, OptionChecker {
        private final Path source;

        SourceRangeJist(Path source) {
            this.source = source;
        }

        @Override public String name() { return "jist"; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--class-path", "--format" -> 1;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            out.print("{\"format\":\"jist\",\"version\":1,\"results\":[{\"text\":\"class example.Root\","
                    + "\"source\":{\"location\":\"" + source.toUri() + "\",\"lineCount\":4,"
                    + "\"range\":{\"startLine\":2,\"endLine\":4}}}]}\n");
            return 0;
        }
    }

    private static final class NotFoundJist implements ToolProvider, OptionChecker {
        private final List<List<String>> invocations = Collections.synchronizedList(new ArrayList<>());

        @Override public String name() { return "jist"; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--class-path", "--format" -> 1;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            invocations.add(List.of(args));
            out.println("{\"format\":\"jist\",\"version\":1,\"results\":[],\"exitCode\":1,"
                    + "\"diagnostics\":[{\"kind\":\"not_found\",\"message\":\"Symbol not found: *Missing*\"}]}");
            err.println("Symbol not found: *Missing*");
            return 1;
        }
    }

    private static final class ImplementationJist implements ToolProvider, OptionChecker {
        private final List<List<String>> invocations = Collections.synchronizedList(new ArrayList<>());

        @Override public String name() { return "jist"; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--class-path", "--format" -> 1;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            invocations.add(arguments);
            if (arguments.contains("-l")) {
                out.println("{\"format\":\"jist\",\"version\":1,\"results\":[{\"text\":\"class example.Root\",\"symbol\":\"example.Root\"}]}");
                return 0;
            }
            int classPath = arguments.indexOf("--class-path");
            out.print("{\"format\":\"jist\",\"version\":1,\"results\":[{\"text\":\"implementation "
                    + arguments.get(classPath + 1) + "\"}]}\n");
            return 0;
        }
    }

    private static final class ConcurrentJist implements ToolProvider, OptionChecker {
        private final CountDownLatch started;
        private final boolean systemOrigins;
        private final List<List<String>> invocations = Collections.synchronizedList(new ArrayList<>());

        ConcurrentJist(int contexts) {
            this(contexts, false);
        }

        ConcurrentJist(int contexts, boolean systemOrigins) {
            started = new CountDownLatch(contexts);
            this.systemOrigins = systemOrigins;
        }

        @Override public String name() { return "jist"; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--class-path", "--source-path", "--format", "--system", "--exclude-path" -> 1;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            var arguments = List.of(args);
            invocations.add(arguments);
            started.countDown();
            try {
                if (!started.await(5, TimeUnit.SECONDS)) {
                    err.println("insight contexts did not run concurrently");
                    return 2;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 2;
            }
            if (systemOrigins) {
                int system = arguments.indexOf("--system");
                var systemPath = arguments.get(system + 1);
                var version = systemPath.endsWith("first-system") ? "21" : "25";
                var line = version.equals("21") ? "3724" : "4034";
                var text = arguments.contains("--show-origin")
                        ? "class java.base@" + version + "/java.lang.String(jrt:/java.base/java/lang/String.class)"
                        : "java.base@" + version + "/java.lang.String(String.java:" + line
                                + "): java.lang.String.indent(int) -> java.lang.String.repeat(int)";
                out.print("{\"format\":\"jist\",\"version\":1,\"results\":["
                        + "{\"text\":\"" + text + "\",\"symbol\":\"java.lang.String\","
                        + "\"origin\":{\"kind\":\"system\",\"location\":\"jrt:/java.base/java/lang/String.class\","
                        + "\"system\":\"" + systemPath + "\",\"module\":\"java.base\",\"version\":\""
                        + version + "\",\"resource\":\"java/lang/String.class\",\"source\":\"String.java\",\"line\":"
                        + line + "}}]}\n");
                return 0;
            }
            if (arguments.contains("--show-origin")) {
                out.println("{\"format\":\"jist\",\"version\":1,\"results\":["
                        + "{\"text\":\"class example.Root(/classes/example/Root.class)\",\"symbol\":\"example.Root\"}]}");
                return 0;
            }
            int classPath = arguments.indexOf("--class-path");
            out.print("{\"format\":\"jist\",\"version\":1,\"results\":["
                    + "{\"text\":\"shared result\"},{\"text\":\"result "
                    + arguments.get(classPath + 1) + "\"}]}\n");
            return 0;
        }
    }

    private static final class Probe implements ToolProvider, OptionChecker {
        private final String name;
        private final List<List<String>> invocations = new ArrayList<>();
        private List<String> arguments;
        private List<String> resolvedArguments;
        private String symbols = "interface java.lang.Runnable\n";
        private List<String> symbolNames;
        private int lookupStatus;

        Probe(String name) { this.name = name; }
        @Override public String name() { return name; }
        @Override public int isSupportedOption(String option) {
            return switch (option) {
                case "--module-source-path", "--module" -> 1;
                case "__complete" -> 0;
                default -> -1;
            };
        }
        @Override public int run(PrintWriter out, PrintWriter err, String... args) {
            arguments = List.of(args);
            invocations.add(arguments);
            if (name.equals("jig")) {
                if (resolvedArguments != null) {
                    resolvedArguments.forEach(out::println);
                } else {
                    int source = arguments.indexOf("--module-source-path");
                    out.print("--module-source-path\n" + arguments.get(source + 1) + "\n--module\nexample.app\n");
                }
            } else if (!arguments.isEmpty() && arguments.getFirst().equals("__complete")) {
                out.println("java.lang.String\tclass");
                out.println(":0");
            } else if (arguments.contains("-l")) {
                if (arguments.contains("--format")) {
                    var lines = symbols.lines().toList();
                    var names = symbolNames != null ? symbolNames
                            : lines.stream().map(line -> line.substring(line.indexOf(' ') + 1)).toList();
                    var rows = new ArrayList<String>();
                    for (int index = 0; index < lines.size(); index++) {
                        rows.add("{\"text\":\"" + lines.get(index) + "\",\"symbol\":\"" + names.get(index) + "\"}");
                    }
                    out.println("{\"format\":\"jist\",\"version\":1,\"results\":[" + String.join(",", rows)
                            + "],\"exitCode\":" + lookupStatus + "}");
                } else {
                    out.print(symbols);
                }
                if (lookupStatus != 0) err.println("lookup failed");
                return lookupStatus;
            } else if (arguments.contains("--format")) {
                out.println("{\"format\":\"jist\",\"version\":1,\"results\":[{\"text\":\"selected declaration\"}],\"exitCode\":0}");
            }
            return 0;
        }
    }

    private static List<String> complete(List<String> arguments, String current) {
        return Ja.complete(new CompletionRequest(new ToolInvocation(arguments), current), ToolRuntime.of()).stream()
                .map(Completion::value).filter(value -> !value.startsWith("-")).toList();
    }
}
