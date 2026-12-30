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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.netflix.tools.ja.Command.Builtin;
import com.netflix.tools.ja.Command.Install;
import com.netflix.tools.ja.Command.Require;
import com.netflix.tools.ja.Command.Run;
import com.netflix.tools.ja.project.Project;
import com.netflix.tools.ja.project.ProjectContext;

final class ModuleProjectScope {
    private ModuleProjectScope() {}

    static JaInvocation apply(JaInvocation invocation, ProjectContext context) throws IOException {
        var command = invocation.command();
        boolean parseDescriptors = !command.equals(new Builtin(BuiltinCommand.COMPILE));
        var sources = ModuleSourcePath.discover(invocation.workingDirectory(), parseDescriptors).orElseThrow(() -> new IllegalArgumentException("No module source path found from " + invocation.workingDirectory()));
        var projectNames = context.catalog()
                .projects()
                .stream()
                .map(Project::selector)
                .toList();
        if (!sources.moduleNames().containsAll(projectNames)) {
            var complete = ModuleSourcePath.discover(context.catalog()
                    .anchor()
                    .root(),
                    parseDescriptors)
                    .orElseThrow();
            sources = new ModuleSourcePath(complete.entries(), complete.modules(), sources.enclosingModule());
        }
        var roots = new ArrayList<>(invocation.rootModules());
        var arguments = new ArrayList<>(invocation.resolutionArguments());
        boolean explicitRoots = arguments.contains("-m");
        var selected = context.selectedProjects()
                              .stream()
                              .map(Project::selector)
                              .toList();
        if (!invocation.requestedProjects().isEmpty() && explicitRoots) {
            for (int index = 0; index < arguments.size(); index++) {
                if (arguments.get(index).equals("-m") && !selected.contains(arguments.get(index + 1))) {
                    throw new IllegalArgumentException("Module " + arguments.get(index + 1) + " is not in the selected project(s)");
                }
            }
        }
        for (String sourcePath : sources.arguments()) {
            arguments.add("--module-source-path");
            arguments.add(sourcePath);
        }
        boolean sourceInstall = command instanceof Install(var request) && request.target().isEmpty();
        if (!explicitRoots) {
            boolean inferLaunchRoot = invocation.requestedProjects().isEmpty()
                    && selected.size() > 1
                    && (sourceInstall || command instanceof Run);
            if (!inferLaunchRoot) {
                for (String root : selected) {
                    roots.add(root);
                    arguments.add("-m");
                    arguments.add(root);
                }
            }
        }
        if (sourceInstall && roots.size() == 1 && !sources.modules().containsKey(roots.getFirst())) {
            throw new IllegalArgumentException("install requires a source module: " + roots.getFirst());
        }
        if (command instanceof Require(var request)) {
            for (String root : roots) {
                if (!sources.modules().containsKey(root)) {
                    throw new IllegalArgumentException("require needs a source module: " + root);
                }
            }
            if (!request.updatesVersions() && roots.size() != 1) {
                throw new IllegalArgumentException("require needs exactly one selected source module");
            }
        }
        if (bindsServices(command)) {
            var providers = ServiceProviders.unrequired(sources, launchRoots(roots, arguments, sources));
            if (!providers.isEmpty()) {
                arguments.add("--add-modules");
                arguments.add(String.join(",", providers));
            }
        }
        return scoped(invocation, context, Optional.of(sources), roots, arguments);
    }

    /**
     * Commands that run modules, where providers must be bound like {@code java -m} does. Assemble
     * binds per assembled module instead, because it resolves each root separately.
     */
    private static boolean bindsServices(Command command) {
        return command instanceof Run
                || command instanceof Install(var request) && request.target().isEmpty()
                || command.equals(new Builtin(BuiltinCommand.TEST))
                || command.equals(new Builtin(BuiltinCommand.BENCH));
    }

    /** The roots jig resolves: selected roots, explicit {@code -m} roots, or every source module when jig infers one. */
    private static List<String> launchRoots(List<String> roots, List<String> arguments, ModuleSourcePath sources) {
        if (!roots.isEmpty()) {
            return roots;
        }
        var explicit = new ArrayList<String>();
        for (int index = 0; index < arguments.size() - 1; index++) {
            if (arguments.get(index).equals("-m") || arguments.get(index).equals("--module")) {
                String root = arguments.get(index + 1);
                int slash = root.indexOf('/');
                explicit.add(slash < 0 ? root : root.substring(0, slash));
            }
        }
        return explicit.isEmpty() ? sources.moduleNames() : explicit;
    }

    private static JaInvocation scoped(JaInvocation invocation, ProjectContext context, Optional<ModuleSourcePath> sources,
            List<String> roots, List<String> arguments) {
        return new JaInvocation(
                invocation.workingDirectory(),
                invocation.verbose(),
                invocation.command(),
                sources,
                roots,
                arguments,
                invocation.toolArguments(),
                invocation.requestedProjects(),
                Optional.of(context));
    }
}
