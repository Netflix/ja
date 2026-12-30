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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.lang.classfile.ClassFile;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.jar.Attributes.Name;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.spi.ToolProvider;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

import com.netflix.module.ModuleRuntimeAccess;
import com.netflix.tools.ja.CommandRunner;
import com.netflix.tools.ja.JaInvocation;
import com.netflix.tools.ja.LauncherCatalog;
import com.netflix.tools.ja.ToolCatalog;
import com.netflix.tools.ja.ToolDefinition;
import com.netflix.tools.ja.ToolDefinition.Launch;
import com.netflix.tools.ja.ToolExecutionException;
import com.netflix.tools.ja.ToolRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AssembleTest {
    private static final String COMPLETE_RUNTIME_ACCESS_OPTIONS = "add-exports,add-modules,add-opens,enable-final-field-mutation,enable-native-access,enable-preview," + "module-path,upgrade-module-path";

    @Test
    void assembledBinaryJarsHaveManifests(@TempDir Path directory) throws Exception {
        String moduleName = "com.example.application";
        sourceModule(directory, moduleName);

        Result result = run(directory, "assemble", "--module-version", "1.0", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path artifact = artifacts(directory).resolve(moduleName + ".jar");
        try (var archive = new JarFile(artifact.toFile())) {
            assertNotNull(archive.getManifest(), artifact.toString());
        }
    }

    @Test
    void preservesSourceManifestAndSynthesizesMainClass(@TempDir Path directory) throws Exception {
        String moduleName = "com.example.application";
        Path module = sourceModule(directory, moduleName);
        Files.writeString(module.resolve("module-info.java"),
                """
                /** @mainClass com.example.Main */
                module com.example.application {}
                """);
        Path packageDirectory = Files.createDirectories(module.resolve("com/example"));
        Files.writeString(packageDirectory.resolve("Main.java"),
                """
                package com.example;
                public final class Main {
                    public static void main(String[] arguments) {}
                }
                """);
        var sourceManifest = new Manifest();
        sourceManifest.getMainAttributes().put(Name.MANIFEST_VERSION, "1.0");
        sourceManifest.getMainAttributes().putValue("Implementation-Title", "Example application");
        Path manifestPath = module.resolve("META-INF/MANIFEST.MF");
        Files.createDirectories(manifestPath.getParent());
        try (var output = Files.newOutputStream(manifestPath)) {
            sourceManifest.write(output);
        }

        Result result = run(directory, "assemble", "--module-version", "1.0", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path artifact = artifacts(directory).resolve(moduleName + ".jar");
        try (var archive = new JarFile(artifact.toFile())) {
            Manifest manifest = archive.getManifest();
            assertNotNull(manifest);
            assertEquals("Example application", manifest.getMainAttributes().getValue("Implementation-Title"));
            assertEquals("com.example.Main", manifest.getMainAttributes().getValue(Name.MAIN_CLASS));
        }
    }

    @Test
    void preservesMultiReleaseClassOverrides(@TempDir Path directory) throws Exception {
        Path source = sourceModule(directory, "com.example.multirelease");
        Files.writeString(source.resolve("module-info.java"),
                "/** @release 11 */ module com.example.multirelease { exports p; }\n");
        String body = """
                package p;
                public class Example {
                    public static int version() { return %d; }
                    public static void main(String[] arguments) { System.out.println(version()); }
                }
                """;
        Files.createDirectories(source.resolve("p"));
        Files.writeString(source.resolve("p/Example.java"), body.formatted(11));
        Files.createDirectories(source.resolve("META-INF/versions/17/p"));
        Files.writeString(source.resolve("META-INF/versions/17/p/Example.java"), body.formatted(17));
        Files.writeString(source.resolve("META-INF/MANIFEST.MF"), "Manifest-Version: 1.0\nMulti-Release: true\n\n");

        Result result = run(directory, "assemble", "--jmod", "--module-version", "1.0", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path binary = artifacts(directory).resolve("com.example.multirelease.jar");
        try (var archive = new JarFile(binary.toFile())) {
            assertEquals("true", archive.getManifest().getMainAttributes().getValue(Name.MULTI_RELEASE));
            assertEquals(55, ClassFile.of().parse(archive.getInputStream(archive.getEntry("p/Example.class"))
                    .readAllBytes()).majorVersion());
            assertEquals(61, ClassFile.of().parse(archive.getInputStream(archive.getEntry("META-INF/versions/17/p/Example.class"))
                    .readAllBytes()).majorVersion());
        }
        try (var archive = new ZipFile(artifacts(directory).resolve("com.example.multirelease.jmod").toFile())) {
            assertEquals(61, ClassFile.of().parse(archive.getInputStream(archive.getEntry("classes/p/Example.class"))
                    .readAllBytes()).majorVersion());
            assertNull(archive.getEntry("classes/META-INF/versions/17/p/Example.class"));
        }
        Result launched = process(directory, Map.of(), Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--module-path", binary.toString(), "--module", "com.example.multirelease/p.Example");
        assertEquals(0, launched.exitCode(), launched.output());
        assertEquals("17\n", launched.output().replace(System.lineSeparator(), "\n"));
    }

    @Test
    void packagedRuntimeAccessRequirementsMustBeAuthorized(@TempDir Path directory) throws Exception {
        Path library = sourceModule(directory, "com.example.library");
        Files.writeString(library.resolve("module-info.java"),
                """
                /** @enableNativeAccess com.example.library */
                module com.example.library {}
                """);

        Result result = run(directory, "assemble", "--module-version", "1.0", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path libraryJar = artifacts(directory).resolve("com.example.library.jar");
        Path application = Files.createDirectories(directory.resolve("modules/com.example.application"));
        TestModules.writeModuleInfo(application, "com.example.application", "com.example.library");
        String modulePath = application + System.getProperty("path.separator") + libraryJar;

        var failure = assertThrows(IllegalArgumentException.class, () -> ModuleRuntimeAccess.checkLaunch(List.of("--module-path", modulePath, "--module", "com.example.application/com.example.Main")));
        assertTrue(failure.getMessage().contains("--enable-native-access=com.example.library"),
                failure.getMessage());
    }

    @Test
    void includesModuleDeploymentMetadata(@TempDir Path directory) throws Exception {
        String moduleName = "com.example.library";
        Path module = sourceModule(directory, moduleName);
        String metadata =
                """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <name>Example library</name>
                </project>
                """;
        Path deploymentPom = module.resolve("META-INF/com.netflix.tools.ja/maven/deploy.pom");
        Files.createDirectories(deploymentPom.getParent());
        Files.writeString(deploymentPom, metadata);
        Files.writeString(module.resolve("module-info.pom"), "Maven export intermediary");

        Result result = run(directory, "assemble", "--module-version", "1.0", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path output = artifacts(directory);
        assertEquals(metadata, Files.readString(output.resolve(moduleName + ".pom")));
        try (var binary = new ZipFile(output.resolve(moduleName + ".jar")
                     .toFile());
             var sources = new ZipFile(output.resolve(moduleName + "-sources.jar")
                     .toFile())) {
            assertEquals(metadata, new String(binary.getInputStream(binary.getEntry("META-INF/com.netflix.tools.ja/maven/deploy.pom"))
                    .readAllBytes(),
                            StandardCharsets.UTF_8));
            assertEquals(metadata, new String(sources.getInputStream(sources.getEntry("META-INF/com.netflix.tools.ja/maven/deploy.pom"))
                    .readAllBytes(),
                            StandardCharsets.UTF_8));
            assertNull(binary.getEntry("module-info.pom"));
            assertNull(sources.getEntry("module-info.pom"));
        }
    }

    @Test
    void assemblesEveryModuleOnTheSourcePath(@TempDir Path directory) throws Exception {
        sourceModule(directory, "com.example.api");
        Path runtime = sourceModule(directory, "com.example.runtime");
        Files.writeString(runtime.resolve("module-info.java"),
                """
                /**
                 * @mainClass com.example.Main
                 * @enableNativeAccess com.example.runtime
                 * @addOpens java.base/java.lang=com.example.runtime
                 */
                module com.example.runtime {}
                """);
        Path resources = runtime.resolve("com/example");
        Files.createDirectories(resources);
        Files.writeString(resources.resolve("Main.java"),
                """
                package com.example;
                public final class Main {
                    public static void main(String[] arguments) {}
                }
                """);
        Files.writeString(resources.resolve("messages.properties"), "message=hello\n");

        Result result = run(directory, "assemble", "--module-version", "1.2.3", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path apiVersion = artifacts(directory);
        Path runtimeVersion = artifacts(directory);
        assertTrue(Files.isRegularFile(apiVersion.resolve("com.example.api.jar")));
        assertTrue(Files.isRegularFile(apiVersion.resolve("com.example.api-sources.jar")));
        assertTrue(Files.isRegularFile(apiVersion.resolve("com.example.api-javadoc.jar")));
        Path runtimeJavadoc = runtimeVersion.resolve("com.example.runtime-javadoc.jar");
        assertTrue(Files.isRegularFile(runtimeJavadoc));
        try (var zip = new ZipFile(runtimeJavadoc.toFile())) {
            assertTrue(zip.getEntry("index.html") != null);
        }
        Path runtimeSources = runtimeVersion.resolve("com.example.runtime-sources.jar");
        try (var zip = new ZipFile(runtimeSources.toFile())) {
            assertTrue(zip.getEntry("module-info.java") != null);
            assertTrue(zip.getEntry("module-info.hash") != null);
            assertEquals("message=hello\n", new String(zip.getInputStream(zip.getEntry("com/example/messages.properties"))
                    .readAllBytes(),
                            StandardCharsets.UTF_8));
        }
        Path runtimeJar = runtimeVersion.resolve("com.example.runtime.jar");
        assertTrue(Files.isRegularFile(runtimeJar));
        var descriptor = ModuleFinder.of(runtimeJar)
                .find("com.example.runtime")
                .orElseThrow()
                .descriptor();
        assertEquals("com.example.Main", descriptor.mainClass()
                .orElseThrow());
        assertEquals("1.2.3", descriptor.rawVersion()
                .orElseThrow());
        try (var zip = new ZipFile(runtimeJar.toFile())) {
            assertEquals("message=hello\n", new String(zip.getInputStream(zip.getEntry("com/example/messages.properties"))
                    .readAllBytes(),
                            StandardCharsets.UTF_8));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void excludesCompileOnlyToolContentAndRetainsRuntimeToolContent(boolean packed, @TempDir Path directory) throws Exception {
        sourceModule(directory, "com.example.application");
        sourceModule(directory, "com.example.application.tests");
        Path activationPath = Files.createDirectories(directory.resolve("activation"));
        TestModules.writeModuleInfo(Files.createDirectories(activationPath.resolve("com.example.testing")), "com.example.testing");

        ToolProvider jig = tool(
                "jig",
                (output, arguments) -> {
                    assertTrue(arguments.contains("--no-compile-diagnostics"));
                    int moduleOption = arguments.indexOf("--module");
                    if (moduleOption < 0) {
                        moduleOption = arguments.indexOf("-m");
                    }
                    String moduleName = arguments.get(moduleOption + 1);
                    Path module = Files.createDirectories(directory.resolve("compiled").resolve(moduleName));
                    TestModules.writeModuleInfo(module, moduleName);
                    Path classes = Files.createDirectories(module.resolve("com/example"));
                    if (moduleName.equals("com.example.application")) {
                        Files.writeString(classes.resolve("Application.class"), "application");
                        Files.writeString(classes.resolve("ApplicationTest.class"), "test");
                        Path support = Files.createDirectories(classes.resolve("test"));
                        Files.writeString(support.resolve("Fixture.class"), "fixture");
                        Files.writeString(support.resolve("fixture.properties"), "fixture=true\n");
                        var nested = Files.createDirectories(support.resolve("support"));
                        Files.writeString(nested.resolve("Production.class"), "production");
                        var versioned = Files.createDirectories(module.resolve("META-INF/versions/21/com/example"));
                        Files.writeString(versioned.resolve("Application.class"), "application 21");
                        Files.writeString(versioned.resolve("ApplicationTest.class"), "test 21");
                        var versionedSupport = Files.createDirectories(versioned.resolve("test"));
                        Files.writeString(versionedSupport.resolve("Fixture.class"), "fixture 21");
                        Files.writeString(versionedSupport.resolve("fixture.properties"), "fixture=21\n");
                    } else {
                        Files.writeString(classes.resolve("ApplicationTest.class"), "test");
                        Path support = Files.createDirectories(classes.resolve("test"));
                        Files.writeString(support.resolve("Fixture.class"), "fixture");
                        Files.writeString(support.resolve("fixture.properties"), "fixture=true\n");
                    }

                    Path resolvedModule = module;
                    if (packed) {
                        resolvedModule = module.resolveSibling(moduleName + ".jar");
                        try (var archive = new JarOutputStream(Files.newOutputStream(resolvedModule));
                             var paths = Files.walk(module)) {
                            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                                archive.putNextEntry(new JarEntry(module.relativize(file).toString().replace('\\', '/')));
                                Files.copy(file, archive);
                                archive.closeEntry();
                            }
                        }
                    }
                    String separator = System.getProperty("path.separator");
                    String compilePath = resolvedModule + separator + activationPath;
                    String runtimePath = moduleName.endsWith(".tests") ? compilePath : resolvedModule.toString();
                    int write = arguments.indexOf("--write-argfile");
                    if (write >= 0) {
                        String options = arguments.get(arguments.indexOf("--resolve-options") + 1);
                        Path argumentFile = Path.of(arguments.get(write + 1));
                        String content = options.contains("processor-module-path")
                                ? "--module-path\n" + compilePath + "\n"
                                : options.equals(COMPLETE_RUNTIME_ACCESS_OPTIONS) ? "--module-path\n" + runtimePath + "\n" : "";
                        Files.writeString(argumentFile, content);
                    }
                    return 0;
                });
        ToolRuntime tools = ToolRuntime.of(jig, ToolProvider.findFirst("jar").orElseThrow(),
                tool("javadoc", (output, arguments) -> 0));
        ToolDefinition testing = new ToolDefinition(
                "testing",
                Launch.PROVIDER,
                Optional.of("com.example.testing"),
                Optional.empty(),
                "testing",
                Optional.of("1"),
                Set.of(),
                List.of(),
                Optional.of("Test"),
                Optional.of("test"));
        var commandLine = JaInvocation.parse(directory, new String[] {"assemble", "--module-version", "1.0", "artifacts"});

        int result = new CommandRunner(ModuleLayer.boot(), tools, new ToolCatalog(List.of(testing)), () -> null)
                .run(commandLine, InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()),
                        new PrintStream(new ByteArrayOutputStream()));

        assertEquals(0, result);
        Path application = artifacts(directory).resolve("com.example.application.jar");
        try (var archive = new JarFile(application.toFile())) {
            assertTrue(archive.getEntry("com/example/Application.class") != null);
            assertNull(archive.getEntry("com/example/ApplicationTest.class"));
            assertNull(archive.getEntry("com/example/test/Fixture.class"));
            assertNull(archive.getEntry("com/example/test/fixture.properties"));
            assertTrue(archive.getEntry("com/example/test/support/Production.class") != null);
            assertTrue(archive.getEntry("META-INF/versions/21/com/example/Application.class") != null);
            assertNull(archive.getEntry("META-INF/versions/21/com/example/ApplicationTest.class"));
            assertNull(archive.getEntry("META-INF/versions/21/com/example/test/Fixture.class"));
            assertNull(archive.getEntry("META-INF/versions/21/com/example/test/fixture.properties"));
        }
        Path tests = artifacts(directory).resolve("com.example.application.tests.jar");
        try (var archive = new JarFile(tests.toFile())) {
            assertTrue(archive.getEntry("com/example/ApplicationTest.class") != null);
            assertTrue(archive.getEntry("com/example/test/Fixture.class") != null);
            assertTrue(archive.getEntry("com/example/test/fixture.properties") != null);
        }
    }

    @Test
    void assemblesConsistentBinaryAndSourceViews(@TempDir Path directory) throws Exception {
        String moduleName = "com.example.application";
        Path source = sourceModule(directory, moduleName);
        Path sourcePackage = Files.createDirectories(source.resolve("com/example"));
        Files.writeString(sourcePackage.resolve("Application.java"), "application source");
        Path runtimeModule = Files.createDirectories(directory.resolve("runtime/" + moduleName));
        TestModules.writeModuleInfo(runtimeModule, moduleName);
        Path runtimePackage = Files.createDirectories(runtimeModule.resolve("com/example"));
        Files.writeString(runtimePackage.resolve("Application.class"), "application");
        Files.writeString(runtimePackage.resolve("Patched.class"), "complete");

        ToolProvider jig = tool(
                "jig",
                (output, arguments) -> {
                    assertTrue(arguments.contains("--no-compile-diagnostics"));
                    assertFalse(arguments.contains("--validate-runtime-access"), arguments.toString());
                    assertFalse(arguments.stream().anyMatch(argument -> argument.startsWith("source-path=")));
                    String resolvedArguments = "--module-path\n" + runtimeModule + "\n";
                    int write = arguments.indexOf("--write-argfile");
                    if (write >= 0) {
                        String options = arguments.get(arguments.indexOf("--resolve-options") + 1);
                        if (options.contains("module-source-path")) {
                            assertTrue(options.contains("upgrade-module-path"), options);
                        }
                        Path argumentFile = Path.of(arguments.get(write + 1));
                        Files.writeString(argumentFile, options.equals("main-class,module-version") ? "--main-class\ncom.example.Application\n--module-version\n1.0\n" : resolvedArguments);
                    }
                    return 0;
                });
        ToolRuntime tools = ToolRuntime.of(
                jig,
                ToolProvider.findFirst("javac").orElseThrow(),
                ToolProvider.findFirst("jar").orElseThrow(),
                tool("javadoc", (output, arguments) -> 0));
        var commandLine = JaInvocation.parse(directory, new String[] {"assemble", "--module-version", "1.0", "artifacts"});

        int result = new CommandRunner(ModuleLayer.boot(), tools, ToolCatalog.load(ModuleLayer.boot()), () -> null)
                .run(commandLine, InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()),
                        new PrintStream(new ByteArrayOutputStream()));

        assertEquals(0, result);
        Path artifact = artifacts(directory).resolve(moduleName + ".jar");
        try (var archive = new JarFile(artifact.toFile())) {
            assertEquals("application", entry(archive, "com/example/Application.class"));
            assertEquals("complete", entry(archive, "com/example/Patched.class"));
        }
        var descriptor = ModuleFinder.of(artifact)
                .find(moduleName)
                .orElseThrow()
                .descriptor();
        assertEquals("1.0", descriptor.rawVersion()
                .orElseThrow());
        assertEquals("com.example.Application", descriptor.mainClass()
                .orElseThrow());
        try (var archive = new JarFile(artifact.resolveSibling(moduleName + "-sources.jar")
                .toFile())) {
            assertEquals("application source", entry(archive, "com/example/Application.java"));
        }
    }

    @Test
    void assemblesCompleteModulesWhenOneSelectedModuleRequiresAnother(@TempDir Path directory) throws Exception {
        Path application = sourceModule(directory, "com.example.application");
        Files.writeString(application.resolve("module-info.java"),
                """
                module com.example.application {
                    requires com.example.library;
                }
                """);
        Path library = sourceModule(directory, "com.example.library");
        Files.writeString(library.resolve("module-info.java"),
                """
                module com.example.library {
                    exports com.example.library;
                }
                """);
        Path packageDirectory = Files.createDirectories(library.resolve("com/example/library"));
        Files.writeString(packageDirectory.resolve("Library.java"),
                """
                package com.example.library;
                public final class Library {}
                """);

        Result result = run(directory, "assemble", "--module-version", "1.0", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path libraryJar = artifacts(directory).resolve("com.example.library.jar");
        try (var zip = new ZipFile(libraryJar.toFile())) {
            assertTrue(zip.getEntry("com/example/library/Library.class") != null);
        }
        Path applicationJar = artifacts(directory).resolve("com.example.application.jar");
        var finder = ModuleFinder.of(applicationJar, libraryJar);
        Configuration.resolve(finder, List.of(ModuleLayer.boot().configuration()),
                ModuleFinder.of(), Set.of("com.example.application"));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void assemblyDowngradesOnlyForFilenameDerivedAutomaticDependencies(boolean explicitName, boolean multiRelease,
            @TempDir Path directory) throws Exception {
        Path source = sourceModule(directory, "com.example.app");
        Files.writeString(source.resolve("module-info.java"),
                """
                module com.example.app {
                    requires org.example.library;
                }
                """);
        Path deploymentMetadata = source.resolve("META-INF/com.netflix.tools.ja/maven/deploy.pom");
        Files.createDirectories(deploymentMetadata.getParent());
        Files.writeString(deploymentMetadata,
                """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <name>Example application</name>
                </project>
                """);
        Path automatic = explicitName ? writeAutomaticJar(directory.resolve("legacy-library-1.2.3.jar"), "org.example.library") : TestModules.writeAutomaticJar(directory.resolve("org.example.library-1.2.3.jar"));
        ToolProvider jig = tool(
                "jig",
                (output, arguments) -> {
                    if (!arguments.contains("--generate-consumer-pom")) {
                        assertTrue(arguments.contains("--no-compile-diagnostics"));
                    }
                    Path module = Files.createDirectories(directory.resolve("compiled"));
                    if (explicitName) {
                        TestModules.writeModuleInfo(module, "com.example.app", "org.example.library");
                    } else {
                        TestModules.writeModuleInfoWithProvider(module, "com.example.app", "java.util.spi.ToolProvider", "com.example.Provider", "org.example.library");
                    }
                    Path packageDirectory = Files.createDirectories(module.resolve("com/example"));
                    Files.writeString(packageDirectory.resolve("App.class"), "application");
                    if (!explicitName) {
                        Files.writeString(packageDirectory.resolve("Provider.class"), "provider");
                    }
                    Path resolvedModule = module;
                    if (multiRelease) {
                        Path section = Files.createDirectories(module.resolve("META-INF/versions/" + Runtime.version().feature()));
                        Files.move(module.resolve("module-info.class"), section.resolve("module-info.class"),
                                StandardCopyOption.REPLACE_EXISTING);
                        Files.writeString(module.resolve("META-INF/MANIFEST.MF"), "Manifest-Version: 1.0\nMulti-Release: true\n\n");
                        resolvedModule = module.resolveSibling("com.example.app.jar");
                        try (var archive = new JarOutputStream(Files.newOutputStream(resolvedModule));
                             var paths = Files.walk(module)) {
                            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                                archive.putNextEntry(new JarEntry(module.relativize(file).toString().replace('\\', '/')));
                                Files.copy(file, archive);
                                archive.closeEntry();
                            }
                        }
                    }
                    int consumerPom = arguments.indexOf("--generate-consumer-pom");
                    if (consumerPom >= 0) {
                        Path pomOutput = Files.createDirectories(Path.of(arguments.get(consumerPom + 1)).resolve("com.example.app"));
                        Files.writeString(pomOutput.resolve("com.example.app-1.0.pom"),
                                """
                                <project xmlns="http://maven.apache.org/POM/4.0.0">
                                  <modelVersion>4.0.0</modelVersion>
                                  <groupId>com.example</groupId>
                                  <artifactId>com.example.app</artifactId>
                                  <version>1.0</version>
                                  <packaging>jar</packaging>
                                  <dependencies>
                                    <dependency>
                                      <groupId>org.example</groupId>
                                      <artifactId>org.example.library</artifactId>
                                      <version>1.2.3</version>
                                    </dependency>
                                  </dependencies>
                                </project>
                                """);
                        return 0;
                    }
                    int write = arguments.indexOf("--write-argfile");
                    if (write >= 0) {
                        String options = arguments.get(arguments.indexOf("--resolve-options") + 1);
                        Path path = Path.of(arguments.get(write + 1));
                        Files.writeString(path, options.equals(COMPLETE_RUNTIME_ACCESS_OPTIONS) ? "--module-path\n" + resolvedModule + System.getProperty("path.separator") + automatic + "\n" : "");
                    }
                    return 0;
                });
        ToolRuntime tools = ToolRuntime.of(
                jig,
                ToolProvider.findFirst("jar").orElseThrow(),
                ToolProvider.findFirst("jmod").orElseThrow(),
                tool("javadoc", (output, arguments) -> 0));
        var commandLine = JaInvocation.parse(directory,
                new String[] {"assemble", "--jmod", "--module-version", "1.0", "artifacts"});
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), tools, ToolCatalog.load(ModuleLayer.boot()), () -> null)
                .run(commandLine, new ByteArrayInputStream(new byte[0]), new PrintStream(new ByteArrayOutputStream()),
                        new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        Path artifact = artifacts(directory).resolve("com.example.app.jar");
        var descriptor = ModuleFinder.of(artifact)
                .find("com.example.app")
                .orElseThrow()
                .descriptor();
        Path jmod = artifact.resolveSibling("com.example.app.jmod");
        if (explicitName) {
            assertFalse(descriptor.isAutomatic());
            assertTrue(descriptor.requires().stream()
                    .anyMatch(requirement -> requirement.name().equals("org.example.library")));
            assertTrue(Files.isRegularFile(jmod));
            assertEquals("", errors.toString());
        } else {
            assertTrue(descriptor.isAutomatic());
            try (var archive = new JarFile(artifact.toFile())) {
                assertNull(archive.getEntry("module-info.class"));
                assertEquals("com.example.app",
                        archive.getManifest()
                               .getMainAttributes()
                               .getValue("Automatic-Module-Name"));
                assertEquals("com.example.Provider\n", new String(archive.getInputStream(archive.getEntry("META-INF/services/java.util.spi.ToolProvider"))
                        .readAllBytes(),
                                StandardCharsets.UTF_8));
            }
            assertFalse(Files.exists(jmod));
            String pom = Files.readString(artifact.resolveSibling("com.example.app.pom"));
            assertTrue(pom.contains("<name>Example application</name>"), pom);
            assertTrue(pom.contains("<artifactId>org.example.library</artifactId>"), pom);
            assertEquals(
                    """
                    warning: com.example.app requires automatic modules with filename-derived names:
                      org.example.library
                    com.example.app will be exported as an automatic module.
                    The com.example.app jmod artifact will be omitted.
                    """,
                    errors.toString().replace(System.lineSeparator(), "\n"));
        }
    }

    @Test
    void assemblesAJmodSourceLayout(@TempDir Path directory) throws Exception {
        Path module = directory.resolve("src/com.example.tool");
        Path classes = moduleAt(module.resolve("classes"), "com.example.tool");
        String metadata =
                """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <name>Example tool</name>
                </project>
                """;
        Path deploymentPom = module.resolve("META-INF/com.netflix.tools.ja/maven/deploy.pom");
        Files.createDirectories(deploymentPom.getParent());
        Files.writeString(deploymentPom, metadata);
        Files.writeString(classes.resolve("module-info.pom"), "Maven export intermediary");
        Path resources = classes.resolve("com/example");
        Files.createDirectories(resources);
        Files.writeString(resources.resolve("tool.properties"), "tool=true\n");
        Path commands = Files.createDirectories(module.resolve("bin"));
        Files.writeString(commands.resolve("example"), "launcher");

        Result result = run(directory, "assemble", "--module-version", "2.0", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path moduleVersion = artifacts(directory);
        Path artifact = moduleVersion.resolve("com.example.tool.jmod");
        assertTrue(Files.isRegularFile(artifact));
        assertTrue(jmodEntries(artifact).contains("bin/example"));
        assertTrue(jmodEntries(artifact).contains("classes/META-INF/com.netflix.tools.ja/maven/deploy.pom"));
        assertFalse(jmodEntries(artifact).contains("classes/module-info.pom"));
        assertEquals(metadata, Files.readString(moduleVersion.resolve("com.example.tool.pom")));
        try (var binary = new ZipFile(moduleVersion.resolve("com.example.tool.jar")
                     .toFile());
             var sources = new ZipFile(moduleVersion.resolve("com.example.tool-sources.jar")
                     .toFile())) {
            assertTrue(binary.getEntry("META-INF/com.netflix.tools.ja/maven/deploy.pom") != null);
            assertNull(binary.getEntry("module-info.pom"));
            assertTrue(sources.getEntry("module-info.java") != null);
            assertTrue(sources.getEntry("com/example/tool.properties") != null);
            assertTrue(sources.getEntry("META-INF/com.netflix.tools.ja/maven/deploy.pom") != null);
            assertNull(sources.getEntry("module-info.pom"));
            assertNull(sources.getEntry("bin/example"));
            assertNull(sources.getEntry("classes/module-info.java"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void generatesAotOptInForWarmupTool(boolean needsSystemModule, @TempDir Path directory) throws Exception {
        var module = directory.resolve("src/com.example.tool");
        var classes = moduleAt(module.resolve("classes"), "com.example.tool");
        Files.writeString(classes.resolve("module-info.java"),
                """
                /**
                 * @enableNativeAccess com.example.tool
                 * @addExports jdk.compiler/com.sun.tools.javac.api=com.example.tool
                 */
                module com.example.tool {
                    provides java.util.spi.ToolProvider with com.example.Probe;
                }
                """);
        var packageDirectory = Files.createDirectories(classes.resolve("com/example"));
        Files.writeString(packageDirectory.resolve("Probe.java"),
                """
                package com.example;
                public final class Probe implements java.util.spi.ToolProvider {
                    public String name() { return "probe"; }
                    public int run(java.io.PrintWriter out, java.io.PrintWriter err,
                                   String... arguments) { return 0; }
                }
                """);
        if (needsSystemModule) {
            assertTrue(ModuleLayer.boot().findModule("java.sql").isEmpty());
            Files.writeString(classes.resolve("module-info.java"), Files.readString(classes.resolve("module-info.java"))
                    .replace("module com.example.tool {", "module com.example.tool { requires java.sql;"));
        }
        Path metadata = classes.resolve("META-INF/com.netflix.tools/tools/probe.properties");
        Files.createDirectories(metadata.getParent());
        Files.writeString(metadata, "warmup=--warmup\n");

        var result = run(directory, "assemble", "--module-version", "1.0", "--target-platform", "macos-aarch64",
                "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        var artifact = artifacts(directory).resolve("com.example.tool-osx-aarch_64.jmod");
        assertTrue(Files.isRegularFile(artifact));
        assertTrue(jmodEntries(artifact).contains("conf/com.netflix.tools.launcher/probe.args"));
        try (var zip = new ZipFile(artifact.toFile())) {
            String arguments = new String(zip.getInputStream(zip.getEntry("conf/com.netflix.tools.launcher/probe.args"))
                    .readAllBytes(),
                            StandardCharsets.UTF_8);
            assertEquals(
                    Set.of("--add-modules=com.example.tool", "--enable-native-access=com.example.tool", "--add-exports=jdk.compiler/com.sun.tools.javac.api=com.example.tool", "-L-aot=auto"),
                    arguments.lines().collect(Collectors.toSet()));
        }
    }

    @Test
    void assemblesAJmodWhenRequested(@TempDir Path directory) throws Exception {
        sourceModule(directory, "com.example.library");

        var result = run(directory, "assemble", "--jmod", "--module-version", "1.0", "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        var artifact = artifacts(directory).resolve("com.example.library.jmod");
        assertTrue(Files.isRegularFile(artifact));
        assertTrue(jmodEntries(artifact).contains("classes/module-info.class"));
    }

    @Test
    void assemblesToolServiceAsAPlatformCommand(@TempDir Path directory) throws Exception {
        Path launcher = sourceModule(directory, "com.netflix.tools.launcher");
        Path launcherResource = launcher.resolve("META-INF/com.netflix.tools.launcher/osx-aarch_64/launcher");
        Files.createDirectories(launcherResource.getParent());
        Files.writeString(launcherResource, "workspace launcher");

        Path source = sourceModule(directory, "com.example.commands");
        Files.writeString(source.resolve("module-info.java"),
                """
                /**
                 * @enablePreview
                 * @enableNativeAccess com.example.commands
                 */
                module com.example.commands {
                    provides java.util.spi.ToolProvider with com.example.Probe;
                }
                """);
        Path packageDirectory = source.resolve("com/example");
        Files.createDirectories(packageDirectory);
        Files.writeString(packageDirectory.resolve("Probe.java"),
                """
                package com.example;
                public final class Probe implements java.util.spi.ToolProvider {
                    public String name() { return "probe"; }
                    public int run(java.io.PrintWriter out, java.io.PrintWriter err,
                                   String... arguments) { return 0; }
                }
                """);

        Result result = run(directory, "assemble", "--target-platform", "macos-aarch64", "--module-version", "1.0",
                "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path artifact = artifacts(directory).resolve("com.example.commands-osx-aarch_64.jmod");
        assertTrue(Files.isRegularFile(artifact));
        Path distribution = artifacts(directory).resolve("com.example.commands-osx-aarch_64.zip");
        assertTrue(Files.isRegularFile(distribution));
        try (var zip = new ZipFile(distribution.toFile())) {
            assertTrue(zip.getEntry("bin/probe") != null);
            assertTrue(zip.getEntry("lib/com.netflix.tools.launcher/dispatcher") != null);
            assertTrue(zip.getEntry("app/modules.hash") != null);
            assertTrue(zip.getEntry("conf/com.netflix.tools.launcher/probe.args") != null);
        }
        assertEquals(0755, zipUnixMode(distribution, "bin/probe"));
        assertEquals(0755, zipUnixMode(distribution, "lib/com.netflix.tools.launcher/dispatcher"));
        String entries = jmodEntries(artifact);
        assertTrue(entries.contains("bin/probe"));
        assertTrue(entries.contains("conf/com.netflix.tools.launcher/probe.args"), entries);
        try (var zip = new ZipFile(artifact.toFile())) {
            assertEquals("workspace launcher", new String(zip.getInputStream(zip.getEntry("bin/probe"))
                    .readAllBytes(),
                            StandardCharsets.UTF_8));
        }
    }

    @Test
    void bindsSourceServiceProvidersIntoStandaloneApplications(@TempDir Path directory) throws Exception {
        Path api = sourceModule(directory, "com.example.api");
        Files.writeString(api.resolve("module-info.java"), "module com.example.api { exports com.example.api; }\n");
        Files.createDirectories(api.resolve("com/example/api"));
        Files.writeString(api.resolve("com/example/api/Greeter.java"), "package com.example.api; public interface Greeter {}\n");
        Path provider = sourceModule(directory, "com.example.english");
        Files.writeString(provider.resolve("module-info.java"),
                """
                module com.example.english {
                    requires com.example.api;
                    provides com.example.api.Greeter with com.example.english.English;
                }
                """);
        Files.createDirectories(provider.resolve("com/example/english"));
        Files.writeString(provider.resolve("com/example/english/English.java"),
                "package com.example.english; public final class English implements com.example.api.Greeter {}\n");
        Path app = sourceModule(directory, "com.example.app");
        Files.writeString(app.resolve("module-info.java"),
                """
                /** @mainClass com.example.Main */
                module com.example.app {
                    requires com.example.api;
                    uses com.example.api.Greeter;
                }
                """);
        Files.createDirectories(app.resolve("com/example"));
        Files.writeString(app.resolve("com/example/Main.java"),
                """
                package com.example;
                public final class Main {
                    public static void main(String[] arguments) {}
                }
                """);

        Result result = run(directory, "assemble", "--target-platform", "macos-aarch64", "--module-version", "1.0",
                "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path distribution = artifacts(directory).resolve("com.example.app-osx-aarch_64.zip");
        try (var zip = new ZipFile(distribution.toFile())) {
            assertTrue(zip.getEntry("app/modules/com.example.english/module-info.class") != null);
            String arguments = new String(zip.getInputStream(zip.getEntry("conf/com.netflix.tools.launcher/app.args"))
                    .readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(arguments.contains("--add-modules=com.example.app,com.example.english"), arguments);
        }
    }

    @Test
    void assemblesMainClassAsAStandaloneApplication(@TempDir Path directory) throws Exception {
        Path source = sourceModule(directory, "com.example.app");
        Files.writeString(source.resolve("module-info.java"),
                """
                /** @mainClass com.example.Main */
                module com.example.app {}
                """);
        Path packageDirectory = Files.createDirectories(source.resolve("com/example"));
        Files.writeString(packageDirectory.resolve("Main.java"),
                """
                package com.example;
                public final class Main {
                    public static void main(String[] arguments) {}
                }
                """);

        Result result = run(directory, "assemble", "--target-platform", "macos-aarch64", "--module-version", "1.0",
                "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path distribution = artifacts(directory).resolve("com.example.app-osx-aarch_64.zip");
        assertTrue(Files.isRegularFile(distribution));
        try (var zip = new ZipFile(distribution.toFile())) {
            assertTrue(zip.getEntry("bin/app") != null);
            assertTrue(zip.getEntry("app/modules/com.example.app.launcher/module-info.class") != null);
            assertTrue(zip.getEntry("conf/com.netflix.tools.launcher/app.args") != null);
        }
        assertEquals(0755, zipUnixMode(distribution, "bin/app"));
    }

    @Test
    void includesJarDependenciesInStandaloneApplications(@TempDir Path directory) throws Exception {
        sourceModule(directory, "com.example.app");
        Path dependency = TestModules.writeJar(directory.resolve("com.example.library-1.0.jar"), "com.example.library");
        Path module = Files.createDirectories(directory.resolve("compiled"));
        TestModules.writeModuleInfo(module, "com.example.app", "com.example.library");
        Path packageDirectory = Files.createDirectories(module.resolve("com/example"));
        Files.writeString(packageDirectory.resolve("Main.class"), "application");
        String modulePath = module + System.getProperty("path.separator") + dependency;
        ToolProvider jig = tool("jig", (output, arguments) -> {
            String options = arguments.get(arguments.indexOf("--resolve-options") + 1);
            Path argumentFile = Path.of(arguments.get(arguments.indexOf("--write-argfile") + 1));
            Files.writeString(argumentFile, options.equals("main-class,module-version")
                    ? "--main-class\ncom.example.Main\n--module-version\n1.0\n"
                    : "--module-path\n" + modulePath + "\n");
            return 0;
        });
        ToolRuntime tools = ToolRuntime.of(
                jig,
                ToolProvider.findFirst("javac").orElseThrow(),
                ToolProvider.findFirst("jar").orElseThrow(),
                ToolProvider.findFirst("jmod").orElseThrow(),
                tool("javadoc", (output, arguments) -> 0));
        var commandLine = JaInvocation.parse(directory,
                new String[] {"assemble", "--target-platform", "macos-aarch64", "--module-version", "1.0", "artifacts"});
        var errors = new ByteArrayOutputStream();

        int result = new CommandRunner(ModuleLayer.boot(), tools, ToolCatalog.load(ModuleLayer.boot()), () -> null)
                .run(commandLine, InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream()),
                        new PrintStream(errors));

        assertEquals(0, result, errors.toString());
        Path distribution = artifacts(directory).resolve("com.example.app-osx-aarch_64.zip");
        try (var zip = new ZipFile(distribution.toFile())) {
            assertTrue(zip.getEntry("app/modules/com.example.app/module-info.class") != null);
            assertTrue(zip.getEntry("app/modules/com.example.app.launcher/module-info.class") != null);
            var library = zip.getEntry("app/modules/com.example.library-1.0.jar");
            assertNotNull(library);
            assertArrayEquals(Files.readAllBytes(dependency), zip.getInputStream(library).readAllBytes());
        }
    }

    @Test
    void launchesAnExtractedStandaloneApplicationAgainstJavaHomeAndPath(@TempDir Path directory) throws Exception {
        String target = currentTarget();
        var platform = LauncherCatalog.platforms(target).getFirst();
        if (platform.executable().endsWith(".exe")) {
            return;
        }

        Path source = sourceModule(directory, "com.example.app");
        Files.writeString(source.resolve("module-info.java"),
                """
                /** @mainClass com.example.Main */
                module com.example.app {}
                """);
        Path packageDirectory = Files.createDirectories(source.resolve("com/example"));
        Files.writeString(packageDirectory.resolve("Main.java"),
                """
                package com.example;
                public final class Main {
                    public static void main(String[] arguments) {
                        System.out.println("standalone application launched");
                    }
                }
                """);

        Result assembled = run(directory, "assemble", "--target-platform", target,
                "--module-version", "1.0", "artifacts");

        assertEquals(0, assembled.exitCode(), assembled.error());
        Path archive = artifacts(directory).resolve("com.example.app-" + platform.classifier() + ".zip");
        Path extracted = directory.resolve("extracted");
        Result extraction = process(directory, Map.of(), "unzip", "-q", archive.toString(),
                "-d", extracted.toString());
        assertEquals(0, extraction.exitCode(), extraction.output());
        Path entrypoint = extracted.resolve("bin/app");
        Path dispatcher = extracted.resolve("lib/com.netflix.tools.launcher/dispatcher");
        assertTrue(Files.isExecutable(entrypoint), "Extracted launcher is not executable");
        assertTrue(Files.isExecutable(dispatcher), "Extracted dispatcher is not executable");
        Path commands = Files.createDirectories(directory.resolve("commands"));
        Path command = commands.resolve("app");
        Files.copy(dispatcher, command, StandardCopyOption.COPY_ATTRIBUTES);
        Files.writeString(commands.resolve("app.current"), entrypoint.toString() + "\n");

        Path sourceJavaHome = Path.of(System.getProperty("java.home"));
        Path javaHome = directory.resolve("plain-jdk");
        Result linked = process(directory, Map.of(), sourceJavaHome.resolve("bin/jlink").toString(),
                "--module-path", sourceJavaHome.resolve("jmods").toString(),
                "--add-modules", "java.base,java.compiler", "--output", javaHome.toString());
        assertEquals(0, linked.exitCode(), linked.output());

        Result fromJavaHome = process(directory, Map.of("JAVA_HOME", javaHome.toString()),
                command.toString(), "-L-aot=off");
        assertEquals(0, fromJavaHome.exitCode(), fromJavaHome.output());
        assertEquals("standalone application launched\n", fromJavaHome.output());

        Result fromPath = process(directory, Map.of("JAVA_HOME", "", "PATH", javaHome.resolve("bin").toString()),
                command.toString(), "-L-aot=off");
        assertEquals(0, fromPath.exitCode(), fromPath.output());
        assertEquals("standalone application launched\n", fromPath.output());
    }

    @Test
    void assemblesToolServiceWithoutRuntimeOptions(@TempDir Path directory) throws Exception {
        Path source = sourceModule(directory, "com.example.commands");
        Files.writeString(source.resolve("module-info.java"),
                """
                module com.example.commands {
                    provides java.util.spi.ToolProvider with com.example.Probe;
                }
                """);
        Path packageDirectory = Files.createDirectories(source.resolve("com/example"));
        Files.writeString(packageDirectory.resolve("Probe.java"),
                """
                package com.example;
                public final class Probe implements java.util.spi.ToolProvider {
                    public String name() { return "probe"; }
                    public int run(java.io.PrintWriter out, java.io.PrintWriter err,
                                   String... arguments) { return 0; }
                }
                """);

        Result result = run(directory, "assemble", "--target-platform", "macos-aarch64", "--module-version", "1.0",
                "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        Path artifact = artifacts(directory).resolve("com.example.commands-osx-aarch_64.jmod");
        assertTrue(Files.isRegularFile(artifact));
        assertTrue(jmodEntries(artifact).contains("bin/probe"));
    }

    @Test
    void assemblesCompiledProviderThatShadowsABootModule(@TempDir Path directory) throws Exception {
        Path source = sourceModule(directory, "com.netflix.tools.jig");
        Files.writeString(source.resolve("module-info.java"),
                """
                module com.netflix.tools.jig {
                    provides java.util.spi.ToolProvider with com.netflix.tools.jig.Jig;
                }
                """);
        Path packageDirectory = Files.createDirectories(source.resolve("com/netflix/tools/jig"));
        Files.writeString(packageDirectory.resolve("Jig.java"),
                """
                package com.netflix.tools.jig;
                public final class Jig implements java.util.spi.ToolProvider {
                    public String name() { return "jig"; }
                    public int run(java.io.PrintWriter out, java.io.PrintWriter err,
                                   String... arguments) { return 0; }
                }
                """);

        Result result = run(directory, "assemble", "--target-platform", "macos-aarch64", "--module-version", "1.0",
                "artifacts");

        assertEquals(0, result.exitCode(), result.error());
        try (var paths = Files.walk(directory.resolve("artifacts"))) {
            assertTrue(paths.anyMatch(path -> path.getFileName()
                    .toString()
                    .equals("com.netflix.tools.jig-osx-aarch_64.jmod")));
        }
    }

    @Test
    void requiresAVersionAndDestination(@TempDir Path directory) throws Exception {
        sourceModule(directory, "com.example.library");

        Result missingVersion = run(directory, "assemble", "artifacts");
        Result missingDestination = run(directory, "assemble", "--module-version", "1.0");

        assertEquals(2, missingVersion.exitCode());
        assertTrue(missingVersion.error().contains("assemble requires --module-version"),
                missingVersion.error());
        assertEquals(2, missingDestination.exitCode());
        assertTrue(missingDestination.error().contains("assemble requires a destination directory"),
                missingDestination.error());
    }

    @Test
    void rejectsAnExistingDestination(@TempDir Path directory) throws Exception {
        sourceModule(directory, "com.example.library");
        Path destination = artifacts(directory);
        Files.createDirectories(destination);
        Path existing = Files.writeString(destination.resolve("existing"), "existing");

        Result result = run(directory, "assemble", "--module-version", "1.0", "artifacts");

        assertEquals(2, result.exitCode());
        assertTrue(result.error().contains("Assembly destination already exists: " + destination),
                result.error());
        assertEquals("existing", Files.readString(existing));
    }

    @Test
    void leavesNoArtifactsWhenOneModuleFailsCompilation(@TempDir Path directory) throws Exception {
        sourceModule(directory, "com.example.api");
        Path runtime = sourceModule(directory, "com.example.runtime");
        Path packageDirectory = runtime.resolve("com/example");
        Files.createDirectories(packageDirectory);
        Files.writeString(packageDirectory.resolve("Broken.java"), "this is not Java\n");

        Result result = run(directory, "assemble", "--module-version", "1.0", "artifacts");

        assertEquals(1, result.exitCode(), result.error());
        assertFalse(Files.exists(directory.resolve("artifacts")));
        try (var entries = Files.list(directory)) {
            assertFalse(entries.anyMatch(path -> path.getFileName()
                    .toString()
                    .startsWith(".ja-assemble-")));
        }
    }

    private Result run(Path workingDirectory, String... arguments) throws Exception {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        int exitCode;
        try (var out = new PrintStream(output);
             var err = new PrintStream(errors)) {
            var commandLine = JaInvocation.parse(workingDirectory, arguments);
            exitCode = new CommandRunner(ModuleLayer.boot()).run(commandLine, new ByteArrayInputStream(new byte[0]), out, err);
        } catch (ToolExecutionException e) {
            exitCode = 1;
        } catch (IllegalArgumentException | IllegalStateException e) {
            errors.writeBytes(("ja: " + e.getMessage() + "\n").getBytes(StandardCharsets.UTF_8));
            exitCode = 2;
        }
        return new Result(exitCode, output.toString(StandardCharsets.UTF_8), errors.toString(StandardCharsets.UTF_8));
    }

    private static Result process(Path directory, Map<String, String> environment, String... command)
            throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
        builder.environment().putAll(environment);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output, "");
    }

    private static String currentTarget() {
        String operatingSystem = System.getProperty("os.name").toLowerCase();
        String os = operatingSystem.contains("mac")
                ? "macos"
                : operatingSystem.contains("win") ? "windows" : "linux";
        String architecture = switch (System.getProperty("os.arch").toLowerCase()) {
            case "aarch64", "arm64" -> "aarch64";
            case "amd64", "x86_64" -> "x86_64";
            default -> throw new IllegalArgumentException("Unsupported test architecture: " + System.getProperty("os.arch"));
        };
        return os + "-" + architecture;
    }

    private static Path writeAutomaticJar(Path path, String moduleName) throws Exception {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Automatic-Module-Name", moduleName);
        try (var _ = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            return path;
        }
    }

    private static Path sourceModule(Path directory, String module) throws Exception {
        return moduleAt(directory.resolve("src")
                .resolve(module),
                module);
    }

    private static Path moduleAt(Path source, String module) throws Exception {
        Files.createDirectories(source);
        Files.writeString(source.resolve("module-info.java"), "module " + module + " {}\n");
        Files.writeString(source.resolve("module-info.hash"), "");
        return source;
    }

    private static Path artifacts(Path directory) {
        return directory.resolve("artifacts");
    }

    private static String entry(JarFile jar, String name) throws Exception {
        return new String(jar.getInputStream(jar.getJarEntry(name))
                             .readAllBytes(),
                StandardCharsets.UTF_8);
    }

    private static int zipUnixMode(Path archive, String expectedName) throws Exception {
        byte[] content = Files.readAllBytes(archive);
        int eocd = -1;
        for (int offset = content.length - 22; offset >= Math.max(0, content.length - 65_557); offset--) {
            if (littleEndianInt(content, offset) == 0x06054b50) {
                eocd = offset;
                break;
            }
        }
        assertTrue(eocd >= 0, "ZIP end record not found");
        int offset = littleEndianInt(content, eocd + 16);
        while (offset < eocd && littleEndianInt(content, offset) == 0x02014b50) {
            int nameLength = littleEndianShort(content, offset + 28);
            int extraLength = littleEndianShort(content, offset + 30);
            int commentLength = littleEndianShort(content, offset + 32);
            String name = new String(content, offset + 46, nameLength, StandardCharsets.UTF_8);
            if (name.equals(expectedName)) {
                assertEquals(3, Byte.toUnsignedInt(content[offset + 5]), "ZIP entry is not marked as Unix");
                return littleEndianInt(content, offset + 38) >>> 16;
            }
            offset += 46 + nameLength + extraLength + commentLength;
        }
        throw new AssertionError("ZIP entry not found: " + expectedName);
    }

    private static int littleEndianShort(byte[] content, int offset) {
        return Byte.toUnsignedInt(content[offset]) | Byte.toUnsignedInt(content[offset + 1]) << 8;
    }

    private static int littleEndianInt(byte[] content, int offset) {
        return littleEndianShort(content, offset) | littleEndianShort(content, offset + 2) << 16;
    }

    private static String jmodEntries(Path jmod) throws Exception {
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "jmod")
                .toString(),
                        "list", jmod.toString())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream()
                .readAllBytes(),
                        StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }

    private record Result(int exitCode, String output, String error) {}

    private static ToolProvider tool(String name, Operation operation) {
        return new ToolProvider() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public int run(PrintWriter out, PrintWriter err, String... arguments) {
                try {
                    return operation.run(out, List.of(arguments));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };
    }

    @FunctionalInterface
    private interface Operation {
        int run(PrintWriter output, List<String> arguments) throws Exception;
    }
}
