---
name: ja
description: Understand Java APIs and implementations, find related code, and assess changes using the project's resolved sources and dependencies. Works with module, Gradle, and Maven projects.
---

# ja

`ja` resolves sources, dependencies, and Java options from your working directory. Its queries read project, dependency, and JDK source. Use `ja <command> --help` for syntax.

## Choose the project context

`ja projects` lists projects and source sets. The working directory selects the project; the build root selects all contexts. Dependency versions can differ by context. Use `-C <directory>` or put `-p <selector>` before the command: `ja -p :app/test describe member example.Store.save`.

## Read a known declaration directly

Know the Java name? Describe it without first indexing its file or listing its owner's members:

```sh
ja describe type example.Store
ja describe member example.Store.save
```

`describe type` shows annotations and API, including for annotation types. `describe member` shows a method or field's Javadoc and signature. These often answer questions about annotations, defaults, and API contracts.

When the implementation is needed, request that declaration's body directly:

```sh
ja describe member example.Store.save --context
```

`--context` (`-c`) reads the selected declaration, not the whole file. Follow helpers when they determine behavior the question still leaves unanswered; a reference alone is not a reason to read another implementation.

## Index a source file when its contents are unknown

**Do not read whole Java files to discover declarations or inspect individual members.** If you have a file path rather than a known declaration, request its outline:

```sh
ja describe file src/main/java/example/Store.java
```

The outline gives annotations, signatures, Java names, inclusive declaration ranges, and file length. For example:

```text
src/main/java/example/Store.java (16 lines)
9-11: method example.Store.save
9:     public String save(String key, String value) {
```

Read the selected implementation with either:

- Your file-read tool on `src/main/java/example/Store.java` with `offset=9`, `limit=3`.
- `ja describe member example.Store.save --context`.

Use the declaration's range, not the file's total line count. Read a whole file when the task needs it as a whole or all its contents are relevant, not for discovery or verification.

## Read dependency source without locating or extracting files

Use the Java name just as for project source:

```sh
ja describe member org.apache.commons.lang3.StringUtils.isBlank
ja describe member org.apache.commons.lang3.StringUtils.isBlank --context
```

The first reads Javadoc and signature; the second reads the implementation. Results already identify the resolved artifact/version and source location:

```text
method org.apache.commons.lang3.StringUtils.isBlank
org.apache.commons.lang3.StringUtils(commons-lang3-3.17.0.jar!/StringUtils.java:3623):     public static boolean isBlank(final CharSequence cs) {
```

`jar!/StringUtils.java:3623` identifies attached source, not a filesystem path. Read it through the Java selector, without archive extraction. JDK source works identically. `ja describe origin <symbol>` investigates resolution; ordinary results already supply the artifact identity.

Know a declaration name or fragment, but not its owner? Search within a type or namespace, including nested types:

```sh
ja find declarations -e 'load|save' example.storage
```

Reuse a returned Java name with `describe type` or `describe member`. This discovers relevant declarations without listing every member of a large class. For an actual member inventory, use `ja describe member <type> --context=signature`; it includes private members.

Selectors omit parameter lists; overloads share a selector. Include nested owners; use `<type>.new` for constructors. `--context=type` expands to the outermost enclosing type and `--context=unit` to the file.

## Find related code

`ja find declarations <fragment>` searches simple declaration names, not fully qualified selectors. `-i` ignores case; `-e '<expression>' [<owner-or-namespace>]` accepts regular expressions. Repeat `-e` to combine searches; expressions match anywhere unless anchored.

Use `ja find callers <type-or-method>` or `ja find callees <type-or-method>` to trace calls, `ja find usages <type-or-member>` for references, `ja find impl <type-or-method>` for implementations, and `ja find supertypes <type>` for parents.

Add `--context` to read matching declarations or, for references and calls, the declarations containing those sites. For example, `ja find usages example.Store.entries --context` reads the declarations referring to that field. For a compact inventory, `ja find usages example.Marker --kind method --context=signature` shows the method headers containing references, including annotation occurrences; `--context=doc` adds Javadoc.

Searches cover project code and dependencies by default. `--project-only` limits matches to selected project contexts; `--all` also includes JDK code. Dependencies and JDK symbols remain available for resolution and direct description in every mode.

Every `describe` and `find` accepts `--format json`; check `exitCode` and `diagnostics`. For example, `ja describe member example.Store.save --context --format json` groups the implementation into source blocks with shared origins and declaration ranges. Text remains the default.

Text search complements these queries for literals, configuration, and filenames. `ja describe types <type-or-file>` lists referenced types.

## Other tools

`ja tool` lists tools; `ja tool <name> <arguments>` runs one with project options. `ja skill <tool>` prints its guidance. `ja --help` lists module development commands. Follow existing Gradle/Maven build, test, and formatting conventions.
