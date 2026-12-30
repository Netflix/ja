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
import java.io.InputStream;
import java.io.PrintStream;

/** Exports IntelliJ IDEA projects. */
final class IdeaCommand {
    private final ToolRuntime tools;

    IdeaCommand(ToolRuntime tools) {
        this.tools = tools;
    }

    int run(JaInvocation commandLine, ModuleSourcePath moduleSourcePath, InputStream in, PrintStream out,
            PrintStream err) throws IOException {
        if (commandLine.toolArguments().isEmpty()) {
            throw new IllegalArgumentException("idea requires an operation: export");
        }
        return switch (commandLine.toolArguments().getFirst()) {
            case "export" -> new IdeaExporter(tools).run(commandLine, moduleSourcePath, in, out, err);
            default -> throw new IllegalArgumentException("Unknown idea operation: " + commandLine.toolArguments().getFirst());
        };
    }
}
