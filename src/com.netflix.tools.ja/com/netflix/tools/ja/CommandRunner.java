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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.ModuleLayer.Controller;
import java.lang.module.ModuleDescriptor;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.netflix.tools.ja.BuiltinCommand.Execution.LaunchJava;
import com.netflix.tools.ja.BuiltinCommand.Execution.Materialize;
import com.netflix.tools.ja.BuiltinCommand.Execution.ToolBacked;
import com.netflix.tools.ja.Command.Builtin;
import com.netflix.tools.ja.Command.Doc;
import com.netflix.tools.ja.Command.Init;
import com.netflix.tools.ja.Command.Install;
import com.netflix.tools.ja.Command.Require;
import com.netflix.tools.ja.Command.Run;
import com.netflix.tools.ja.Command.Tool;
import com.netflix.tools.ja.Command.Tools;
import com.netflix.tools.ja.DocRequest.Browse;
import com.netflix.tools.ja.DocRequest.Terminal;
import com.netflix.tools.ja.ToolDefinition.Launch;
import com.netflix.tools.ja.ToolRunner.PreparedInvocation;
import com.netflix.tools.ja.ToolRunner.ResolutionRequest;
import com.netflix.tools.ja.project.Project;
import com.netflix.tools.ja.project.ProjectContext;
import com.netflix.tools.ja.project.ProjectSelection.BuildScope;
import com.netflix.tools.ja.project.ProjectSelection.Origin;
import com.netflix.tools.ja.project.ProjectSelection.SelectedProjects;
import com.netflix.tools.ja.project.ProjectTarget;
import com.netflix.tools.json.Json;
import com.netflix.tools.json.JsonArray;
import com.netflix.tools.json.JsonNumber;
import com.netflix.tools.json.JsonObject;
import com.netflix.tools.json.JsonParseException;
import com.netflix.tools.json.JsonString;
import com.netflix.tools.json.JsonValue;
import com.netflix.tools.json.JsonValueException;

/**
 * Coordinates module resolution, source-tool discovery, and execution of one
 * parsed command.
 *
 * <p>This is the command workflow boundary: parsing belongs to {@link
 * JaInvocation}, while tool selection and execution belong to {@link
 * ToolRunner}.
 */
public final class CommandRunner {
    @FunctionalInterface
    public interface TemporaryDirectoryProvider {
        TemporaryDirectory create() throws IOException;
    }

    @FunctionalInterface
    public interface ToolCatalogProvider {
        ToolCatalog load() throws IOException;
    }

    private final ModuleLayer layer;
    private final ToolRuntime tools;
    private final ModuleResolver moduleResolver;
    private final ProjectResolver projectResolver;
    private final ToolCatalogProvider catalogProvider;
    private final TemporaryDirectoryProvider temporaryDirectoryProvider;
    private final JavaLauncher javaLauncher;
    private final Installer installer;

    public CommandRunner(ModuleLayer layer) throws IOException {
        this(layer, ToolRuntime.load(layer));
    }

    private CommandRunner(ModuleLayer layer, ToolRuntime tools) {
        this(layer, tools, () -> ToolCatalog.load(layer, toolModules(tools)),
                TemporaryDirectory::create, JavaProcess::launch, null);
    }

    public CommandRunner(ModuleLayer layer, ToolRuntime tools, ToolCatalog catalog,
                         TemporaryDirectoryProvider temporaryDirectoryProvider) {
        this(layer, tools, catalog, temporaryDirectoryProvider, JavaProcess::launch,
                null);
    }

    public CommandRunner(ModuleLayer layer, ToolRuntime tools, ToolCatalogProvider catalogProvider,
                         TemporaryDirectoryProvider temporaryDirectoryProvider) {
        this(layer, tools, catalogProvider, temporaryDirectoryProvider, JavaProcess::launch,
                null);
    }

    public CommandRunner(ModuleLayer layer, ToolRuntime tools, ToolCatalog catalog,
                         TemporaryDirectoryProvider temporaryDirectoryProvider, JavaLauncher javaLauncher) {
        this(layer, tools, catalog, temporaryDirectoryProvider, javaLauncher, null);
    }

    public CommandRunner(ModuleLayer layer, ToolRuntime tools, ToolCatalog catalog,
                         TemporaryDirectoryProvider temporaryDirectoryProvider, JavaLauncher javaLauncher, Installer installer) {
        this(layer, tools, () -> catalog, temporaryDirectoryProvider, javaLauncher,
                installer);
    }

    private CommandRunner(ModuleLayer layer, ToolRuntime tools, ToolCatalogProvider catalogProvider,
                          TemporaryDirectoryProvider temporaryDirectoryProvider, JavaLauncher javaLauncher, Installer installer) {
        this.layer = layer;
        this.tools = tools;
        this.moduleResolver = new ModuleResolver(tools);
        this.projectResolver = new ProjectResolver(moduleResolver);
        this.catalogProvider = catalogProvider;
        this.temporaryDirectoryProvider = temporaryDirectoryProvider;
        this.javaLauncher = javaLauncher;
        this.installer = installer;
    }

    public int run(JaInvocation commandLine, InputStream in, PrintStream out,
                   PrintStream err)
            throws IOException {
        CommandAvailability.requireRuntime(commandLine);
        if (commandLine.verbose() && !tools.verbose()) {
            var catalog = usesToolCatalog(commandLine) ? catalogProvider.load() : new ToolCatalog(List.of());
            return new CommandRunner(layer, tools.withVerbose(catalog.definitions(), err), () -> catalog, temporaryDirectoryProvider, verbose(javaLauncher, err), installer)
                    .run(commandLine, in, out, err);
        }
        commandLine = commandLine.resolveProjects(tools, in, err);
        if (commandLine.command().equals(new Builtin(BuiltinCommand.PROJECTS))) {
            return ProjectsCommand.run(commandLine.projectContext()
                    .orElseThrow(),
                    out);
        }
        if (commandLine.command() instanceof Init(var request)) {
            ModuleInitializer.initialize(commandLine.workingDirectory(), request);
            return 0;
        }
        var catalog = usesToolCatalog(commandLine) ? catalogProvider.load().withDiscovered(tools) : new ToolCatalog(List.of());
        boolean moduleHashesAlreadyVerified = loadsScopedTools(commandLine, catalog);
        var scopedTools = moduleHashesAlreadyVerified ? toolsOnModulePath(commandLine, catalog, in, out, err).orElse(null) : null;
        return run(commandLine, in, out, err, catalog, scopedTools,
                moduleHashesAlreadyVerified, null);
    }

