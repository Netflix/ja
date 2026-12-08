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
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.module.ModuleFinder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.ServiceLoader.Provider;
import java.util.spi.ToolProvider;
import javax.tools.OptionChecker;
import javax.tools.Tool;

import com.netflix.tools.cli.CommandLine;
import com.netflix.tools.cli.CommandLine.Completion;
import com.netflix.tools.cli.CommandLine.CompletionRequest;
import com.netflix.tools.cli.CommandLine.Subcommand;
import com.netflix.tools.cli.CommandLine.ToolInvocation;
import com.netflix.tools.cli.CommandLine.ToolOption;
import com.netflix.tools.ja.Ja;
import com.netflix.tools.ja.JaTool;
import com.netflix.tools.ja.ToolCatalog;
import com.netflix.tools.ja.ToolRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JaToolTest {
    private final Tool ja = ServiceLoader.load(Tool.class).stream()
            .map(Provider::get)
            .filter(candidate -> candidate.name().equals("ja"))
            .findFirst()
            .orElseThrow();

    @Test
    void isOnlyPublishedAsAStreamAwareTool() {
        assertTrue(ToolProvider.findFirst("ja")
                .isEmpty());

        Result result = run("--help");
        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output()
                         .startsWith("Usage: ja "));
    }

    @Test
    void describesTheNarrowSourceRequestAndItsOptionalExpansion() {
        var described = assertInstanceOf(JaTool.class, ja);
        var member = commandLine(commandLine(described, "describe"), "member");
        var source = option(member, "--context");
        for (var arguments : List.of(List.of("example.Store.save", "--source"),
                List.of("--source", "example.Store.save"))) {
            var parsed = member.parse(new ToolInvocation(arguments));
            assertTrue(parsed.contains(source));
            assertEquals(List.of(), parsed.values(source));
            assertEquals(List.of("example.Store.save"), parsed.operands());
        }
        assertEquals(List.of("type"), member.parse("example.Store.save", "--source", "type").values(source));
        Result help = run("describe", "member", "--help");
        assertEquals(0, help.exitCode(), help.error());
        assertTrue(help.output().contains("-c, --context[=<SCOPE>]"), help.output());
        assertFalse(help.output().contains("--source"), help.output());
        assertTrue(help.output().contains("selected declaration"), help.output());
        assertTrue(help.output().contains("without --context: doc"), help.output());
        assertTrue(help.output().contains("TYPE.new"), help.output());
        assertTrue(help.output().contains("constructor"), help.output());
    }

    @Test
    void sourceRequestsReadOnlyTheSelectedDeclarationUntilExpanded(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.store {}\n");
        var source = directory.resolve("example/Store.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package example;
                public class Store {
                    /** Save a value. */
                    public int save() {
                        return 42;
                    }
                    public int other() {
                        return -7;
                    }
                }
                """);
        for (var options : List.of(List.<String>of(), List.of("--context"), List.of("-c"), List.of("--source"), List.of("-s"),
                List.of("--context", "definition"), List.of("--context=type"), List.of("--context", "unit"))) {
            var arguments = new ArrayList<>(List.of("-C", directory.toString(), "describe", "member", "example.Store.save"));
            arguments.addAll(options);
            Result result = run(arguments.toArray(String[]::new));
            assertEquals(0, result.exitCode(), result.error());
            assertTrue(result.output().contains("Save a value."), result.output());
            assertTrue(result.output().contains("int save()"), result.output());
            assertEquals(!options.isEmpty(), result.output().contains("return 42;"), result.output());
            boolean expanded = options.contains("--context=type") || options.contains("unit");
            assertEquals(expanded, result.output().contains("return -7;"), result.output());
            assertEquals(options.contains("unit"), result.output().contains("package example;"), result.output());
        }
    }

    @Test
    void findCommandsExposeOptionalSourceExpansion() {
        var described = assertInstanceOf(JaTool.class, ja);
        for (var question : List.of("declarations", "usages", "callers", "callees", "impl", "supertypes")) {
            var command = commandLine(commandLine(described, "find"), question);
            var source = option(command, "--context");
            for (var arguments : List.of(List.of("example.Store.save", "--source"),
                    List.of("--source", "example.Store.save"), List.of("example.Store.save", "-s"))) {
                var parsed = command.parse(new ToolInvocation(arguments));
                assertTrue(parsed.contains(source));
                assertEquals(List.of(), parsed.values(source));
                assertEquals(List.of("example.Store.save"), parsed.operands());
            }
            assertEquals(List.of("type"), command.parse("example.Store.save", "--source", "type").values(source));
            var help = run("find", question, "--help");
            assertEquals(0, help.exitCode(), help.error());
            assertTrue(help.output().contains("-c, --context[=<SCOPE>]"), help.output());
            assertFalse(help.output().contains("--source"), help.output());
        }
    }

    @Test
    void describesItsOwnedCommandLine() {
        var described = assertInstanceOf(JaTool.class, ja);

        assertEquals(0, described.isSupportedOption("--verbose"));
        assertEquals(0, described.isSupportedOption("--help"));
        assertEquals(0, described.isSupportedOption("-h"));
        assertEquals(0, described.isSupportedOption("--version"));
        assertEquals(1, described.isSupportedOption("-C"));
        assertEquals(1, described.isSupportedOption("-p"));
        assertEquals(1, described.isSupportedOption("--project"));
        assertEquals(0, described.isSupportedOption("__complete"));
        assertEquals(0, described.isSupportedOption("__skill"));
        assertEquals(-1, described.isSupportedOption("--completion"));
        assertEquals(-1, described.isSupportedOption("--module-path"));
        assertEquals(
                List.of("--help"),
                described.commandLine().complete(List.of("--h")).stream()
                        .map(completion -> completion.value())
                        .toList());

        var invocation = described.commandLine().prepare(ToolInvocation.of("--verbose", "-C", "project", "compile", "--recompile"));
        assertEquals(Path.of("project"), invocation.workingDirectory());
        assertEquals(List.of("--verbose", "compile", "--recompile"), invocation.arguments());

        var parsed = described.commandLine().parse("--verbose", "compile", "--recompile");
        var command = parsed.command().orElseThrow();
        assertEquals("compile", command.name());
        assertTrue(
                command.arguments().contains(commandLine(described, "compile").options().stream()
                        .filter(option -> option.names().contains("--recompile"))
                        .findFirst()
                        .orElseThrow()));
    }

    @Test
    void publishesItsSkillThroughTheProtocolAndJaCommand() throws Exception {
        String resource = "META-INF/com.netflix.tools/skills/ja/SKILL.md";
        String expected;
        try (var input = Ja.class.getModule().getResourceAsStream(resource)) {
            assertTrue(input != null, resource);
            expected = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }

        Result direct = run("__skill");
        Result selected = run("skill", "ja");
        Result listed = run("skill");

        assertEquals(0, direct.exitCode(), direct.error());
        assertEquals(expected, direct.output());
        assertEquals("", direct.error());
        assertEquals(0, selected.exitCode(), selected.error());
        assertEquals(expected, selected.output());
        assertTrue(listed.output().lines().anyMatch("ja"::equals), listed.output());
        assertTrue(expected.startsWith("---\nname: ja\n"), expected);
        assertTrue(expected.contains("ja projects"), expected);
        assertTrue(expected.contains("ja find declarations"), expected);
        assertTrue(expected.contains("ja find callers"), expected);
        assertTrue(expected.lines().count() < 500, "skill is too long");
    }

    @Test
    void reportsVersionFromASelectedWorkingDirectory(@TempDir Path directory) {
        Result result = run("-C", directory.toString(), "--version");

        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output().startsWith("ja "),
                result.output());
        assertEquals("", result.error());
    }

    @Test
    void declarationSearchHelpListsKindsAndMatchingOptions() {
        var result = run("find", "declarations", "--help");

        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output().contains(
                "module, package, type, class, interface, enum, record, annotation, method, or field"),
                result.output());
        assertTrue(result.output().contains("--regexp <EXPRESSION>"), result.output());
        assertTrue(result.output().contains("--ignore-case"), result.output());
        assertTrue(result.output().contains("Literal name fragment, or owner/namespace"), result.output());
    }

    @Test
    void projectSelectionDoesNotRequireDiscoveryForHelp(@TempDir Path directory) {
        var result = run("-C", directory.toString(), "-p", "missing", "projects",
                "--help");
        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output().startsWith("Usage: ja projects"),
                result.output());
        assertEquals("", result.error());
    }

    @Test
    void globalHelpAndVersionDoNotDiscoverRequestedProjects(@TempDir Path directory) {
        var help = run("-C", directory.toString(), "-p", "missing", "--help");
        assertEquals(0, help.exitCode(), help.error());
        assertTrue(help.output().startsWith("Usage: ja "),
                help.output());
        var version = run("-C", directory.toString(), "-p", "missing", "--version");
        assertEquals(0, version.exitCode(), version.error());
        assertTrue(version.output().startsWith("ja "),
                version.output());
        assertEquals("", version.error());
    }

    @Test
    void projectSelectionOverridesTheSelectedWorkingDirectory(@TempDir Path directory) throws Exception {
        for (String name : List.of("com.example.server", "com.example.client")) {
            Path source = Files.createDirectories(directory.resolve("src")
                    .resolve(name));
            Files.writeString(source.resolve("module-info.java"), "module " + name + " {}\n");
        }
        var result = run("-p", "client", "-C",
                directory.resolve("src/com.example.server").toString(), "projects");
        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output()
                         .lines()
                         .anyMatch(value -> value.contains("  com.example.client") && value.endsWith("(requested)")),
                result.output());
        assertFalse(result.output()
                          .lines()
                          .anyMatch(value -> value.contains("  com.example.server") && value.contains("current")),
                result.output());
    }

    @Test
    void describesAndCompletesItsCommands() {
        var described = assertInstanceOf(JaTool.class, ja);

        assertEquals(List.of("compile"),
                Ja.complete(new CompletionRequest(ToolInvocation.of(), "co"), ToolRuntime.of()).stream()
                        .map(completion -> completion.value())
                        .toList());
        assertEquals(
                List.of("--recompile"),
                described.commandLine().complete(List.of("compile", "--r")).stream()
                        .map(completion -> completion.value())
                        .toList());
        assertEquals(19,
                described.commandLine()
                         .commands()
                         .size());
    }

    @Test
    void reducedRuntimesExposeOnlyDevelopmentCommands() {
        var output = new ByteArrayOutputStream();
        Ja.help(new java.io.PrintStream(output), ToolRuntime.of(), new ToolCatalog(List.of()), ModuleFinder.of());

        String help = output.toString(StandardCharsets.UTF_8);
        assertTrue(help.contains("Development commands:"), help);
        assertTrue(help.contains("projects"), help);
        assertFalse(help.contains("Module commands:"), help);
        assertFalse(help.contains("  compile     "), help);
        assertTrue(help.contains("Module commands are unavailable; java.se is not present in this runtime."), help);

        assertEquals(List.of(),
                Ja.complete(new CompletionRequest(ToolInvocation.of(), "co"), ToolRuntime.of(), ModuleFinder.of()).stream()
                        .map(Completion::value)
                        .toList());
        assertEquals(List.of("projects"),
                Ja.complete(new CompletionRequest(ToolInvocation.of(), "pro"), ToolRuntime.of(), ModuleFinder.of()).stream()
                        .map(Completion::value)
                        .toList());
        assertEquals(List.of(),
                Ja.complete(new CompletionRequest(ToolInvocation.of("compile"), "--r"), ToolRuntime.of(), ModuleFinder.of()).stream()
                        .map(Completion::value)
                        .toList());
    }

    @Test
    void builtInCommandsExposeExplicitInterfacesWhileToolDelegates() {
        var described = assertInstanceOf(JaTool.class, ja);

        assertThrows(IllegalArgumentException.class, () -> commandLine(described, "fmt").parse("--check"));
        var test = commandLine(described, "test");
        test.parse("-t", "fast", "--tag=unit", "--all");
        assertThrows(IllegalArgumentException.class, () -> test.parse("--include-tag", "fast"));
        assertThrows(IllegalArgumentException.class,
                () -> commandLine(described, "bench").parse("-wi", "3"));
        var bench = commandLine(described, "bench");
        assertThrows(IllegalArgumentException.class, () -> bench.parse("--quick"));
        assertTrue(bench.parse("--check", "example.ExampleBenchmark")
                        .contains(option(bench, "--check")));
        assertEquals(List.of("example.ExampleTest", "example.ExampleTest.works"),
                commandLine(described, "test").parse("example.ExampleTest", "example.ExampleTest.works").operands());
        assertEquals(List.of("example.ExampleBenchmark", "example.ExampleBenchmark.works"),
                commandLine(described, "bench").parse("example.ExampleBenchmark", "example.ExampleBenchmark.works").operands());
        assertThrows(IllegalArgumentException.class, () -> commandLine(described, "generate").parse("-Astyle=records"));
        assertThrows(IllegalArgumentException.class, () -> commandLine(described, "list").parse("--add-modules", "java.sql"));
        assertThrows(IllegalArgumentException.class, () -> commandLine(described, "describe").parse("--add-modules", "java.sql"));
        assertTrue(commandLine(described, "test").parse("--all")
                .contains(option(commandLine(described, "test"), "--all")));
        CommandLine assemble = commandLine(described, "assemble");
        assemble.parse("--module-version", "1.0", "artifacts");
        CommandLine deploy = commandLine(commandLine(described, "maven"), "deploy");
        assertTrue(deploy.parse("--sign", "--module-version", "1.0")
                         .contains(option(deploy, "--sign")));
        assertEquals(List.of("--application-option"),
                commandLine(described, "run").parse("--application-option").operands());
        assertEquals(List.of("jfmt", "--unknown"),
                commandLine(described, "tool").parse("jfmt", "--unknown").operands());
    }

    @Test
    void listsPrintsAndCompletesToolSkills() {
        var tools = ToolRuntime.of(new SkilledProbe(), new CompletingJist());
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();

        assertEquals(0, Ja.skill(new java.io.PrintStream(output), new java.io.PrintStream(errors), tools));
        assertEquals("skilled\n", output.toString(StandardCharsets.UTF_8));
        assertEquals("", errors.toString(StandardCharsets.UTF_8));

        output.reset();
        assertEquals(0, Ja.skill(new java.io.PrintStream(output), new java.io.PrintStream(errors), tools, "skilled"));
        assertEquals(SkilledProbe.SKILL, output.toString(StandardCharsets.UTF_8));
        assertEquals(List.of("skilled"),
                Ja.complete(new CompletionRequest(ToolInvocation.of("skill"), "ski"), tools).stream()
                        .map(Completion::value)
                        .toList());
    }

    @Test
    void delegatesToolCommandCompletionThroughTheStandardProtocol() {
        Result result = run("__complete", "tool", "ja", "--v");

        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output().contains("--verbose\tEnable verbose output\n"),
                result.output());
        assertTrue(result.output().endsWith(":0\n"),
                result.output());
        assertEquals("", result.error());
    }

    @Test
    void delegatesDocumentationValueCompletionToJist() {
        var jist = new CompletingJist();
        var tools = ToolRuntime.of(jist);

        assertEquals(List.of("candidate"),
                Ja.complete(new CompletionRequest(ToolInvocation.of("doc"), "Str"), tools).stream()
                        .map(Completion::value)
                        .toList());
        assertEquals(List.of("candidate"),
                Ja.complete(new CompletionRequest(ToolInvocation.of("doc", "--browse"), "Str"), tools).stream()
                        .map(Completion::value)
                        .toList());
        assertEquals(
                List.of(List.of("__complete", "--source", "doc", "--break", "--no-line-number", "Str"), List.of("__complete", "Str")),
                jist.invocations);
    }

    @Test
    void completesSourceAndDocumentationSymbolsWithJist(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}\n");
        var tools = ToolRuntime.load(Ja.class
                .getModule()
                .getLayer());

        for (var arguments : List.of(List.of("describe", "type"), List.of("describe", "type", "--source", "unit"), List.of("doc"))) {
            assertTrue(Ja.complete(new CompletionRequest(new ToolInvocation(directory, arguments), "Str"), tools).stream()
                    .map(Completion::value)
                    .anyMatch("java.lang.String"::equals),
                    arguments.toString());
        }
    }

    @Test
    void composesAvailableToolCompletions() {
        Result result = run("completion", "powershell");

        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output().contains("Register-ArgumentCompleter"),
                result.output());
        assertTrue(result.output().contains("-CommandName 'ja'"),
                result.output());
        assertEquals("", result.error());
    }

    @Test
    void doesNotRequireJavaSe() {
        assertFalse(Ja.class.getModule().getDescriptor().requires().stream()
                .anyMatch(candidate -> candidate.name().equals("java.se")));
    }

    @Test
    void declaresLauncherMetadata() throws Exception {
        String resource = "META-INF/com.netflix.tools/tools/ja.properties";
        try (var input = ja.getClass()
                           .getModule()
                           .getResourceAsStream(resource)) {
            assertTrue(input != null, resource);
            var properties = new Properties();
            properties.load(new InputStreamReader(input, StandardCharsets.UTF_8));
            assertEquals("--aot-warmup", properties.getProperty("warmup"));
            assertEquals("verbose", properties.getProperty("options"));
        }
    }

    @Test
    void warmsCommonJaWorkflows() {
        Result result = run("--aot-warmup");

        assertEquals(0, result.exitCode(), result.error());
        assertEquals("", result.output());
        assertEquals("", result.error());
    }

    @Test
    void appliesTheWorkingDirectoryConventionProgrammatically(@TempDir Path directory) {
        Result result = run("--verbose", "-C", directory.toString(), "--module-source-path",
                directory.toString(), "compile");

        assertEquals(2, result.exitCode());
        assertTrue(result.error().startsWith("ja: Unknown ja option: --module-source-path\n"), result.error());
        assertTrue(result.error().contains("java.lang.IllegalArgumentException: Unknown ja option: --module-source-path\n"),
                result.error());
    }

    @Test
    void rejectsResolutionArgumentsBeforeLookingForJig(@TempDir Path directory) {
        Result result = run("--module-source-path", directory.toString(), "compile");

        assertEquals(2, result.exitCode());
        assertEquals("ja: Unknown ja option: --module-source-path\n", result.error());
        assertFalse(result.error().contains("jig"),
                result.error());
    }

    @Test
    void installRejectsNativeArguments() {
        Result result = run("install", "com.example.foo@1", "--", "--verbose");

        assertEquals(2, result.exitCode());
        assertEquals("ja: Unknown install argument: --\n", result.error());
    }

    @Test
    void doesNotEnableVerboseDiagnosticsForCommandArguments() {
        Result result = run("install", "com.example.foo@1", "--verbose");

        assertEquals(2, result.exitCode());
        assertEquals("ja: Unknown install argument: --verbose\n", result.error());
    }

    @Test
    void doesNotEnableVerboseDiagnosticsForWorkingDirectoryValues() {
        Result result = run("-C", "--verbose", "unknown");

        assertEquals(2, result.exitCode());
        assertEquals("ja: Unknown command: unknown\n", result.error());
    }

    @Test
    void reportsVerboseDiagnosticsAfterWorkingDirectoryPreparation(@TempDir Path directory) {
        Result result = run("-C", directory.toString(), "--verbose", "unknown");

        assertEquals(2, result.exitCode());
        assertTrue(result.error().startsWith("ja: Unknown command: unknown\n"), result.error());
        assertTrue(result.error().contains("java.lang.IllegalArgumentException: Unknown command: unknown\n"),
                result.error());
    }

    @Test
    void rejectsUnknownCommand() {
        Result result = run("unknown");

        assertEquals(2, result.exitCode());
        assertEquals("ja: Unknown command: unknown\n", result.error());
    }

    @Test
    void rejectsRemovedLinkCommand() {
        Result result = run("link", "--output", "image");

        assertEquals(2, result.exitCode());
        assertEquals("ja: Unknown command: link\n", result.error());
    }

    @Test
    void printsVersion() {
        Result result = run("--version");
        String version = Ja.class
                .getModule()
                .getDescriptor()
                .rawVersion()
                .orElse("dev");

        assertEquals(0, result.exitCode(), result.error());
        assertEquals("ja " + version + "\n", result.output());
        assertEquals("", result.error());
    }

    @Test
    void printsHelp() {
        Result result = run("--help");

        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output().startsWith("Usage: ja "),
                result.output());
        assertFalse(result.output().contains("__complete"),
                result.output());
        assertFalse(result.output().contains("--completion"),
                result.output());
    }

    @Test
    void printsMavenHelpWhenNoOperationIsSpecified() {
        Result result = run("maven");

        assertEquals(0, result.exitCode(), result.error());
        var described = assertInstanceOf(JaTool.class, ja);
        assertEquals(commandLine(described, "maven").help("ja maven"), result.output());
        assertEquals("", result.error());
    }

    @Test
    void describesAMemberAtProgressivelyWiderSourceScopes(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("module-info.java"), "module example.app {}\n");
        var source = Files.createDirectories(directory.resolve("example")).resolve("Store.java");
        Files.writeString(source, """
                package example;
                import java.util.List;
                public class Store {
                    private int marker;
                    public static class Builder {
                        /** Build the values. */
                        public List<String> run() {
                            return List.of("value");
                        }
                    }
                }
                class Other {}
                """);

        for (var scope : List.of("doc", "definition", "type", "unit")) {
            var result = run("-C", directory.toString(), "describe", "member", "example.Store.Builder.run", "--source", scope);
            assertEquals(0, result.exitCode(), result.error());
            assertEquals("", result.error());
            assertTrue(result.output().contains("Build the values."), result.output());
            assertTrue(result.output().contains("public List<String> run()"), result.output());
            assertEquals(!scope.equals("doc"), result.output().contains("return List.of(\"value\");"), result.output());
            assertEquals(scope.equals("type") || scope.equals("unit"), result.output().contains("private int marker;"), result.output());
            assertEquals(scope.equals("unit"), result.output().contains("import java.util.List;"), result.output());
            assertEquals(scope.equals("unit"), result.output().contains("class Other {}"), result.output());
        }
    }

    @Test
    void describesSourceScopesInCommandHelp() {
        for (var subject : List.of("module", "type", "member", "file")) {
            var result = run("describe", subject, "--help");
            assertEquals(0, result.exitCode(), result.error());
            assertTrue(result.output().contains("--context"), result.output());
            for (var scope : List.of("none", "body", "signature", "doc", "definition", "symbol", "type", "unit")) {
                assertTrue(result.output().contains(scope), result.output());
            }
        }
    }

    @Test
    void printsCodeInsightGroupHelpWithoutASubcommand() {
        var described = assertInstanceOf(JaTool.class, ja);
        for (var command : List.of("describe", "find")) {
            var result = run(command);
            assertEquals(0, result.exitCode(), result.error());
            assertEquals(commandLine(described, command).help("ja " + command), result.output());
            assertEquals("", result.error());
        }
    }

    @Test
    void printsCodeInsightSubcommandHelp() {
        var described = assertInstanceOf(JaTool.class, ja);
        for (var command : List.of("describe", "find")) {
            for (var subcommand : commandLine(described, command).commands()) {
                for (var help : List.of("-h", "--help")) {
                    var result = run("--verbose", command, subcommand.name(), help);
                    assertEquals(0, result.exitCode(), result.error());
                    assertEquals(subcommand.commandLine().help("ja " + command + " " + subcommand.name()), result.output());
                    assertEquals("", result.error());
                }
            }
        }
    }

    @Test
    void documentsTypeTargetsForCallRelationships() {
        var result = run("find", "--help");
        assertEquals(0, result.exitCode(), result.error());
        assertTrue(result.output().contains("Find calls to a member or a type's declared executables"), result.output());
        assertTrue(result.output().contains("Find calls from a member or a type's declared executables"), result.output());
    }

    @Test
    void printsHelpWithVerboseBeforeTheCommand() {
        Result result = run("--verbose", "compile", "--help");

        assertEquals(0, result.exitCode(), result.error());
        var described = assertInstanceOf(JaTool.class, ja);
        assertEquals(commandLine(described, "compile").help("ja compile"), result.output());
        assertEquals("", result.error());
    }

    @Test
    void printsInitHelpWithoutResolvingModules() {
        Result result = run("init", "--help");

        assertEquals(0, result.exitCode(), result.error());
        var described = assertInstanceOf(JaTool.class, ja);
        assertEquals(commandLine(described, "init").help("ja init"), result.output());
        assertEquals("", result.error());
    }

    @Test
    void printsCompileHelp() {
        Result result = run("compile", "--help");

        assertEquals(0, result.exitCode(), result.error());
        var described = assertInstanceOf(JaTool.class, ja);
        assertEquals(commandLine(described, "compile").help("ja compile"), result.output());
        assertEquals("", result.error());
    }

    @Test
    void printsComposableCommandHelp() {
        Result result = run("test", "--help");

        assertEquals(0, result.exitCode(), result.error());
        var described = assertInstanceOf(JaTool.class, ja);
        assertEquals(commandLine(described, "test").help("ja test"), result.output());
        assertEquals("", result.error());
    }

    @Test
    void printsCompletionCommandHelp() {
        Result result = run("completion", "--help");

        assertEquals(0, result.exitCode(), result.error());
        var described = assertInstanceOf(JaTool.class, ja);
        assertEquals(commandLine(described, "completion").help("ja completion"), result.output());
    }

    @Test
    void printsToolCommandHelp() {
        Result result = run("tool", "--help");

        assertEquals(0, result.exitCode(), result.error());
        var described = assertInstanceOf(JaTool.class, ja);
        assertEquals(commandLine(described, "tool").help("ja tool"), result.output());
        assertEquals("", result.error());
    }

    @Test
    void printsSkillCommandHelp() {
        Result result = run("skill", "--help");

        assertEquals(0, result.exitCode(), result.error());
        var described = assertInstanceOf(JaTool.class, ja);
        assertEquals(commandLine(described, "skill").help("ja skill"), result.output());
        assertEquals("", result.error());
    }

    private static ToolOption option(CommandLine commandLine, String name) {
        return commandLine.options().stream()
                .filter(candidate -> candidate.names().contains(name))
                .findFirst()
                .orElseThrow();
    }

    private static CommandLine commandLine(JaTool tool, String command) {
        return commandLine(tool.commandLine(), command);
    }

    private static CommandLine commandLine(CommandLine parent, String command) {
        return parent.commands().stream()
                .filter(candidate -> candidate.name().equals(command))
                .map(Subcommand::commandLine)
                .findFirst()
                .orElseThrow();
    }

    private Result run(String... arguments) {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        int exitCode = ja.run(InputStream.nullInputStream(), output, errors, arguments);
        return new Result(exitCode, output.toString(StandardCharsets.UTF_8), errors.toString(StandardCharsets.UTF_8));
    }

    private static final class SkilledProbe implements ToolProvider, OptionChecker {
        private static final String SKILL = "---\nname: skilled\ndescription: Exercise tool skills\n---\n";
        private static final CommandLine COMMAND_LINE = CommandLine.builder()
                .skill()
                .build();

        @Override
        public String name() {
            return "skilled";
        }

        @Override
        public int isSupportedOption(String option) {
            return COMMAND_LINE.isSupportedOption(option);
        }

        @Override
        public int run(PrintWriter out, PrintWriter err, String... args) {
            return COMMAND_LINE.runSkill(out, SKILL, args).orElse(2);
        }
    }

    private static final class CompletingJist implements ToolProvider, OptionChecker {
        private final List<List<String>> invocations = new ArrayList<>();

        @Override
        public String name() {
            return "jist";
        }

        @Override
        public int isSupportedOption(String option) {
            return option.equals("__complete") ? 0 : -1;
        }

        @Override
        public int run(PrintWriter out, PrintWriter err, String... args) {
            invocations.add(List.of(args));
            out.println("candidate\tJist candidate");
            out.println(":0");
            return 0;
        }
    }

    private record Result(int exitCode, String output, String error) {}
}
