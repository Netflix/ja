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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/** A subject whose declarations, API, or resolved types should be described in the selected context. */
public record DescribeRequest(Subject subject, String target, Optional<String> sourceScope, InsightFormat format) {
    public enum Subject {
        MODULE("module", "Describe a Java module", List.of("--kind", "module")),
        TYPE("type", "Describe a Java type and its API", List.of("--kind", "type", "--kind", "method", "--kind", "field")),
        MEMBER("member", "Show methods, constructors, and fields with Javadoc", List.of("--kind", "method", "--kind", "field", "--visibility", "all")),
        FILE("file", "Outline declarations and source ranges in a source or class file", List.of("--kind", "type", "--kind", "method", "--kind", "field")),
        TYPES("types", "List resolved types for a Java type or source file", List.of("--referenced-types")),
        ORIGIN("origin", "Show where a Java symbol is resolved", List.of());

        private final String command;
        private final String description;
        private final List<String> kinds;

        Subject(String command, String description, List<String> kinds) {
            this.command = command;
            this.description = description;
            this.kinds = kinds;
        }

        String command() {
            return command;
        }

        String description() {
            return description;
        }

        List<String> completionArguments() {
            return this == TYPE || this == TYPES ? List.of("--kind", "type") : kinds;
        }

        boolean supportsSource() {
            return this != TYPES && this != ORIGIN;
        }

        String defaultSourceScope() {
            return switch (this) {
                case MODULE -> "definition";
                case MEMBER -> "doc";
                case TYPE, FILE -> "signature";
                case TYPES, ORIGIN -> throw new IllegalStateException(command + " does not support --context");
            };
        }

        boolean completesTarget(List<String> arguments) {
            var remaining = new ArrayList<String>();
            for (int index = 0; index < arguments.size(); index++) {
                var argument = arguments.get(index);
                if (argument.equals("--format")) {
                    if (++index >= arguments.size()) return false;
                } else if (!argument.startsWith("--format=")) {
                    remaining.add(argument);
                }
            }
            return remaining.isEmpty() || supportsSource() && SourceOption.completesTarget(remaining);
        }

        static Subject parse(String value) {
            return Arrays.stream(values()).filter(subject -> subject.command.equals(value)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown describe subject: " + value));
        }
    }

    public DescribeRequest(Subject subject, String target) {
        this(subject, target, Optional.empty());
    }

    public DescribeRequest(Subject subject, String target, Optional<String> sourceScope) {
        this(subject, target, sourceScope, InsightFormat.TEXT);
    }

    public DescribeRequest {
        if (target.isBlank() || target.startsWith("-")) {
            throw new IllegalArgumentException("describe requires a nonempty subject");
        }
        if (sourceScope.isPresent()) {
            if (!subject.supportsSource()) {
                throw new IllegalArgumentException("describe " + subject.command + " does not support --context");
            }
            SourceOption.validate(sourceScope.orElseThrow());
        }
    }

    static DescribeRequest parse(List<String> arguments) {
        if (arguments.isEmpty()) {
            throw usage();
        }
        var subject = Subject.parse(arguments.getFirst());
        String target = null;
        String sourceScope = null;
        var format = InsightFormat.TEXT;
        for (int index = 1; index < arguments.size(); index++) {
            String argument = arguments.get(index);
            var source = SourceOption.parse(arguments, index, sourceScope);
            if (source != null) {
                sourceScope = source.scope();
                index = source.lastIndex();
            } else if (argument.equals("--format")) {
                if (++index >= arguments.size()) throw usage();
                format = InsightFormat.parse(arguments.get(index));
            } else if (argument.startsWith("--format=")) {
                format = InsightFormat.parse(argument.substring("--format=".length()));
            } else if (argument.startsWith("-") || target != null) {
                throw usage();
            } else {
                target = argument;
            }
        }
        if (target == null) {
            throw usage();
        }
        return new DescribeRequest(subject, target, Optional.ofNullable(sourceScope), format);
    }

    boolean fileOutline() {
        return subject == Subject.FILE && sourceScope.orElse("signature").equals("signature");
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Usage: ja describe <module|type|member|file|types|origin> [--context[=<scope>]] [--format <text|json>] <subject>");
    }

    List<String> arguments(Path workingDirectory) {
        String resolvedTarget = subject == Subject.FILE || subject == Subject.TYPES && isFile(target)
                ? workingDirectory.resolve(target).normalize().toString()
                : target;
        if (subject == Subject.TYPES) {
            return List.of("--referenced-types", resolvedTarget);
        }
        if (subject == Subject.ORIGIN) {
            return List.of("-l", "--source", "none", "--show-origin", "--visibility", "all", resolvedTarget);
        }
        var arguments = new ArrayList<>(subject.kinds);
        arguments.addAll(List.of("--source", sourceScope.orElseGet(subject::defaultSourceScope)));
        arguments.add(resolvedTarget);
        return List.copyOf(arguments);
    }

    private static boolean isFile(String target) {
        return target.endsWith(".java") || target.endsWith(".class");
    }
}