    private int run(
            JaInvocation commandLine,
            InputStream in,
            PrintStream out,
            PrintStream err,
            ToolCatalog catalog,
            ScopedTools scopedTools,
            boolean moduleHashesAlreadyVerified,
            InsightSearchCoordinator insightSearch)
            throws IOException {
        var selectedTools = scopedTools == null ? tools : scopedTools.services();
        var selectedCatalog = scopedTools == null ? catalog : scopedTools.catalog();
        if (commandLine.verbose()) {
            selectedTools = selectedTools.withVerbose(selectedCatalog.definitions());
        }
        var selectedToolRunner = scopedTools == null ? new ToolRunner(layer, tools, catalog, javaLauncher) : new ToolRunner(scopedTools.layer(), scopedTools.controller(), selectedTools, tools, selectedCatalog, javaLauncher);
        CommandAvailability.require(commandLine, selectedTools, selectedCatalog);
        var globalInsight = runGlobalInsight(commandLine, out, err, selectedCatalog, scopedTools,
                moduleHashesAlreadyVerified);
        if (globalInsight.isPresent()) {
            return globalInsight.orElseThrow();
        }
        if (commandLine.command() instanceof Tools) {
            selectedCatalog.definitions().forEach(definition -> out.println(definition.name()));
            return 0;
        }
        if (commandLine.command() instanceof Require(var request)) {
            return new ModuleRequirements(moduleResolver, tools).apply(
                    commandLine.moduleSourcePath().orElseThrow(),
                    commandLine.rootModules(),
                    commandLine.resolutionArguments(),
                    request,
                    in,
                    out,
                    err);
        }

        if (commandLine.command().equals(new Builtin(BuiltinCommand.ASSEMBLE))) {
            var moduleSourcePath = commandLine.moduleSourcePath().orElseThrow(() -> new IllegalArgumentException("assemble requires a module source path"));
            return new AssembleCommand(tools, selectedCatalog.definitions(), selectedToolRunner.providerResolutionOptions("javadoc", ResolutionOptions.EMPTY))
                    .run(commandLine, moduleSourcePath, in, out, err);
        }
        if (commandLine.command().equals(new Builtin(BuiltinCommand.MAVEN))) {
            var moduleSourcePath = commandLine.moduleSourcePath().orElseThrow(() -> new IllegalArgumentException("maven requires a module source path"));
            return new MavenCommand(tools, selectedCatalog.definitions(), selectedToolRunner.providerResolutionOptions("javadoc", ResolutionOptions.EMPTY))
                    .run(commandLine, moduleSourcePath, in, out, err);
        }

        if (commandLine.command().equals(new Builtin(BuiltinCommand.IDEA))) {
            var moduleSourcePath = commandLine.moduleSourcePath().orElseThrow(() -> new IllegalArgumentException("idea requires a module source path"));
            return new IdeaCommand(tools).run(commandLine, moduleSourcePath, in, out, err);
        }

        var temporaryDirectory = temporaryDirectory(commandLine);
        try {
            var resolutionArguments = new ArrayList<>(commandLine.resolutionArguments());
            if (hasSourceModules(commandLine) && !moduleHashesAlreadyVerified) {
                resolutionArguments.add("--verify-module-hashes");
            }
            var applicationTarget = applicationTarget(commandLine).map(target -> ApplicationTarget.resolve(target, tools, in, err));
            if (applicationTarget.isPresent()) {
                resolutionArguments.addAll(applicationTarget.orElseThrow()
                        .resolutionArguments());
            }
            if (ProjectResolver.external(commandLine) && selectedToolRunner.requiresSelectedModule(commandLine)) {
                var moduleArguments = projectResolver.resolve(commandLine, resolutionArguments,
                        new ResolutionOptions(Set.of("module=list"), false), in, err);
                commandLine = commandLine.withProjectModules(ToolArguments.selectedModules(moduleArguments));
            }
            var initialToolResolution = selectedToolRunner.supports(commandLine) ? Optional.of(selectedToolRunner.initialResolution(commandLine)) : Optional.<ResolutionRequest>empty();
            if (commandLine.command() instanceof Tool && (commandLine.moduleSourcePath().isEmpty() && !ProjectResolver.external(commandLine) || !initialToolResolution.orElseThrow().resolvesModules())) {
                if (insightSearch != null && commandLine.command() instanceof Tool(var name) && name.equals("jist")) {
                    commandLine = withToolArguments(commandLine, insightSearch.arguments(
                            commandLine.toolArguments(), List.of(), commandLine.workingDirectory()));
                }
                var invocation = selectedToolRunner.prepare(commandLine, Set.of());
                return selectedToolRunner.run(
                        commandLine,
                        invocation,
                        resolutionArguments,
                        new ResolvedToolArguments(List.of(), Set.of(), Map.of()),
                        in,
                        out,
                        err);
            }
            if (initialToolResolution.isPresent()) {
                resolutionArguments = new ArrayList<>(initialToolResolution.orElseThrow()
                        .arguments(resolutionArguments));
            }
            List<String> configurationArguments = List.of();
            Set<ModuleDescriptor> resolvedDescriptors = Set.of();
            Optional<PreparedInvocation> toolInvocation = Optional.empty();
            if (initialToolResolution.filter(ResolutionRequest::resolveActivation).isPresent()) {
                ResolvedModules resolvedModules;
                if (scopedTools != null && !ProjectResolver.external(commandLine) && scopedTools.resolutionArguments().equals(resolutionArguments)) {
                    configurationArguments = scopedTools.configurationArguments();
                    resolvedModules = scopedTools.resolvedModules();
                } else {
                    var options = ProjectResolver.external(commandLine) ? ResolutionOptions.PROJECT_PATHS : ResolutionOptions.MODULE_PATHS;
                    var modulePathArguments = projectResolver.resolve(commandLine, resolutionArguments, options, in, err);
                    resolvedModules = ResolvedModules.read(modulePathArguments, layer.configuration());
                }
                var prepared = selectedToolRunner.prepare(commandLine, resolvedModules.names());
                if (selectsActivatedRoots(commandLine)) {
                    var activation = prepared.definition()
                            .activation()
                            .orElse(null);
                    var selectedRoots = activation == null ? commandLine.rootModules() : resolvedModules.rootsRequiredFor(commandLine.rootModules(), activation);
                    if (!selectedRoots.isEmpty()) {
                        commandLine = commandLine.withRootModules(selectedRoots);
                        resolutionArguments = new ArrayList<>(ResolutionArguments.withRoots(resolutionArguments, selectedRoots));
                    }
                }
                resolvedDescriptors = resolvedModules.descriptors(ProjectResolver.external(commandLine)
                        ? resolvedModules.names().stream().sorted().toList() : commandLine.rootModules());
                toolInvocation = Optional.of(selectedToolRunner.prepare(commandLine, resolvedModules.names()));
            } else if (initialToolResolution.isPresent()) {
                toolInvocation = Optional.of(selectedToolRunner.prepare(commandLine, Set.of()));
            }
            var requestedOptions = toolInvocation.isPresent() ? toolInvocation.orElseThrow().resolutionOptions() : workflowResolutionOptions(commandLine, selectedToolRunner);
            List<String> launchArguments = requestedOptions.active() ? projectResolver.resolve(commandLine, resolutionArguments, requestedOptions,
                    commandLine.toolArguments(), in, err)
                    : List.of();
            if (commandLine.command() instanceof Run(var target) && target.filter(CommandRunner::hasExplicitMainClass).isPresent()) {
                var explicitLaunchArguments = new ArrayList<>(launchArguments);
                explicitLaunchArguments.add("--module");
                explicitLaunchArguments.add(target.orElseThrow());
                launchArguments = List.copyOf(explicitLaunchArguments);
            }
            var filtersSourceModules = commandLine.moduleSourcePath().isPresent() && commandLine.command() instanceof Install;
            List<String> filteringCompileArguments = filtersSourceModules ? moduleResolver.resolve(resolutionArguments, ResolutionOptions.JAVAC, in, err) : List.of();
            var resolved = !resolvedDescriptors.isEmpty()
                    ? new ResolvedToolArguments(launchArguments, resolvedDescriptors, Map.of())
                    : configurationArguments.isEmpty() ? new ResolvedToolArguments(launchArguments, Set.of(), Map.of()) : ResolvedToolArguments.resolve(launchArguments, configurationArguments, layer);
            if (applicationTarget.flatMap(ApplicationTarget::version).isPresent()) {
                resolved = resolved.withModuleVersion(
                        applicationTarget.orElseThrow().moduleName(),
                        applicationTarget.orElseThrow()
                                         .version()
                                         .orElseThrow());
            }

            if (toolInvocation.isPresent()) {
                if (insightSearch != null && commandLine.command() instanceof Tool(var name) && name.equals("jist")) {
                    commandLine = withToolArguments(commandLine, insightSearch.arguments(
                            commandLine.toolArguments(), resolved.arguments(), commandLine.workingDirectory()));
                    toolInvocation = Optional.of(selectedToolRunner.prepare(commandLine, resolved.modules()));
                }
                return selectedToolRunner.run(commandLine, toolInvocation.orElseThrow(), resolutionArguments, resolved, in,
                        out, err);
            }
            if (materializes(commandLine)) {
                return 0;
            }
            if (launchesJava(commandLine)) {
                var arguments = new ArrayList<>(resolved.arguments());
                if (commandLine.command().equals(new Builtin(BuiltinCommand.LIST))) {
                    arguments.add("--list-modules");
                }
                arguments.addAll(commandLine.toolArguments());
                return javaLauncher.run(arguments, in, out, err);
            }
            return runWorkflow(
                    commandLine,
                    resolved,
                    resolutionArguments,
                    filteringCompileArguments,
                    applicationTarget,
                    selectedCatalog,
                    selectedToolRunner,
                    in,
                    out,
                    err);
        } finally {
            if (temporaryDirectory.isPresent()) {
                temporaryDirectory.get().close();
            }
        }
    }

