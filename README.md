# ja

[![Maven Central](https://img.shields.io/maven-central/v/com.netflix/com.netflix.tools.ja)](https://central.sonatype.com/artifact/com.netflix/com.netflix.tools.ja)
![JDK 25+](https://img.shields.io/badge/JDK-25%2B-blue)

Java developers have long been exceptionally well served by IDEs. Formatting source, navigating declarations and usages, reading API documentation, and exploring dependency sources and references are all part of the experience. In the terminal, those same tasks often mean searching dependency caches, locating source archives, and assembling tool arguments by hand. Coding agents encounter these gaps constantly.

`ja` is a terminal development environment for Java, bringing those capabilities to the command line through small, composable tools. The goal is to make common Java development tasks as accessible to terminal users and coding agents as they are to someone working in an IDE.

It works with module, Maven, and Gradle projects. The working directory selects the build and provides a useful focus; Java insight commands search across the applicable project contexts and can be restricted with `-p`. Insight searches inspect project code and dependencies by default. Use `--project-only` to limit matches to the selected project contexts, or `--all` to also search JDK code. These options restrict search results, not the dependencies or JDK available for resolution. When selected project contexts use distinct system images, system results use module-qualified stack-trace form to preserve their versions. Global insight searches preserve available partial results, report failed project contexts on standard error, and exit nonzero if any context encounters a query or search error. A target absent from one context does not fail a search that succeeds in another; an all-absent declaration search is a successful empty result. Each tool gets the sources, dependencies, and Java options it needs automatically. That includes standard JDK tools such as `javac`, `jdeps`, `jlink`, and `jshell`.

For module projects, the environment also supports building, testing, and distributing applications directly from `module-info.java`. A simple program can grow into one module with dependencies, then multiple modules, without introducing a separate build configuration.

> [!IMPORTANT]
> This project and its bundled tools are currently in preview. We are collecting feedback for all of the tools together in [Discussions](https://github.com/Netflix/ja/discussions).

## Installation

> [!NOTE]
> Netflix engineers should use the internally bundled toolchain rather than installing `ja` or its tools separately.

Make a JDK 25 or later available through `JAVA_HOME`, `PATH`, or an environment manager such as [jenv](https://www.jenv.be/). The installer supports two first-class installation styles.

### Development JDK

The default installation links `ja` and its tools into a development JDK. Selecting that JDK selects the complete toolchain together, which works naturally with environment managers, IDE JDK discovery, `JAVA_HOME`, and `PATH`.

On macOS and Linux:

```sh
curl -fsSL https://raw.githubusercontent.com/Netflix/ja/main/install.sh | bash
```

On Windows PowerShell:

```powershell
irm https://raw.githubusercontent.com/Netflix/ja/main/install.ps1 | iex
```

On macOS the JDK is installed under `~/Library/Java/JavaVirtualMachines`. On Linux and Windows it is installed under `~/.jdks`. The source JDK is not modified.

### Standalone distribution

Use the standalone installation when you want to add only the `ja` command and continue using an existing JDK unchanged:

```sh
curl -fsSL https://raw.githubusercontent.com/Netflix/ja/main/install.sh |
  bash -s -- --standalone
```

```powershell
& ([scriptblock]::Create((irm https://raw.githubusercontent.com/Netflix/ja/main/install.ps1))) `
  -Installation Standalone
```

The installer selects the correct platform archive, installs it alongside applications managed by `ja install`, and activates `ja` through the same user command directory. The launcher uses `JAVA_HOME` when set, then falls back to `java` on `PATH`. The archive contains the development tools, but not a JDK. Use a plain JDK: the launcher rejects system modules whose names overlap the bundled application modules, rather than silently using the JDK's copies. When the selected runtime does not contain `java.se`, `ja` keeps development commands available subject to the modules in that runtime and reports module development commands as unavailable.

Neither installation modifies shell configuration. The installer prints the activation and completion commands to add to your shell profile. See the [installation guide](https://github.com/Netflix/ja/wiki/Installation) for default locations, custom locations, version pinning, shell setup, and environment-manager guidance.

Take `ja` for a spin by installing an application:

```console
$ ja install com.github.ricksbrown.cowsay@1.1.0
$ cowsay 'Holy cow, Java modules!'
 _________________________
< Holy cow, Java modules! >
 -------------------------
        \   ^__^
         \  (oo)\_______
            (__)\       )\/\
                ||----w |
                ||     ||
```

## Explore Java code

Outline a local source file before choosing what to read:

```sh
ja describe file src/main/java/example/Store.java
```

The default outline keeps annotations and signatures, adding copyable Java names and inclusive declaration ranges. A shared header such as `src/main/java/example/Store.java (16 lines)` gives the file and its total length once. An entry such as `9-11: method example.Store.save` identifies a three-line implementation: use a file-read tool with `offset=9`, `limit=3`, or run `ja describe member example.Store.save --context`.

For dependencies, `ja describe member <type> --context=signature` outlines the available members without bodies or Javadoc. If you already know the member, ask for it directly. Attached source inside JARs is available through the same member commands, without locating or extracting archives.

`ja describe` separates the symbol you select from how much source you read. A member's default view is its signature and Javadoc. Add `--context` to read that declaration's implementation, keeping the same member selected when more context is needed:

```sh
ja describe member example.Store.save
ja describe member example.Store.save --context
ja describe member example.Store.save --context=type
ja describe member example.Store.save --context=unit
```

Use `ja describe member <type>` to list constructors, methods, and fields, including private members, and `<type>.new` to select constructors. When source is available, member descriptions include copyable selectors with their full declaring type, including nested owners, alongside the original source locations. Overloads share a selector and retain their individual source signatures. A named subject that cannot be found reports an error; a real type with no matching members can have an empty list.

This works for project code and attached dependency sources. Bare `--context` (`-c`) selects `definition`, including the selected declaration's Javadoc and implementation. `type` expands to the outermost enclosing type; `unit` includes imports and sibling top-level types. Explicit scopes accept either `--context=scope` or `--context scope`.

`--context` is available on `describe module`, `type`, `member`, and `file`, with the same scopes as `jist`: `none`, `body`, `signature`, `doc`, `definition`, `symbol`, `type`, and `unit`. Without the option, defaults remain `definition` for modules, `doc` for members, and `signature` for types and files.

Add `--context` directly to a `find` query to read its matches without a separate description:

```sh
ja find impl example.Store.save --context
ja find declarations -e '^save$' --kind method --context
ja find callers example.Store.save --context
ja find usages example.Marker --kind method --context=signature
```

For usages, `--kind` filters the containing declaration, not the referenced type or member; repeat it to include multiple kinds. Annotation occurrences are ordinary type usages, as are references in signatures, parameters, and bodies. `--context=signature` shows the containing declaration's header; `--context=doc` adds its Javadoc.

Declaration and hierarchy searches expand each matching declaration; reference and call searches expand the declaration containing each reference or call. Use `--context=type` or `--context=unit` for more context. Without `--context`, search output is unchanged. Each command's help lists its supported scopes.

Use `ja find declarations <name>` to discover declarations by a literal simple-name fragment. Add `-i` for case-insensitive matching, or use `ja find declarations -e '<expression>' [<owner-or-namespace>]` for a Java regular expression. Expressions match anywhere unless anchored, and repeatable `-e` options form a union. Use `ja describe types <type-or-file>` for referenced type identities and `ja describe origin <symbol>` to locate resolved source or artifacts. Results include compact stacktrace-style origins by default: resolved module names and versions, or containing archives for class-path code. `describe origin` expands these to full resolution locations. Run `ja skill ja` for the complete navigation guide.

Add `--format json` to any `describe` subject or `find` question for compact structured output:

```sh
ja describe file src/main/java/example/Store.java --format json
ja describe member example.Store.save --context --format json
ja find impl example.Store.save --context --format json
ja find callers example.Store.save --format json
```

JSON groups matches by compilation unit and resolution origin, keeping distinct definitions separate while removing duplicates across project contexts. Identical source and class locations are emitted once. Declaration matches include `symbol`, `kind`, and available source `range` coordinates; call matches include `caller`, `callee`, and available `line` coordinates. Consecutive source lines become a single `text` block with its starting `line`. Expanded declaration and hierarchy results also include a group-level `declarations` array with each selected declaration's `symbol`, `kind`, and available `[startLine, endLine]` range. This preserves nested owners and overloads separately from the compilation `unit`; type or unit expansion can return shared source once without losing the selected identities. Source locations and file line counts are included when available. The version 1 envelopes use `ja.describe` or `ja.find` and end with `exitCode` and `diagnostics`, retaining partial results if a context fails. Diagnostics remain available on standard error too. Text remains the default; format does not change the selected declarations or requested context.

## Quick start

Initialize the current directory as a module, declare its main class, and add a dependency by Java module name:

```sh
ja init --main-class com.example.hello.Main com.example.hello
ja require org.apache.commons.text@1.13.1
```

These commands create `module-info.java` in the current directory without moving existing source. `ja` records the dependency version alongside the standard `requires` directive:

```java
/**
 * @mainClass com.example.hello.Main
 */
module com.example.hello {
    requires org.apache.commons.text; // @1.13.1
}
```

Create `com/example/hello/Main.java` and use the dependency normally:

```java
package com.example.hello;

import java.util.Map;

import org.apache.commons.text.StringSubstitutor;

public final class Main {
    public static void main(String[] arguments) {
        var values = Map.of("name", "modules");
        System.out.println(StringSubstitutor.replace("Hello, ${name}!", values));
    }
}
```

Run your shiny new modular application:

```sh
ja run
```

```text
Hello, modules!
```

The working directory determines which modules are in scope. `ja` supplies each command or tool with the standard Java arguments it accepts for those modules:

```sh
ja tool jdeps
```

When moving to source control move to a module source path layout, `src/com.example.hello`. With that layout, `ja init` creates new modules alongside it under `src`.

While `com.example.hello` is fine for this example, for a module you intend to publish, choose a globally meaningful reverse-domain name following [Sonatype's namespace conventions](https://central.sonatype.org/register/namespace/), using a domain you own or a namespace you can verify, such as `io.github.owner.application`.

## Benchmarks

For modules requiring `org.openjdk.jmh.core`, `ja bench` discovers and runs JMH benchmarks. Run all benchmarks or select literal class/method names; shell completion offers discovered classes and methods. Fully qualified names and unambiguous short class names such as `ExampleBenchmark` or `ExampleBenchmark.answer` are accepted. Unknown or ambiguous selectors fail before benchmarks run.

```sh
ja bench
ja bench com.example.ExampleBenchmark.answer
ja bench --check ExampleBenchmark
```

Normal runs respect benchmark annotations and JMH defaults. `--check` checks benchmark execution, not performance: one fork, no warmup, and one 100 ms measurement iteration per benchmark configuration. Successful checks report the benchmark configurations that ran without timing scores. Failed checks retain diagnostics. Setup and execution failures produce a nonzero exit status.

Use `ja tool jmh` for detailed measurement settings, regex selection, profilers, and other JMH options.

## Bundled Tools

Several bundled tools underpin the command implementation:

- [jig](https://github.com/Netflix/jig) performs module version resolution, compilation and assembly, outputting standard module system arguments for use with other tools. It is also the bridge to and from Maven repositories providing a standalone module proxy and publishing commands
- [jfmt](https://github.com/Netflix/jfmt) formats source using the Code Conventions for the Java Programming Language, adapted for the modern Java language. Avoids the very common whitespace, indentation, import ordering and qualified class references introduced in agent written code
- [jist](https://github.com/Netflix/jist) provides source aware symbol search, providing a grep style interface for understanding class files and their associated sources. Gives coding agents access to symbols and sources without indexing, LSPs or MCPs while interoperating with other build tools via an argument file contract
- [jdocserver](https://github.com/Netflix/jdocserver) serves locally browsable API documentation

Tool metadata can declare ordered alternatives in its `options` property. For example, `module-source-path|source-path` selects the first option with a resolved value for the selected project context. Comma-separated options remain independent: `module-source-path,source-path` supplies both when available. The built-in `javac` and `javadoc` definitions use alternatives because those commands cannot accept both source paths together. Selection applies only to automatically supplied arguments.

## Agent Skills

`ja skill` lists tools in the current installation that publish an [Agent Skill](https://agentskills.io/). `ja skill <tool>` prints the version-matched `SKILL.md` supplied by that tool:

```sh
ja skill
ja skill ja
```

## Documentation

The [wiki](https://github.com/Netflix/ja/wiki) covers:

- [Installation](https://github.com/Netflix/ja/wiki/Installation)
- [Module layout](https://github.com/Netflix/ja/wiki/Module-Layout)
- [Dependencies](https://github.com/Netflix/ja/wiki/Dependencies)
- [Development](https://github.com/Netflix/ja/wiki/Development)
- [Runtime access](https://github.com/Netflix/ja/wiki/Runtime-Access)
- [Packaging and distribution](https://github.com/Netflix/ja/wiki/Packaging-and-Distribution)
- [Tools](https://github.com/Netflix/ja/wiki/Tools)
- [Continuous Integration](https://github.com/Netflix/ja/wiki/Continuous-Integration)

## Acknowledgements

`ja` builds on work by:

- The [OpenJDK](https://openjdk.org/) project
- The [Maven](https://maven.apache.org/) project and Aether contributors
- [Sonatype](https://central.sonatype.org/), which operates Maven Central and established its [namespace conventions](https://www.sonatype.com/blog/why-namespacing-matters-in-public-open-source-repositories)
- The [JUnit team](https://junit.org/) — [support the development of JUnit](https://github.com/sponsors/junit-team)
- The [google-java-format](https://github.com/google/google-java-format) project
