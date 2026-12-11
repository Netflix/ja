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

import java.util.ArrayList;
import java.util.List;

import com.netflix.tools.cli.CommandLine.ToolOption;
import com.netflix.tools.cli.CommandLine.ToolOption.Group;

final class JaOptions {
    private JaOptions() {}

    static ToolOption help() {
        return ToolOption.flag("--help", "Print help", "-h");
    }

    static ToolOption verbose() {
        return ToolOption.flag("--verbose", "Enable verbose output");
    }

    static ToolOption project() {
        return ToolOption.option("--project", "SELECTOR[/CONTEXT]", "Select a project and optional scope or source set/classpath", "-p");
    }

    static ToolOption recompile() {
        return ToolOption.flag("--recompile", "Compile without reusing prior output");
    }

    static ToolOption browse() {
        return ToolOption.flag("--browse", "Browse API documentation");
    }

    static ToolOption describeSource(DescribeRequest.Subject subject) {
        return sourceOption(SourceOption.SCOPES,
                "Read the selected declaration (definition); type or unit expands context; default without --context: "
                        + (subject == DescribeRequest.Subject.FILE ? "signature outline with declaration ranges and file length"
                                : subject.defaultSourceScope())
                        + ". Other scopes: none, body, signature, doc, symbol");
    }

    static ToolOption insightFormat() {
        return ToolOption.builder("--format").argument("FORMAT").choices("text", "json")
                .description("Output format: text (default) or compact JSON").build();
    }

    static ToolOption findSource(FindRequest.Question question) {
        String selection = switch (question) {
            case USAGES -> "the declaration containing each reference";
            case CALLERS, CALLEES -> "the declaration containing each call";
            default -> "each matching declaration";
        };
        return sourceOption(question.sourceScopes(), "Read " + selection
                + " (definition); type or unit expands context. Scopes: " + String.join(", ", question.sourceScopes()));
    }

    private static ToolOption sourceOption(List<String> scopes, String description) {
        return ToolOption.builder("--context")
                .alias("-c")
                .hiddenAlias("--source")
                .hiddenAlias("-s")
                .optionalArgument("SCOPE")
                .choices(scopes.toArray(String[]::new))
                .description(description)
                .build();
    }

    static Group initOptions() {
        return group(
                ToolOption.option("--release", "RELEASE", "Compile for the specified Java release"),
                ToolOption.option("--main-class", "CLASS", "Set the main class"),
                ToolOption.flag("--enable-preview", "Enable preview language features"),
                enableNativeAccess(),
                enableFinalFieldMutation(),
                addOpens(),
                addExports());
    }

    static Group requireOptions() {
        return group(
                ToolOption.flag("--static", "Add a static requirement"),
                ToolOption.flag("--transitive", "Add a transitive requirement"),
                ToolOption.builder("--update")
                        .alias("-u")
                        .optionalArgument("POLICY")
                        .choices("patch", "minor", "major")
                        .description("Update dependencies")
                        .build(),
                enableNativeAccess(),
                enableFinalFieldMutation(),
                addOpens(),
                addExports());
    }

    static Group findOptions(FindRequest.Question question) {
        var options = new ArrayList<>(List.of(
                ToolOption.flag("--project-only", "Search only project code; the default also searches dependencies"),
                ToolOption.flag("--all", "Also search JDK code")));
        if (question == FindRequest.Question.DECLARATIONS) {
            options.add(ToolOption.option("--regexp", "EXPRESSION", "Search declaration simple names by Java regular expression; repeatable", "-e"));
            options.add(ToolOption.flag("--ignore-case", "Ignore case when matching declaration names", "-i"));
        }
        if (question.acceptsKinds()) {
            options.add(ToolOption.builder("--kind")
                    .argument("KIND")
                    .choices(FindRequest.DECLARATION_KINDS.toArray(String[]::new))
                    .description(question == FindRequest.Question.USAGES
                            ? "Include references within declarations of this kind; repeatable"
                            : "Include module, package, type, class, interface, enum, record, annotation, method, or field declarations; repeatable")
                    .build());
        }
        return group(options.toArray(ToolOption[]::new));
    }

    static Group testOptions() {
        return group(
                ToolOption.flag("--all", "Run all discovered tests, including successful executions"),
                ToolOption.builder("--tag")
                        .alias("-t")
                        .argument("TAG")
                        .description("Run tests with TAG without using cached results")
                        .build());
    }

    static ToolOption benchmarkCheck() {
        return ToolOption.flag("--check", "Check benchmark execution, not performance (one fork, no warmup, one 100 ms iteration)");
    }

    static Group installOptions() {
        return group(ToolOption.option("--name", "NAME", "Set the installed command name"), ToolOption.flag("--force", "Replace an existing command"), ToolOption.flag("--include-static", "Include static requirements"),
                ToolOption.option("--output", "PATH", "Write the runtime image to PATH"));
    }

    static Group assembleOptions() {
        return group(ToolOption.option("--module-version", "VERSION", "Set the module version"),
                ToolOption.flag("--jmod", "Also assemble JMOD artifacts"), ToolOption.option("--target-platform", "TARGET", "Set the application and JMOD target platform"));
    }

    static Group mavenInstallOptions() {
        return group(ToolOption.option("--module-version", "VERSION", "Set the module version"),
                ToolOption.flag("--jmod", "Also install JMOD artifacts"), ToolOption.option("--target-platform", "TARGET", "Set the application and JMOD target platform"));
    }

    static Group mavenDeployOptions() {
        return group(
                ToolOption.option("--module-version", "VERSION", "Set the module version"),
                ToolOption.flag("--jmod", "Also deploy JMOD artifacts"),
                ToolOption.option("--target-platform", "TARGET", "Set the application and JMOD target platform"),
                ToolOption.option("--repository", "ID=URI|PATH", "Select the deployment repository"),
                ToolOption.flag("--sign", "Sign deployed artifacts"));
    }

    static Group mavenCentralOptions() {
        return group(
                ToolOption.option("--module-version", "VERSION", "Set the module version"),
                ToolOption.flag("--jmod", "Also deploy JMOD artifacts"),
                ToolOption.option("--target-platform", "TARGET", "Set the application and JMOD target platform"),
                ToolOption.option("--name", "NAME", "Set the Central deployment name"),
                ToolOption.flag("--manual", "Wait for manual approval after validation"));
    }

    static Group mainModule() {
        return group(ToolOption.option("--module", "MODULE[/MAIN-CLASS]", "Select the module", "-m"));
    }

    private static ToolOption enableNativeAccess() {
        return ToolOption.option("--enable-native-access", "MODULE[,MODULE...]", "Allow restricted native access");
    }

    private static ToolOption enableFinalFieldMutation() {
        return ToolOption.option("--enable-final-field-mutation", "MODULE[,MODULE...]", "Allow final field mutation");
    }

    private static ToolOption addOpens() {
        return ToolOption.option("--add-opens", "MODULE/PACKAGE=TARGET", "Open a package to another module");
    }

    private static ToolOption addExports() {
        return ToolOption.option("--add-exports", "MODULE/PACKAGE=TARGET", "Export a package to another module");
    }

    private static Group group(ToolOption... options) {
        List<ToolOption> declared = List.of(options);
        return () -> declared;
    }
}
