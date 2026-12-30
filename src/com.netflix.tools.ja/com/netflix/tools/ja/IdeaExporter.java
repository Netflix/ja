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
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleDescriptor.Requires;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;

/**
 * Exports source modules as an IntelliJ IDEA project.
 *
 * <p>Each source module becomes an IntelliJ module whose content and source root is the module
 * source directory. Resolved binary modules become module libraries that point into the jig module
 * cache. The export writes only into {@code .idea}, so it does not change how ja discovers the
 * project.
 */
final class IdeaExporter {
    private static final Set<String> OPTIONS = Set.of("module-path", "upgrade-module-path", "module-source-path",
            "release", "enable-preview");
    private static final String TEST_ENGINE_API = "org.junit.jupiter.api";

    private final ToolRuntime tools;

    IdeaExporter(ToolRuntime tools) {
        this.tools = tools;
    }

    int run(JaInvocation commandLine, ModuleSourcePath moduleSourcePath, InputStream in, PrintStream out,
            PrintStream err) throws IOException {
        if (commandLine.rootModules().isEmpty()) {
            throw new IllegalArgumentException("idea export requires at least one source module");
        }
        for (String module : commandLine.rootModules()) {
            if (!moduleSourcePath.modules().containsKey(module)) {
                throw new IllegalArgumentException("IntelliJ export requires a source module: " + module);
            }
        }
        var arguments = new ArrayList<>(ResolutionArguments.withRoots(commandLine.resolutionArguments(),
                commandLine.rootModules()));
        arguments.add("--verify-module-hashes");
        arguments.add("--compile-time");
        var resolved = new ModuleResolver(tools).resolve(arguments, new ResolutionOptions(OPTIONS, false), in, err);
        var project = Project.read(commandLine.workingDirectory(), resolved);
        int modules = project.write();
        out.println("Exported " + modules + " modules to " + project.ideaDirectory());
        return 0;
    }

    /** A source or binary module that the exported project can depend on. */
    private record Unit(ModuleDescriptor descriptor, Path location, boolean source) {
        String name() {
            return descriptor.name();
        }
    }

    private record Project(Path root, Map<String, Unit> units, Optional<String> release, boolean preview) {
        static Project read(Path root, List<String> arguments) throws IOException {
            var units = new LinkedHashMap<String, Unit>();
            var sources = new TreeMap<>(ToolArguments.moduleSourcePath(arguments));
            for (var source : sources.entrySet()) {
                var descriptor = ModuleInfo.descriptor(ModuleInfo.descriptorPath(source.getValue()));
                units.put(descriptor.name(), new Unit(descriptor, source.getValue().toAbsolutePath().normalize(), true));
            }
            for (var reference : ModuleFinder.of(ToolArguments.applicationModulePath(arguments).toArray(Path[]::new)).findAll()) {
                var location = reference.location().filter(uri -> uri.getScheme().equalsIgnoreCase("file")).map(Path::of);
                if (location.isPresent() && Files.isRegularFile(location.orElseThrow())) {
                    units.putIfAbsent(reference.descriptor().name(), new Unit(reference.descriptor(), location.orElseThrow(), false));
                }
            }
            return new Project(root.toAbsolutePath().normalize(), units, value(arguments, "--release"),
                    arguments.contains("--enable-preview"));
        }

        Path ideaDirectory() {
            return root.resolve(".idea");
        }

        int write() throws IOException {
            var modules = Files.createDirectories(ideaDirectory().resolve("modules"));
            var names = new ArrayList<String>();
            for (var unit : units.values()) {
                if (unit.source()) {
                    write(modules.resolve(unit.name() + ".iml"), sourceModule(unit));
                    names.add(unit.name());
                }
            }
            String rootName = rootModuleName();
            write(modules.resolve(rootName + ".iml"), rootModule());
            names.add(rootName);
            write(ideaDirectory().resolve("modules.xml"), modulesFile(names));
            write(ideaDirectory().resolve("misc.xml"), miscFile());
            return names.size() - 1;
        }

        private String sourceModule(Unit unit) {
            var compile = readable(unit);
            var runtime = new LinkedHashSet<>(serviceProviders(compile));
            runtime.removeAll(compile);
            boolean test = compile.contains(TEST_ENGINE_API);
            var entries = new StringBuilder();
            for (String name : compile) {
                if (!name.equals(unit.name())) {
                    entries.append(orderEntry(units.get(name), null));
                }
            }
            for (String name : runtime) {
                entries.append(orderEntry(units.get(name), "RUNTIME"));
            }
            return """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <module type="JAVA_MODULE" version="4">
                      <component name="NewModuleRootManager" inherit-compiler-output="true">
                        <exclude-output />
                        <content url="%1$s">
                          <sourceFolder url="%1$s" isTestSource="%2$s" />
                        </content>
                        <orderEntry type="inheritedJdk" />
                        <orderEntry type="sourceFolder" forTests="false" />
                    %3$s  </component>
                    </module>
                    """.formatted(url(unit.location()), test, entries);
        }