    private OptionalInt runGlobalInsight(
            JaInvocation commandLine,
            PrintStream out,
            PrintStream err,
            ToolCatalog catalog,
            ScopedTools scopedTools,
            boolean moduleHashesAlreadyVerified) {
        if (!globalInsight(commandLine)) {
            return OptionalInt.empty();
        }
        var targets = insightTargets(commandLine);
        boolean buildScope = commandLine.projectContext().orElseThrow().selection() instanceof BuildScope;
        if (targets.isEmpty() || !buildScope && targets.size() < 2) {
            return OptionalInt.empty();
        }
        boolean progress = System.console() != null && err == System.err;
        if (progress) {
            err.print("ja: searching " + targets.size() + " project contexts...\r");
            err.flush();
        }
        var results = new ArrayList<InsightResult>();
        var insightSearch = switch (commandLine.command()) {
            case Command.Find(var request) -> new InsightSearchCoordinator(request.search());
            case Command.Describe(var request) when request.subject() != DescribeRequest.Subject.TYPES ->
                    new InsightSearchCoordinator(FindRequest.Search.ALL);
            case Doc(Terminal _) -> new InsightSearchCoordinator(FindRequest.Search.ALL);
            default -> null;
        };
        int processors = Runtime.getRuntime().availableProcessors();
        int parallelism = Math.min(targets.size(), Math.max(2, Math.min(8, processors)));
        try (var executor = Executors.newFixedThreadPool(
                parallelism,
                Thread.ofVirtual().name("ja-insight-", 0).factory())) {
            var futures = targets.stream()
                    .map(target -> executor.submit(() -> runInsightContext(
                            commandLine,
                            target,
                            catalog,
                            scopedTools,
                            moduleHashesAlreadyVerified,
                            insightSearch)))
                    .toList();
            for (var future : futures) {
                try {
                    results.add(future.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while searching project contexts", e);
                } catch (ExecutionException e) {
                    throw new IllegalStateException("Unable to search project context", e.getCause());
                }
            }
        } finally {
            if (progress) {
                err.print("\r\033[2K");
                err.flush();
            }
        }

        boolean declarationSearch = commandLine.command() instanceof Command.Find(var request)
                && request.question() == FindRequest.Question.DECLARATIONS;
        boolean successful = results.stream().anyMatch(result -> result.status() == 0);
        var failures = results.stream()
                .filter(result -> result.status() != 0 && !result.notFound())
                .toList();
        results.stream().filter(result -> result.status() == 0 && !result.error().isBlank())
                .forEach(result -> printInsightError(result, err));
        failures.forEach(result -> printInsightError(result, err));
        if (failures.isEmpty() && (!successful && !declarationSearch || commandLine.verbose())) {
            results.stream().filter(InsightResult::notFound)
                    .forEach(result -> printInsightError(result, err));
        }
        var originTarget = commandLine.command() instanceof Command.Describe(var request)
                && request.subject() == DescribeRequest.Subject.ORIGIN
                        ? Optional.of(request.target())
                        : Optional.<String>empty();
        boolean listing = commandLine.command() instanceof Command.Find
                || commandLine.command() instanceof Command.Describe(var request)
                        && (request.subject() == DescribeRequest.Subject.ORIGIN || request.subject() == DescribeRequest.Subject.TYPES);
        String jsonFormat = switch (commandLine.command()) {
            case Command.Find(var request) when request.format() == InsightFormat.JSON -> "ja.find";
            case Command.Describe(var request) when request.format() == InsightFormat.JSON -> "ja.describe";
            default -> null;
        };
        boolean structured = jsonFormat != null;
        boolean declarations = commandLine.command() instanceof Command.Describe(var request)
                && (request.subject() == DescribeRequest.Subject.MEMBER || request.fileOutline());
        var rows = results.stream()
                .flatMap(result -> result.rows().stream())
                .filter(row -> originTarget.isEmpty()
                        || matchesOriginTarget(row.symbolName(), originTarget.orElseThrow()))
                .map(row -> structured || declarations ? row : row.withoutDeclarations())
                .distinct();
        boolean expandedSearch = commandLine.command() instanceof Command.Find(var request) && request.expandsSource();
        if (expandedSearch || structured && commandLine.command() instanceof Command.Describe) {
            rows = rows.sorted(InsightRow.sourceOrder());
        }
        int status = !failures.isEmpty() ? failures.getFirst().status() : successful || declarationSearch ? 0 : 1;
        if (structured) {
            boolean reportAbsent = failures.isEmpty() && (!successful && !declarationSearch || commandLine.verbose());
            var diagnostics = results.stream()
                    .filter(result -> result.status() != 0 || !result.error().isBlank())
                    .filter(result -> !result.notFound() || reportAbsent)
                    .map(CommandRunner::insightDiagnostic).toList();
            InsightJsonOutput.write(out, jsonFormat, rows.map(InsightRow::data).toList(), status, diagnostics);
            return OptionalInt.of(status);
        }
        if (declarations) {
            printDeclarationDescription(rows.toList(), ((Command.Describe) commandLine.command()).request(),
                    commandLine.workingDirectory(), out);
            return OptionalInt.of(status);
        }
        var rendered = rows.map(row -> row.render(declarationSearch ? commandLine.workingDirectory() : null));
        if (listing && !expandedSearch) {
            rendered = rendered.sorted();
        }
        rendered.forEach(out::println);
        return OptionalInt.of(status);
    }

    private InsightResult runInsightContext(
            JaInvocation commandLine,
            ProjectTarget target,
            ToolCatalog catalog,
            ScopedTools scopedTools,
            boolean moduleHashesAlreadyVerified,
            InsightSearchCoordinator insightSearch) {
        try {
            var focused = focus(commandLine, target);
            InsightInvocation lookup = (arguments, out, err) -> run(
                    toolInvocation(focused, "jist", arguments), InputStream.nullInputStream(),
                    out, err, catalog, scopedTools, moduleHashesAlreadyVerified, null);
            InsightInvocation search = (arguments, out, err) -> run(
                    toolInvocation(focused, "jist", arguments), InputStream.nullInputStream(),
                    out, err, catalog, scopedTools, moduleHashesAlreadyVerified, insightSearch);
            var typeDescription = typeDescriptionRequest(commandLine);
            if (typeDescription.isPresent()) {
                var request = typeDescription.orElseThrow();
                var selection = validateEmptyDescription(
                        runInsightInvocation(target, typeLookupArguments(request), lookup), request.target(), lookup);
                if (selection.status() != 0) {
                    if (commandLine.command() instanceof Doc && selection.notFound()) {
                        return runInsightInvocation(target, insightArguments(commandLine), search);
                    }
                    return selection;
                }
                var rows = new ArrayList<InsightRow>();
                var diagnostics = new StringBuilder(selection.error());
                int status = 0;
                boolean notFound = true;
                for (var arguments : typeDescriptionArguments(commandLine, request, selection)) {
                    var result = runInsightInvocation(target, arguments, search);
                    rows.addAll(result.rows());
                    if (!result.error().isBlank()) {
                        if (!diagnostics.isEmpty()) diagnostics.append('\n');
                        diagnostics.append(result.error());
                    }
                    if (result.status() != 0 && status == 0) status = result.status();
                    notFound &= result.notFound();
                }
                return new InsightResult(target, status, rows, diagnostics.toString(), notFound);
            }
            List<String> arguments;
            String lookupDiagnostics = "";
            if (commandLine.command() instanceof Command.Find(var request)
                    && request.question() == FindRequest.Question.IMPL) {
                var selection = runInsightInvocation(target, request.arguments(), lookup);
                if (selection.status() != 0) {
                    return new InsightResult(target, selection.status(), List.of(), selection.error(), selection.notFound());
                }
                lookupDiagnostics = selection.error();
                arguments = request.implementationArguments(selection.rows().stream().map(InsightRow::symbolName).toList());
            } else {
                arguments = insightArguments(commandLine);
            }
            var result = runInsightInvocation(target, arguments, search);
            if (commandLine.command() instanceof Command.Describe(var request) && request.subject().supportsSource()) {
                result = validateEmptyDescription(result, arguments.getLast(), lookup);
            }
            return new InsightResult(target, result.status(), result.rows(), lookupDiagnostics + result.error(), result.notFound());
        } catch (Exception e) {
            int status = e instanceof ToolExecutionException failure ? failure.exitCode() : 2;
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new InsightResult(target, status, List.of(), message);
        }
    }

    @FunctionalInterface
    private interface InsightInvocation {
        int run(List<String> arguments, PrintStream out, PrintStream err) throws IOException;
    }

    private static InsightResult runInsightInvocation(ProjectTarget target, List<String> arguments,
            InsightInvocation invocation) throws IOException {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        var jsonArguments = new ArrayList<>(List.of("--format", "json"));
        jsonArguments.addAll(arguments);
        try (var out = new PrintStream(output, true, StandardCharsets.UTF_8);
                var err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
            int status = invocation.run(jsonArguments, out, err);
            return insightResult(target, status, output.toString(StandardCharsets.UTF_8), errors.toString(StandardCharsets.UTF_8));
        }
    }

    private static InsightResult validateEmptyDescription(InsightResult result, String subject,
            InsightInvocation lookup) throws IOException {
        if (result.status() != 0 || !result.rows().isEmpty()) return result;
        // A filtered member list can be empty even when its owning type exists.
        var selection = runInsightInvocation(result.target(),
                List.of("-l", "--source", "none", "--visibility", "all", subject), lookup);
        var diagnostics = Stream.of(result.error(), selection.error())
                .filter(error -> !error.isBlank()).distinct().collect(Collectors.joining("\n"));
        return new InsightResult(result.target(), selection.status(), result.rows(), diagnostics, selection.notFound());
    }

    private static Optional<DescribeRequest> typeDescriptionRequest(JaInvocation commandLine) {
        return switch (commandLine.command()) {
            case Command.Describe(var request) when request.subject() == DescribeRequest.Subject.TYPE
                    && request.target().indexOf('.') < 0 -> Optional.of(request);
            case Doc(Terminal(var symbol)) when symbol.indexOf('.') < 0 ->
                    Optional.of(new DescribeRequest(DescribeRequest.Subject.TYPE, symbol, Optional.of("doc")));
            default -> Optional.empty();
        };
    }

    private static List<String> typeLookupArguments(DescribeRequest request) {
        return List.of("-l", "--source", "none", "--kind", "type", request.target());
    }

    private static List<List<String>> typeDescriptionArguments(JaInvocation commandLine, DescribeRequest request,
            InsightResult selection) {
        return selection.rows().stream()
                .map(InsightRow::symbolName)
                .filter(symbol -> matchesOriginTarget(symbol, request.target()))
                .distinct()
                .map(symbol -> {
                    var arguments = new ArrayList<>(new DescribeRequest(request.subject(), symbol, request.sourceScope())
                            .arguments(commandLine.workingDirectory()));
                    if (commandLine.command() instanceof Doc) arguments.addAll(List.of("--break", "--no-line-number"));
                    return List.copyOf(arguments);
                })
                .toList();
    }

    private static InsightResult insightResult(ProjectTarget target, int status, String output, String errors) {
        if (output.isBlank() && status != 0) {
            return new InsightResult(target, status, List.of(), errors);
        }
        try {
            var document = Json.parse(output);
            if (!document.get("format").asString().equals("jist") || document.get("version").asInt() != 1) {
                throw new IllegalArgumentException("Unsupported jist JSON output");
            }
            var rows = document.get("results").asList().stream()
                    .map(result -> new InsightRow(
                            result.get("text").asString(),
                            result.tryGet("symbol").map(value -> value.asString()),
                            result.tryGet("origin").map(origin -> new InsightOrigin(
                                    origin.get("kind").asString(),
                                    origin.tryGet("system").map(value -> value.asString()).orElse(null),
                                    origin.tryGet("module").map(value -> value.asString()).orElse(null),
                                    origin.tryGet("version").map(value -> value.asString()).orElse(null),
                                    origin.tryGet("location").map(value -> value.asString()).orElse(null),
                                    origin.tryGet("classLocation").map(value -> value.asString()).orElse(null),
                                    origin.tryGet("line").map(value -> value.asInt()).orElse(null))),
                            result.tryGet("source").map(source -> {
                                var range = source.get("range");
                                return new InsightSource(
                                        source.get("location").asString(),
                                        source.get("lineCount").asInt(),
                                        range.get("startLine").asInt(),
                                        range.get("endLine").asInt());
                            }), insightMetadata(result), result.tryGet("declarations")
                                    .map(value -> value.asList().stream().map(InsightJsonOutput.Declaration::parse).toList())
                                    .orElse(List.of())))
                    .toList();
            int reportedStatus = document.tryGet("exitCode").map(value -> value.asInt()).orElse(status);
            if (reportedStatus != status) {
                throw new IllegalArgumentException("jist exitCode does not match provider status");
            }
            var diagnostics = document.tryGet("diagnostics").map(value -> value.asList()).orElse(List.of());
            boolean notFound = status != 0 && !diagnostics.isEmpty()
                    && diagnostics.stream().allMatch(value -> value.get("kind").asString().equals("not_found"));
            var diagnostic = errors;
            if (diagnostic.isBlank()) {
                diagnostic = diagnostics.stream().map(value -> value.get("message").asString())
                        .collect(Collectors.joining("\n"));
            }
            return new InsightResult(target, status, rows, diagnostic, notFound);
        } catch (JsonParseException | JsonValueException | IllegalArgumentException e) {
            return new InsightResult(target, 2, List.of(), "Invalid jist JSON output: " + e.getMessage()
                    + (errors.isBlank() ? "" : "\n" + errors.strip()));
        }
    }

    private static boolean globalInsight(JaInvocation commandLine) {
        if (!ProjectResolver.external(commandLine)) {
            return false;
        }
        return switch (commandLine.command()) {
            case Doc(Terminal _) -> true;
            case Command.Describe _ -> true;
            case Command.Find _ -> true;
            default -> false;
        };
    }

    private static List<ProjectTarget> insightTargets(JaInvocation commandLine) {
        var context = commandLine.projectContext().orElseThrow();
        return switch (context.selection()) {
            case BuildScope _ -> insightPath(commandLine)
                    .flatMap(path -> enclosingProject(context, path))
                    .map(Project::targets)
                    .orElseGet(() -> context.catalog().projects().stream()
                            .flatMap(project -> project.targets().stream())
                            .toList())
                    .stream()
                    .filter(target -> target.scope().isPresent())
                    .toList();
            case SelectedProjects selected -> selected.targets();
        };
    }

    private static Optional<Path> insightPath(JaInvocation commandLine) {
        if (!(commandLine.command() instanceof Command.Describe(var request))) {
            return Optional.empty();
        }
        try {
            var path = Path.of(request.target());
            if (!path.isAbsolute()) {
                path = commandLine.workingDirectory().resolve(path);
            }
            path = path.toAbsolutePath().normalize();
            return Files.exists(path) ? Optional.of(path) : Optional.empty();
        } catch (InvalidPathException e) {
            return Optional.empty();
        }
    }

    private static Optional<Project> enclosingProject(ProjectContext context, Path path) {
        Project selected = null;
        for (var project : context.catalog().projects()) {
            if (path.startsWith(project.directory())
                    && (selected == null || project.directory().getNameCount() > selected.directory().getNameCount())) {
                selected = project;
            }
        }
        return Optional.ofNullable(selected);
    }

    private static JaInvocation focus(JaInvocation invocation, ProjectTarget target) {
        var context = invocation.projectContext().orElseThrow();
        var focused = new ProjectContext(
                context.catalog(),
                new SelectedProjects(List.of(target), Origin.REQUESTED));
        return new JaInvocation(
                invocation.workingDirectory(),
                invocation.verbose(),
                invocation.command(),
                invocation.moduleSourcePath(),
                invocation.rootModules(),
                invocation.resolutionArguments(),
                invocation.toolArguments(),
                invocation.requestedProjects(),
                Optional.of(focused));
    }

    private static List<String> insightArguments(JaInvocation commandLine) {
        return switch (commandLine.command()) {
            case Doc(Terminal(var symbol)) -> List.of("--source", "doc", "--break", "--no-line-number", symbol);
            case Command.Describe(var request) -> request.arguments(commandLine.workingDirectory());
            case Command.Find(var request) -> request.arguments();
            default -> throw new IllegalArgumentException("Command does not provide Java insight: " + commandLine.command());
        };
    }

    // JSON values have no value equality; Java scalars preserve cross-context row deduplication.
    private static Map<String, String> insightMetadata(JsonValue row) {
        var metadata = new LinkedHashMap<String, String>();
        for (var field : List.of("unit", "kind", "content", "caller", "callee")) {
            row.tryGet(field).ifPresent(value -> metadata.put(field, value.asString()));
        }
        return Map.copyOf(metadata);
    }

    private static JsonValue insightDiagnostic(InsightResult result) {
        var diagnostic = new LinkedHashMap<String, JsonValue>();
        if (result.target() != null) diagnostic.put("project", JsonString.of(result.target().selector()));
        diagnostic.put("kind", JsonString.of(result.notFound() ? "not_found" : result.status() == 0 ? "warning" : "error"));
        diagnostic.put("message", JsonString.of(result.error().isBlank()
                ? "query failed with status " + result.status() : result.error().strip()));
        return JsonObject.of(diagnostic);
    }

    private static void printInsightError(InsightResult result, PrintStream err) {
        var diagnostic = result.error().strip();
        err.println("ja: " + result.target().selector() + ": "
                + (diagnostic.isEmpty() ? "query failed with status " + result.status() : diagnostic));
    }

    private static void printDeclarationDescription(List<InsightRow> rows, DescribeRequest request,
            Path workingDirectory, PrintStream out) {
        var declarations = new LinkedHashMap<InsightDefinition, Set<InsightJsonOutput.Declaration>>();
        var sources = new HashMap<InsightDefinition, InsightSource>();
        for (var row : rows) {
            var definition = InsightDefinition.of(row);
            declarations.computeIfAbsent(definition, _ -> new LinkedHashSet<>()).addAll(row.declarations());
            row.source().ifPresent(source -> sources.putIfAbsent(definition, source));
        }
        var outlineHeaders = new HashMap<InsightDefinition, String>();
        if (request.fileOutline()) {
            sources.forEach((definition, source) -> {
                if (source.lineCount() > 0) source.localLocation(workingDirectory).ifPresent(location ->
                        outlineHeaders.put(definition, location + " (" + source.lineCount() + " lines)"));
            });
        }
        boolean expanded = request.sourceScope().filter(scope -> scope.equals("type") || scope.equals("unit")).isPresent();
        var previous = new HashMap<InsightDefinition, List<String>>();
        rows.stream().map(InsightRow::withoutDeclarations).distinct().sorted(InsightRow.sourceOrder()).forEach(row -> {
            var definition = InsightDefinition.of(row);
            var selected = declarations.get(definition);
            var line = row.origin().map(InsightOrigin::line).orElse(null);
            int end = request.fileOutline() || expanded || line == null ? Integer.MAX_VALUE : selected.stream()
                    .filter(declaration -> declaration.range().size() == 2 && declaration.range().getLast() >= line)
                    .mapToInt(declaration -> declaration.range().getLast()).min().orElse(-1);
            var labels = selected.stream()
                    .filter(declaration -> request.fileOutline() && line != null
                            ? declaration.range().size() == 2 && declaration.range().getFirst().equals(line)
                            : end == Integer.MAX_VALUE || declaration.range().size() == 2 && declaration.range().getLast() == end)
                    .map(declaration -> {
                        var label = declaration.kind() + " " + declaration.selector();
                        if (!outlineHeaders.containsKey(definition) || declaration.range().size() != 2) return label;
                        int start = declaration.range().getFirst();
                        int last = declaration.range().getLast();
                        if (start < 1 || last < start) return label;
                        return (start == last ? Integer.toString(start) : start + "-" + last) + ": " + label;
                    }).distinct().toList();
            if (!labels.isEmpty()) {
                if (!previous.containsKey(definition)) Optional.ofNullable(outlineHeaders.get(definition)).ifPresent(out::println);
                if (!labels.equals(previous.put(definition, labels))) labels.forEach(out::println);
            }
            out.println(request.fileOutline() && line != null && row.metadata().containsKey("content")
                    ? line + ": " + row.metadata().get("content") : row.text());
        });
    }

    private record InsightDefinition(String unit, InsightOrigin origin) {
        static InsightDefinition of(InsightRow row) {
            return new InsightDefinition(row.metadata().get("unit"), row.origin().map(origin -> new InsightOrigin(
                    origin.kind(), origin.system(), origin.module(), origin.version(), origin.location(), origin.classLocation(), null))
                    .orElse(null));
        }
    }

    private record InsightResult(ProjectTarget target, int status, List<InsightRow> rows, String error, boolean notFound) {
        InsightResult(ProjectTarget target, int status, List<InsightRow> rows, String error) {
            this(target, status, rows, error, false);
        }

        InsightResult {
            rows = List.copyOf(rows);
        }
    }

    private record InsightRow(String text, Optional<String> symbol, Optional<InsightOrigin> origin, Optional<InsightSource> source,
            Map<String, String> metadata, List<InsightJsonOutput.Declaration> declarations) {
        InsightRow withoutDeclarations() {
            return declarations.isEmpty() ? this : new InsightRow(text, symbol, origin, source, metadata, List.of());
        }

        JsonValue data() {
            var row = new LinkedHashMap<String, JsonValue>();
            row.put("text", JsonString.of(text));
            symbol.ifPresent(value -> row.put("symbol", JsonString.of(value)));
            metadata.forEach((field, value) -> row.put(field, JsonString.of(value)));
            if (!declarations.isEmpty()) row.put("declarations", JsonArray.of(declarations.stream()
                    .map(InsightJsonOutput.Declaration::json).toList()));
            origin.ifPresent(value -> {
                var fields = new LinkedHashMap<String, JsonValue>();
                fields.put("kind", JsonString.of(value.kind()));
                put(fields, "system", value.system());
                put(fields, "module", value.module());
                put(fields, "version", value.version());
                put(fields, "location", value.location());
                put(fields, "classLocation", value.classLocation());
                if (value.line() != null) fields.put("line", JsonNumber.of(value.line()));
                row.put("origin", JsonObject.of(fields));
            });
            source.ifPresent(value -> row.put("source", JsonObject.of(Map.of(
                    "location", JsonString.of(value.location()), "lineCount", JsonNumber.of(value.lineCount()),
                    "range", JsonObject.of(Map.of("startLine", JsonNumber.of(value.startLine()),
                            "endLine", JsonNumber.of(value.endLine())))))));
            return JsonObject.of(row);
        }

        private static void put(Map<String, JsonValue> fields, String name, String value) {
            if (value != null) fields.put(name, JsonString.of(value));
        }

        static Comparator<InsightRow> sourceOrder() {
            var text = Comparator.nullsFirst(Comparator.<String>naturalOrder());
            var origins = Comparator.comparing(InsightOrigin::kind, text)
                    .thenComparing(InsightOrigin::system, text)
                    .thenComparing(InsightOrigin::module, text)
                    .thenComparing(InsightOrigin::version, text)
                    .thenComparing(InsightOrigin::location, text)
                    .thenComparing(InsightOrigin::classLocation, text)
                    .thenComparing(InsightOrigin::line, Comparator.nullsLast(Comparator.naturalOrder()));
            return Comparator.comparing(row -> row.origin.orElse(null), Comparator.nullsLast(origins));
        }

        String symbolName() {
            return symbol.orElseThrow(() -> new IllegalArgumentException("Missing jist listing symbol"));
        }

        String render(Path workingDirectory) {
            if (workingDirectory != null) {
                var location = source.flatMap(value -> value.render(workingDirectory));
                if (location.isPresent()) {
                    return location.orElseThrow() + ": " + text;
                }
            }
            return text;
        }
    }

    private record InsightSource(String location, int lineCount, int startLine, int endLine) {
        Optional<String> render(Path workingDirectory) {
            if (lineCount < 1 || startLine < 1 || endLine < startLine) {
                return Optional.empty();
            }
            var range = startLine == endLine ? Integer.toString(startLine) : startLine + "-" + endLine;
            return localLocation(workingDirectory).map(location -> location + ":" + range + " of " + lineCount);
        }

        Optional<String> localLocation(Path workingDirectory) {
            try {
                var path = location.startsWith("file:") ? Path.of(URI.create(location)) : Path.of(location);
                if (!path.isAbsolute()) {
                    path = workingDirectory.resolve(path);
                }
                path = path.toAbsolutePath().normalize();
                if (!Files.isRegularFile(path)) {
                    return Optional.empty();
                }
                var base = workingDirectory.toAbsolutePath().normalize();
                Path displayed;
                try {
                    displayed = base.relativize(path);
                } catch (IllegalArgumentException _) {
                    displayed = path;
                }
                return Optional.of(displayed.toString());
            } catch (IllegalArgumentException _) {
                return Optional.empty();
            }
        }
    }

    private record InsightOrigin(String kind, String system, String module, String version, String location,
            String classLocation, Integer line) {}

    private static ResolutionOptions workflowResolutionOptions(JaInvocation commandLine, ToolRunner toolRunner) {
        if (commandLine.command() instanceof Run(var target) && target.filter(CommandRunner::hasExplicitMainClass).isPresent()) {
            return ResolutionOptions.RUNTIME_WITH_ACCESS;
        }
        if (commandLine.command() instanceof Doc
                || commandLine.command() instanceof Command.Describe || commandLine.command() instanceof Command.Find) {
            var provider = commandLine.command() instanceof Doc(Browse _) ? "jdocserver" : "jist";
            return toolRunner.providerResolutionOptions(provider,
                    BuiltinCommand.from(commandLine.command())
                            .orElseThrow()
                            .resolutionOptions());
        }
        return BuiltinCommand.from(commandLine.command())
                .orElseThrow()
                .resolutionOptions();
    }

    private static boolean selectsActivatedRoots(JaInvocation commandLine) {
        return commandLine.command().equals(new Builtin(BuiltinCommand.TEST)) || commandLine.command().equals(new Builtin(BuiltinCommand.BENCH));
    }

    private static boolean hasExplicitMainClass(String target) {
        return target.indexOf('/') >= 0;
    }

    private static boolean materializes(JaInvocation commandLine) {
        return commandLine.command() instanceof Builtin(var builtin) && builtin.execution() instanceof Materialize;
    }

    private static boolean launchesJava(JaInvocation commandLine) {
        if (commandLine.command() instanceof Run) {
            return true;
        }
        return commandLine.command() instanceof Builtin(var builtin) && builtin.execution() instanceof LaunchJava;
    }

    private int runWorkflow(
            JaInvocation commandLine,
            ResolvedToolArguments resolved,
            List<String> resolutionArguments,
            List<String> filteringCompileArguments,
            Optional<ApplicationTarget> applicationTarget,
            ToolCatalog selectedCatalog,
            ToolRunner toolRunner,
            InputStream in,
            PrintStream out,
            PrintStream err)
            throws IOException {
        InsightInvocation insight = (arguments, selectedOut, selectedErr) -> toolRunner.run(
                toolInvocation(commandLine, "jist", arguments), resolutionArguments,
                resolved, in, selectedOut, selectedErr);
        var typeDescription = typeDescriptionRequest(commandLine);
        if (typeDescription.isPresent()) {
            var request = typeDescription.orElseThrow();
            var selection = validateEmptyDescription(
                    runInsightInvocation(null, typeLookupArguments(request), insight), request.target(), insight);
            if (!(commandLine.command() instanceof Doc && selection.notFound())) {
                if (!selection.error().isBlank()) err.println(selection.error().stripTrailing());
                boolean structured = commandLine.command() instanceof Command.Describe(var description)
                        && description.format() == InsightFormat.JSON;
                var diagnostics = new ArrayList<JsonValue>();
                if (selection.status() != 0 || !selection.error().isBlank()) diagnostics.add(insightDiagnostic(selection));
                if (selection.status() != 0) {
                    if (structured) {
                        InsightJsonOutput.write(out, "ja.describe", selection.rows().stream().map(InsightRow::data).toList(),
                                selection.status(), diagnostics);
                    }
                    return selection.status();
                }
                var rows = new ArrayList<InsightRow>();
                int status = 0;
                for (var arguments : typeDescriptionArguments(commandLine, request, selection)) {
                    var result = runInsightInvocation(null, arguments, insight);
                    if (!result.error().isBlank()) err.println(result.error().stripTrailing());
                    if (result.status() != 0 || !result.error().isBlank()) diagnostics.add(insightDiagnostic(result));
                    if (structured) rows.addAll(result.rows());
                    else result.rows().stream().map(InsightRow::text).forEach(out::println);
                    if (status == 0 && result.status() != 0) status = result.status();
                }
                if (structured) {
                    InsightJsonOutput.write(out, "ja.describe", rows.stream().distinct().sorted(InsightRow.sourceOrder())
                            .map(InsightRow::data).toList(), status, diagnostics);
                }
                return status;
            }
        }
        if (commandLine.command() instanceof Doc(var request)) {
            String provider;
            var arguments = new ArrayList<String>();
            switch (request) {
                case Terminal(var symbol) -> {
                    provider = "jist";
                    arguments.addAll(List.of("--source", "doc", "--break", "--no-line-number", symbol));
                }
                case Browse(var type) -> {
                    provider = "jdocserver";
                    arguments.add(type.map(value -> "--browse=" + value)
                                      .orElse("--browse"));
                }
            }
            return toolRunner.run(toolInvocation(commandLine, provider, arguments), resolutionArguments,
                    resolved, in, out, err);
        }
        if (commandLine.command() instanceof Command.Describe(var request)) {
            var arguments = request.arguments(commandLine.workingDirectory());
            if (request.subject() == DescribeRequest.Subject.TYPES && request.format() == InsightFormat.TEXT) {
                return insight.run(arguments, out, err);
            }
            var result = runInsightInvocation(null, arguments, insight);
            if (request.subject().supportsSource()) {
                result = validateEmptyDescription(result, arguments.getLast(), insight);
            }
            if (!result.error().isBlank()) err.println(result.error().stripTrailing());
            var rows = result.rows().stream();
            if (request.subject() == DescribeRequest.Subject.ORIGIN) {
                rows = rows.filter(row -> matchesOriginTarget(row.symbolName(), request.target())).distinct()
                        .sorted(Comparator.comparing(InsightRow::text));
            }
            if (request.format() == InsightFormat.JSON) {
                var diagnostics = result.status() != 0 || !result.error().isBlank()
                        ? List.of(insightDiagnostic(result)) : List.<JsonValue>of();
                InsightJsonOutput.write(out, "ja.describe", rows.distinct().sorted(InsightRow.sourceOrder())
                        .map(InsightRow::data).toList(), result.status(), diagnostics);
            } else if (request.subject() == DescribeRequest.Subject.MEMBER || request.fileOutline()) {
                printDeclarationDescription(rows.toList(), request, commandLine.workingDirectory(), out);
            } else {
                rows.map(InsightRow::text).forEach(out::println);
            }
            return result.status();
        }
        if (commandLine.command() instanceof Command.Find(var request)) {
            var arguments = request.arguments();
            var diagnostics = new ArrayList<JsonValue>();
            if (request.question() == FindRequest.Question.IMPL) {
                var selection = runInsightInvocation(null, arguments, insight);
                if (!selection.error().isBlank()) err.println(selection.error().stripTrailing());
                if (selection.status() != 0 || !selection.error().isBlank()) diagnostics.add(insightDiagnostic(selection));
                if (selection.status() != 0) {
                    if (request.format() == InsightFormat.JSON) {
                        InsightJsonOutput.write(out, "ja.find", List.of(), selection.status(), diagnostics);
                    }
                    return selection.status();
                }
                arguments = request.implementationArguments(selection.rows().stream().map(InsightRow::symbolName).toList());
            }
            var sourceArguments = InsightSearchCoordinator.arguments(request.search(), arguments);
            if (request.format() == InsightFormat.JSON) {
                var result = runInsightInvocation(null, sourceArguments, insight);
                if (!result.error().isBlank()) err.println(result.error().stripTrailing());
                if (result.status() != 0 || !result.error().isBlank()) diagnostics.add(insightDiagnostic(result));
                InsightJsonOutput.write(out, "ja.find", result.rows().stream().distinct().map(InsightRow::data).toList(), result.status(), diagnostics);
                return result.status();
            }
            return toolRunner.run(toolInvocation(commandLine, "jist", sourceArguments), resolutionArguments,
                    resolved, in, out, err);
        }
        if (commandLine.command().equals(new Builtin(BuiltinCommand.GENERATE))) {
            return new SourceGenerator(tools).generate(
                    resolutionArguments,
                    resolved.arguments(),
                    commandLine.moduleSourcePath()
                               .map(ModuleSourcePath::modules)
                               .orElseGet(Map::of),
                    commandLine.toolArguments(),
                    out,
                    err);
        }
        if (commandLine.command() instanceof Install(var request)) {
            return new InstallCommand(tools, selectedCatalog.definitions(), installer).run(commandLine, request, resolved, filteringCompileArguments, applicationTarget, in,
                    out, err);
        }
        throw new IllegalArgumentException("Command " + commandLine.command() + " is not implemented");
    }

    private static boolean matchesOriginTarget(String symbol, String target) {
        if (symbol.equals(target) || symbol.endsWith("." + target)) return true;
        int parameters = symbol.indexOf('(');
        var name = parameters < 0 ? symbol : symbol.substring(0, parameters);
        return name.equals(target) || name.endsWith("." + target);
    }

    private static JaInvocation toolInvocation(JaInvocation invocation, String tool, List<String> arguments) {
        return new JaInvocation(
                invocation.workingDirectory(),
                invocation.verbose(),
                new Tool(tool),
                invocation.moduleSourcePath(),
                invocation.rootModules(),
                invocation.resolutionArguments(),
                arguments,
                invocation.requestedProjects(),
                invocation.projectContext());
    }

    private static JaInvocation withToolArguments(JaInvocation invocation, List<String> arguments) {
        return new JaInvocation(
                invocation.workingDirectory(),
                invocation.verbose(),
                invocation.command(),
                invocation.moduleSourcePath(),
                invocation.rootModules(),
                invocation.resolutionArguments(),
                arguments,
                invocation.requestedProjects(),
                invocation.projectContext());
    }

    private Optional<TemporaryDirectory> temporaryDirectory(JaInvocation commandLine) throws IOException {
        if (commandLine.moduleSourcePath().isEmpty() || !usesTemporaryOutput(commandLine)) {
            return Optional.empty();
        }
        return Optional.of(temporaryDirectoryProvider.create());
    }

    private static Optional<String> applicationTarget(JaInvocation commandLine) {
        return commandLine.command() instanceof Install(var request) ? request.target() : Optional.empty();
    }

    private Optional<ScopedTools> toolsOnModulePath(JaInvocation commandLine, ToolCatalog catalog, InputStream in,
            PrintStream out, PrintStream err)
            throws IOException {
        var baseResolutionArguments = List.copyOf(commandLine.resolutionArguments());
        var resolutionArguments = new ArrayList<>(baseResolutionArguments);
        if (hasSourceModules(commandLine)) {
            resolutionArguments.add("--verify-module-hashes");
        }
        var modulePathArguments = projectResolver.resolve(commandLine, resolutionArguments, ResolutionOptions.MODULE_PATHS, in, err);
        var resolvedModules = ResolvedModules.read(modulePathArguments, layer.configuration());
        var providerModules = resolvedModules.toolProviderModules();
        if (providerModules.isEmpty()) {
            return Optional.empty();
        }

        var sourceModules = resolvedModules.sourceModules();
        List<String> arguments;
        if (sourceModules.stream().anyMatch(providerModules::contains)) {
            var providerArguments = new ArrayList<>(ResolutionArguments.withAddedModules(modulePathArguments,
                    providerModules.stream()
                            .sorted()
                            .toList()));
            if (hasSourceModules(commandLine)) {
                providerArguments.add("--verify-module-hashes");
            }
            arguments = projectResolver.resolve(commandLine, providerArguments, ResolutionOptions.CONFIGURATION, in, err);
        } else {
            arguments = ResolutionArguments.withAddedModules(modulePathArguments,
                    providerModules.stream()
                            .sorted()
                            .toList());
        }
        var preferredModules = preferredProviderModules(commandLine, catalog, providerModules);
        var resolution = Configurations.resolve(layer.configuration(), arguments, preferredModules);
        var moduleNames = resolution.definedModules();
        if (moduleNames.isEmpty()) {
            return Optional.empty();
        }

        Controller controller = null;
        var scopedLayer = layer;
        ToolRuntime scopedServices;
        if (resolution.requiresFork()) {
            var runtimeArguments = projectResolver.resolve(commandLine,
                    ResolutionArguments.withAddedModules(modulePathArguments, providerModules.stream().sorted().toList()),
                    ResolutionOptions.COMPLETE_RUNTIME_WITH_ACCESS, in, err);
            scopedServices = ToolRuntime.forked(runtimeArguments, moduleNames, javaLauncher, out, err);
        } else {
            controller = resolution.defineLayer(layer);
            scopedLayer = controller.layer();
            scopedServices = ToolRuntime.load(scopedLayer, moduleNames);
        }
        var moduleCatalog = ToolCatalog.load(resolution.configuration(), moduleNames);
        var selectedServices = tools.withOverrides(scopedServices);
        moduleCatalog = moduleCatalog.withDiscovered(scopedServices);
        requireNoDuplicateTools(catalog, moduleCatalog, scopedServices);

        var definitions = new ArrayList<>(catalog.definitions());
        var existing = definitions.stream()
                .map(ToolDefinition::name)
                .collect(Collectors.toSet());
        moduleCatalog.definitions().stream()
                .filter(definition -> scopedServices.contains(definition.provider()))
                .filter(definition -> !tools.contains(definition.provider()))
                .filter(definition -> scopedServices.moduleName(definition.provider())
                        .filter(moduleNames::contains)
                        .isPresent())
                .filter(definition -> !existing.contains(definition.name()))
                .forEach(definitions::add);
        return Optional.of(new ScopedTools(scopedLayer, controller, selectedServices, new ToolCatalog(definitions), baseResolutionArguments, arguments,
                resolvedModules));
    }

    private Set<String> preferredProviderModules(JaInvocation commandLine, ToolCatalog catalog, Set<String> providerModules) {
        if (commandLine.command() instanceof Tools) {
            return providerModules;
        }
        Optional<ToolDefinition> definition = switch (commandLine.command()) {
            case Tool(var name) -> catalog.find(name);
            case Builtin(var builtin) -> builtin.execution() instanceof ToolBacked(var tool) ? catalog.find(tool) : Optional.empty();
            default -> Optional.empty();
        };
        if (definition.filter(selected -> selected.launch() == Launch.PROVIDER).isEmpty()) {
            return Set.of();
        }
        var selected = definition.orElseThrow();
        return selected.module()
                       .or(() -> tools.moduleName(selected.provider()))
                       .filter(providerModules::contains)
                       .map(Set::of)
                       .orElseGet(Set::of);
    }

    private static void requireNoDuplicateTools(ToolCatalog catalog, ToolCatalog scopedCatalog, ToolRuntime scopedServices) {
        scopedCatalog.definitions().stream()
                .map(ToolDefinition::name)
                .filter(name -> catalog.find(name).isPresent())
                .filter(name -> scopedServices == null || !providesDeclaredTool(catalog.definition(name), scopedCatalog.definition(name), scopedServices))
                .findFirst()
                .ifPresent(name -> {
                    throw new IllegalArgumentException("Duplicate tool: " + name);
                });
    }

    private static boolean providesDeclaredTool(ToolDefinition definition, ToolDefinition scopedDefinition, ToolRuntime scopedServices) {
        return definition.provider().equals(scopedDefinition.provider()) && scopedServices.moduleName(scopedDefinition.provider()).isPresent();
    }

    private static JavaLauncher verbose(JavaLauncher launcher, PrintStream log) {
        return (arguments, in, out, err) -> {
            VerboseLog.executing(log, "java", arguments);
            return launcher.run(arguments, in, out, err);
        };
    }

    private static Set<String> toolModules(ToolRuntime tools) {
        return tools.names().stream()
                .map(tools::moduleName)
                .flatMap(Optional::stream)
                .collect(Collectors.toUnmodifiableSet());
    }

    private static boolean usesToolCatalog(JaInvocation commandLine) {
        if (commandLine.command() instanceof Tool || commandLine.command() instanceof Tools) {
            return true;
        }
        var builtin = BuiltinCommand.from(commandLine.command()).orElse(null);
        return builtin != null
                && (builtin.execution() instanceof ToolBacked
                        || builtin == BuiltinCommand.DOC
                        || builtin == BuiltinCommand.DESCRIBE
                        || builtin == BuiltinCommand.FIND
                        || builtin == BuiltinCommand.INSTALL
                        || builtin == BuiltinCommand.ASSEMBLE
                        || builtin == BuiltinCommand.MAVEN);
    }

    private boolean loadsScopedTools(JaInvocation commandLine, ToolCatalog catalog) throws IOException {
        if (commandLine.moduleSourcePath().isEmpty() && !ProjectResolver.external(commandLine)) {
            return false;
        }
        if (commandLine.command() instanceof Tools) {
            return true;
        }
        Optional<ToolDefinition> definition = switch (commandLine.command()) {
            case Tool(var name) -> catalog.find(name);
            case Builtin(var builtin) -> builtin.execution() instanceof ToolBacked(var tool) ? catalog.find(tool) : Optional.empty();
            default -> Optional.empty();
        };
        if (definition.isEmpty() || !tools.contains(definition.orElseThrow()
                .provider())) {
            return commandLine.command() instanceof Tool || commandLine.command() instanceof Builtin(var builtin) && builtin.execution() instanceof ToolBacked;
        }
        var selected = definition.orElseThrow();
        var module = selected.module().or(() -> tools.moduleName(selected.provider()));
        return commandLine.moduleSourcePath().isPresent() && module.isPresent()
                && sourceSelects(commandLine.moduleSourcePath().orElseThrow(), module.orElseThrow());
    }

    private static boolean sourceSelects(ModuleSourcePath sourcePath, String moduleName) throws IOException {
        if (sourcePath.modules().containsKey(moduleName)) {
            return true;
        }
        for (var path : sourcePath.modules().values()) {
            var descriptor = ModuleInfo.descriptor(ModuleInfo.descriptorPath(path));
            if (descriptor.requires().stream()
                    .anyMatch(require -> require.name().equals(moduleName))) {
                return true;
            }
        }
        return false;
    }

    private record ScopedTools(ModuleLayer layer, Controller controller, ToolRuntime services, ToolCatalog catalog,
            List<String> resolutionArguments, List<String> configurationArguments, ResolvedModules resolvedModules) {
        ScopedTools {
            resolutionArguments = List.copyOf(resolutionArguments);
            configurationArguments = List.copyOf(configurationArguments);
        }
    }

    private static boolean hasSourceModules(JaInvocation commandLine) {
        if (commandLine.moduleSourcePath().isPresent()) {
            return true;
        }
        return commandLine.resolutionArguments().stream()
                .anyMatch(argument -> argument.equals("--module-source-path") || argument.startsWith("--module-source-path="));
    }

    private static boolean usesTemporaryOutput(JaInvocation commandLine) {
        return switch (commandLine.command()) {
            case Builtin(var builtin) -> builtin == BuiltinCommand.GENERATE;
            case Tool _ -> false;
            case Tools _ -> false;
            case Init _ -> false;
            case Require _ -> false;
            case Install _ -> false;
            case Run _ -> false;
            case Doc _ -> false;
            case Command.Describe _ -> false;
            case Command.Find _ -> false;
        };
    }
}
