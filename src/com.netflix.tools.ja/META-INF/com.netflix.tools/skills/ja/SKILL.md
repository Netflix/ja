---
name: ja
description: Explore Java projects and dependency APIs with build-aware declaration search, relationships, and scoped source reads. Also supports JDK tools and module development.
---

# ja

`ja` discovers Java module, Gradle, and Maven projects and supplies their sources, dependencies, and Java options automatically. Run `ja <command> --help` for syntax and options.

## Context

The working directory selects the build and focus; `-C <directory>` changes it. `ja projects` shows the discovered projects, source sets or scopes, and current selection. At the build root, insight searches all discovered Java contexts; inside a project it narrows to that project. Use `-p <selector>` from the output to select an explicit context, such as `:app/test` for Gradle or `example:app/test` for Maven. Do not construct class paths by hand for discovered projects.

## Explore code

| Question | Command |
| --- | --- |
| Find a declaration by name fragment | `ja find declarations <name>` |
| See a type's API | `ja describe type <type>` |
| See a method or field's Javadoc and signature | `ja describe member <member>` |
| List declarations in a file | `ja describe file <path>` |
| Resolve types referenced in code | `ja describe types <type-or-file>` |
| Find references | `ja find usages <type-or-member>` |
| Find incoming or outgoing calls | `ja find callers <type-or-method>` / `ja find callees <type-or-method>` |
| Find implementations or parent types | `ja find impl <type-or-method>` / `ja find supertypes <type>` |
| Locate resolved source or artifacts | `ja describe origin <symbol>` |
| Find API documentation | `ja doc <symbol>` |

`find declarations` accepts literal name fragments, `-i` for case-insensitive matching, `-e <expression>` for regular expressions, and `--kind` to restrict declaration kinds. Use the returned Java names in follow-up queries, without module prefixes or parenthesized locations. Qualify a name when ambiguous.

Add `--format json` to `find` for compact structured results, including grouped source context and explicit caller/callee relationships. It preserves the same search and context selection; check `exitCode` and `diagnostics` before treating results as complete.

`find` searches project sources by default. `--external` adds dependencies; `--all` also adds JDK code. These widen the search, not name resolution: named dependency and JDK symbols are already available to `describe` and `doc`.

## Read only what you need

Select a declaration, then expand its source without changing the selection:

```sh
ja describe member example.Store.save                 # Javadoc and signature
ja describe member example.Store.save --context        # Complete declaration and implementation
ja describe member example.Store.save --context=type   # Enclosing type
ja describe member example.Store.save --context=unit   # Entire compilation unit
```

This works for project code and attached dependency or JDK sources, including sources inside archives. `--context` (`-c`) also works with `describe type`, `file`, and `module`. Add it directly to `find` to read matching declarations or the declarations containing references and calls, for example `ja find impl example.Store.save --context`. Use `type` or `unit` to expand further; each command's help lists its supported scopes. Request the smallest declaration that answers the question before expanding.

Locations include declaration line ranges and the file's total line count. For directory sources, read the reported file and range directly when useful. For attached sources, use `describe --context` on the selected type or member. Text search and file reads complement semantic queries for comments, strings, non-Java files, and arbitrary line ranges. Reuse query results rather than repeating the same search.

## Other workflows

`ja tool` lists packaged tools; `ja tool <name> <arguments>` runs one with compatible project options. `ja skill <tool>` prints a tool's skill.

For projects managed directly through `module-info.java`, `ja` provides `init`, `require`, `generate`, `compile`, `run`, `test`, `bench`, `list`, `assemble`, `install`, and `maven` commands when supported by the installation. For Gradle or Maven projects, follow the project's existing build, test, and formatting conventions rather than replacing them with `ja` workflows.