        private String rootModule() {
            return """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <module type="JAVA_MODULE" version="4">
                      <component name="NewModuleRootManager" inherit-compiler-output="true">
                        <exclude-output />
                        <content url="file://$MODULE_DIR$/../..">
                          <excludeFolder url="file://$MODULE_DIR$/../../out" />
                        </content>
                        <orderEntry type="inheritedJdk" />
                        <orderEntry type="sourceFolder" forTests="false" />
                      </component>
                    </module>
                    """;
        }

        private String orderEntry(Unit unit, String scope) {
            String scopeAttribute = scope == null ? "" : " scope=\"" + scope + "\"";
            if (unit.source()) {
                return "    <orderEntry type=\"module\" module-name=\"" + escape(unit.name()) + "\"" + scopeAttribute + " />\n";
            }
            var sources = sourcesJar(unit.location());
            return """
                        <orderEntry type="module-library"%s>
                          <library name="%s">
                            <CLASSES>
                              <root url="%s" />
                            </CLASSES>
                            <JAVADOC />
                            <SOURCES>%s</SOURCES>
                          </library>
                        </orderEntry>
                    """.formatted(scopeAttribute, escape(unit.name()), jarUrl(unit.location()),
                    sources.map(jar -> "\n          <root url=\"" + jarUrl(jar) + "\" />\n        ").orElse(""));
        }

        /**
         * Modules that must be observable to compile a module: everything it requires, directly or
         * through other modules, including static dependencies that jig resolved for compilation.
         */
        private Set<String> readable(Unit unit) {
            var names = new LinkedHashSet<String>();
            var pending = new ArrayDeque<String>();
            pending.add(unit.name());
            while (!pending.isEmpty()) {
                var current = units.get(pending.removeFirst());
                if (current == null || !names.add(current.name())) {
                    continue;
                }
                current.descriptor().requires().stream()
                        .map(Requires::name)
                        .forEach(pending::add);
            }
            names.remove(unit.name());
            return names;
        }

        /** Modules that provide services used by the given modules, with their dependencies. */
        private Set<String> serviceProviders(Set<String> modules) {
            var used = new LinkedHashSet<String>();
            modules.stream().map(units::get).forEach(unit -> used.addAll(unit.descriptor().uses()));
            var providers = new LinkedHashSet<String>();
            for (var unit : units.values()) {
                if (!modules.contains(unit.name()) && unit.descriptor().provides().stream()
                        .anyMatch(provides -> used.contains(provides.service()))) {
                    providers.add(unit.name());
                    providers.addAll(readable(unit));
                }
            }
            return providers;
        }

        private String modulesFile(List<String> names) {
            var entries = new StringBuilder();
            for (String name : names) {
                String path = "$PROJECT_DIR$/.idea/modules/" + escape(name) + ".iml";
                entries.append("      <module fileurl=\"file://").append(path).append("\" filepath=\"").append(path).append("\" />\n");
            }
            return """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <project version="4">
                      <component name="ProjectModuleManager">
                        <modules>
                    %s    </modules>
                      </component>
                    </project>
                    """.formatted(entries);
        }

        private String miscFile() {
            String feature = release.orElse(String.valueOf(Runtime.version().feature()));
            String level = "JDK_" + feature + (preview ? "_PREVIEW" : "");
            return """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <project version="4">
                      <component name="ProjectRootManager" version="2" languageLevel="%s" project-jdk-name="%s" project-jdk-type="JavaSDK">
                        <output url="file://$PROJECT_DIR$/out/idea" />
                      </component>
                    </project>
                    """.formatted(level, escape(IntellijJdks.name(feature)));
        }

        private String rootModuleName() {
            String name = root.getFileName() == null ? "project" : root.getFileName().toString();
            return units.containsKey(name) ? name + "-project" : name;
        }

        private String url(Path path) {
            return "file://" + escape(macros(path));
        }

        private String jarUrl(Path jar) {
            return "jar://" + escape(macros(jar)) + "!/";
        }

        private String macros(Path path) {
            var normalized = path.toAbsolutePath().normalize();
            if (normalized.startsWith(root)) {
                // Module files only expand module-level macros, so project paths are relative to the module file.
                String relative = ideaDirectory().resolve("modules").relativize(normalized).toString().replace('\\', '/');
                return "$MODULE_DIR$/" + relative;
            }
            var home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
            if (normalized.startsWith(home)) {
                return "$USER_HOME$/" + home.relativize(normalized).toString().replace('\\', '/');
            }
            return normalized.toString().replace('\\', '/');
        }

        private static Optional<Path> sourcesJar(Path jar) {
            String name = jar.getFileName().toString();
            if (!name.endsWith(".jar")) {
                return Optional.empty();
            }
            var sources = jar.resolveSibling(name.substring(0, name.length() - ".jar".length()) + "-sources.jar");
            return Files.isRegularFile(sources) ? Optional.of(sources) : Optional.empty();
        }

        private static Optional<String> value(List<String> arguments, String option) {
            for (int i = 0; i < arguments.size(); i++) {
                if (arguments.get(i).equals(option) && i + 1 < arguments.size()) {
                    return Optional.of(arguments.get(i + 1));
                }
                if (arguments.get(i).startsWith(option + "=")) {
                    return Optional.of(arguments.get(i).substring(option.length() + 1));
                }
            }
            return Optional.empty();
        }

        private static void write(Path file, String content) throws IOException {
            if (!Files.isRegularFile(file) || !Files.readString(file).equals(content)) {
                Files.writeString(file, content);
            }
        }
    }

    /** The JDKs configured in the most recently used IntelliJ IDEA installation. */
    private static final class IntellijJdks {
        private record Jdk(String name, Optional<Path> home, String version) {}

        /**
         * A configured JDK whose version matches the release, preferring the JDK running ja; else the
         * release number, which IntelliJ asks to be mapped to a JDK when the project opens.
         */
        static String name(String release) {
            var pattern = Pattern.compile("(^|\\D)" + Pattern.quote(release) + "(\\D|$)");
            var running = realPath(Path.of(System.getProperty("java.home")));
            var matching = configured().stream()
                    .filter(jdk -> pattern.matcher(jdk.version().isEmpty() ? jdk.name() : jdk.version()).find())
                    .toList();
            return matching.stream()
                    .filter(jdk -> running.isPresent() && running.equals(jdk.home()))
                    .findFirst()
                    .or(() -> matching.stream().findFirst())
                    .map(Jdk::name)
                    .orElse(release);
        }

        private static List<Jdk> configured() {
            var home = System.getProperty("user.home");
            var appData = Optional.ofNullable(System.getenv("APPDATA"));
            var table = Stream.of(Optional.of(Path.of(home, "Library", "Application Support", "JetBrains")),
                            Optional.of(Path.of(home, ".config", "JetBrains")),
                            appData.map(path -> Path.of(path, "JetBrains")))
                    .flatMap(Optional::stream)
                    .filter(Files::isDirectory)
                    .flatMap(IntellijJdks::configurations)
                    .map(directory -> directory.resolve("options").resolve("jdk.table.xml"))
                    .filter(Files::isRegularFile)
                    .max(Comparator.comparing(IntellijJdks::lastModified));
            if (table.isEmpty()) {
                return List.of();
            }
            try {
                var factory = DocumentBuilderFactory.newInstance();
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                var nodes = factory.newDocumentBuilder().parse(table.orElseThrow().toFile()).getElementsByTagName("jdk");
                var jdks = new ArrayList<Jdk>();
                for (int i = 0; i < nodes.getLength(); i++) {
                    var jdk = (Element) nodes.item(i);
                    if (attribute(jdk, "type").equals("JavaSDK")) {
                        var path = attribute(jdk, "homePath").replace("$USER_HOME$", home);
                        jdks.add(new Jdk(attribute(jdk, "name"), realPath(Path.of(path)), attribute(jdk, "version")));
                    }
                }
                return jdks;
            } catch (Exception e) {
                return List.of();
            }
        }

        private static Stream<Path> configurations(Path jetbrains) {
            try (var directories = Files.list(jetbrains)) {
                return directories.filter(directory -> directory.getFileName().toString().startsWith("IntelliJIdea")
                        || directory.getFileName().toString().startsWith("IdeaIC")).toList().stream();
            } catch (IOException e) {
                return Stream.empty();
            }
        }

        private static long lastModified(Path file) {
            try {
                return Files.getLastModifiedTime(file).toMillis();
            } catch (IOException e) {
                return 0;
            }
        }

        private static String attribute(Element parent, String child) {
            var nodes = parent.getElementsByTagName(child);
            return nodes.getLength() == 0 ? "" : ((Element) nodes.item(0)).getAttribute("value");
        }

        private static Optional<Path> realPath(Path path) {
            try {
                return Optional.of(path.toRealPath());
            } catch (IOException | RuntimeException e) {
                return Optional.empty();
            }
        }
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
