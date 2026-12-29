package it.unimib.datai.nanofaas.gradle;

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE;

/**
 * Flat and nested module layouts. The k8s backend lives either at {@code platform/modules/k8s-deployment-provider}
 * (flat) or at {@code platform/modules/deployment-provider/k8s} (nested, directory name differs from its ID).
 */
class ModuleLayoutTest {

    private static final String FLAT = "k8s-deployment-provider";
    private static final String NESTED = "deployment-provider/k8s";
    private static final String OUTPUT = "platform/control-plane/build/generated/openapi/META-INF/resources/openapi.yaml";

    @TempDir
    Path projectDir;

    @ParameterizedTest
    @ValueSource(strings = {FLAT, NESTED})
    void includesOnlyDescriptorProjectsUnderTheirHistoricalPaths(String k8sDir) throws IOException {
        writeFixture(k8sDir);

        String output = run("printProjects").getOutput();

        assertThat(modulePaths(output)).containsExactly(
                ":control-plane-modules -> platform/modules",
                ":control-plane-modules:container-deployment-provider -> platform/modules/deployment-provider/container",
                ":control-plane-modules:k8s-deployment-provider -> platform/modules/" + k8sDir,
                ":control-plane-modules:sync-queue -> platform/modules/sync-queue");
        assertThat(output)
                .contains("project :sync-queue-api -> platform/modules/sync-queue/api")
                .contains("project :execution-runtime -> platform/modules/execution-runtime")
                .contains("project :execution-runtime-api -> platform/modules/execution-runtime/api")
                .contains("project :deployment-provider-api -> platform/modules/deployment-provider/api")
                .doesNotContain("spurious");
    }

    @ParameterizedTest
    @ValueSource(strings = {FLAT, NESTED})
    void selectsByDescriptorId(String k8sDir) throws IOException {
        writeFixture(k8sDir);

        assertThat(run("printSelection").getOutput()).contains("modules=[k8s-deployment-provider, sync-queue]");
        assertThat(run("printSelection", "-PcontrolPlaneModules=none").getOutput()).contains("modules=[]");
        assertThat(run("printSelection", "-PcontrolPlaneModules=all").getOutput())
                .contains("modules=[k8s-deployment-provider, sync-queue]")
                .contains("Skipping control-plane module 'container-deployment-provider': "
                        + "conflicts with default-enabled module 'k8s-deployment-provider'");
        assertThat(run("printSelection", "-PcontrolPlaneModules=sync-queue,container-deployment-provider").getOutput())
                .contains("modules=[container-deployment-provider, sync-queue]");
        assertThat(fails("help", "-PcontrolPlaneModules=k8s-deployment-provider,container-deployment-provider,sync-queue"))
                .contains("Invalid module constraints: modules '").contains("' conflict");
    }

    @ParameterizedTest
    @ValueSource(strings = {FLAT, NESTED})
    void rejectsSelectorsNamingDirectoriesInsteadOfIds(String k8sDir) throws IOException {
        writeFixture(k8sDir);

        for (String selector : List.of("k8s", "container", "deployment-provider", "api", "execution-runtime",
                "spurious-api")) {
            assertThat(fails("help", "-PcontrolPlaneModules=" + selector))
                    .contains("Unknown control-plane module(s): [" + selector + "]");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {FLAT, NESTED})
    void recipesNameTheBackendById(String k8sDir) throws IOException {
        writeFixture(k8sDir);
        write("recipe.yaml", "schemaVersion: 3\nname: demo\n"
                + "controlPlane: {modules: [sync-queue, k8s-deployment-provider], build: {mode: jvm}}\n");

        if (NESTED.equals(k8sDir)) {
            assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                    .contains("controlPlane.modules: Unknown control-plane module(s): [k8s-deployment-provider]")
                    .contains("platform/modules/k8s-deployment-provider/module.properties");
        } else {
            assertThat(run("printSelection", "validateRecipe", "-Precipe=recipe.yaml").getOutput())
                    .contains("modules=[k8s-deployment-provider, sync-queue]")
                    .contains("Control-plane modules: k8s-deployment-provider, sync-queue");
        }

        write("recipe.yaml", "schemaVersion: 3\nname: demo\n"
                + "controlPlane: {modules: [k8s], build: {mode: jvm}}\n");
        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("controlPlane.modules: Unknown control-plane module(s): [k8s]");
    }

    @ParameterizedTest
    @ValueSource(strings = {FLAT, NESTED})
    void moduleProjectPluginResolvesDescriptorAndDependenciesById(String k8sDir) throws IOException {
        writeFixture(k8sDir);
        String printer = """
                plugins { id 'java-library' }
                tasks.register('printModuleDependencies') {
                    doLast {
                        ['implementation', 'compileOnly'].each { name ->
                            println project.path + ' ' + name + '=' + configurations.named(name).get().dependencies.collect { it.path }
                        }
                    }
                }
                """;
        write("platform/modules/" + k8sDir + "/build.gradle", printer);
        write("platform/modules/sync-queue/build.gradle", printer);
        write("platform/modules/sync-queue/module.properties",
                descriptor("sync-queue", true, "", "k8s-deployment-provider", ""));

        assertThat(run("printModuleDependencies", "-PcontrolPlaneModules=k8s-deployment-provider,sync-queue").getOutput())
                .contains(":control-plane-modules:k8s-deployment-provider implementation=[:control-plane-modules:sync-queue]")
                .contains(":control-plane-modules:k8s-deployment-provider compileOnly=[]")
                .contains(":control-plane-modules:sync-queue implementation=[]")
                .contains(":control-plane-modules:sync-queue compileOnly=[:control-plane-modules:k8s-deployment-provider]");
    }

    @ParameterizedTest
    @ValueSource(strings = {FLAT, NESTED})
    void composesFragmentsFromDiscoveredDirectories(String k8sDir) throws IOException {
        writeFixture(k8sDir);

        assertThat(run(":control-plane:processResources", "-PcontrolPlaneModules=k8s-deployment-provider,sync-queue")
                .task(":control-plane:composeControlPlaneOpenApi").getOutcome()).isEqualTo(SUCCESS);
        assertThat(projectDir.resolve(OUTPUT)).content().contains("/k8s-backend-v1").contains("/sync");

        run(":control-plane:processResources", "-PcontrolPlaneModules=sync-queue");
        assertThat(projectDir.resolve(OUTPUT)).content().contains("/sync").doesNotContain("/k8s-backend");

        // container-deployment-provider has no fragment: it is skipped, as before.
        run(":control-plane:processResources", "-PcontrolPlaneModules=container-deployment-provider,sync-queue");
        assertThat(projectDir.resolve(OUTPUT)).content().contains("/sync").doesNotContain("/k8s-backend");

        String both = "-PcontrolPlaneModules=k8s-deployment-provider,sync-queue";
        run(":control-plane:processResources", both);
        assertThat(run(":control-plane:processResources", both)
                .task(":control-plane:composeControlPlaneOpenApi").getOutcome()).isEqualTo(UP_TO_DATE);
        writeFragment(k8sDir, "k8s-deployment-provider", "/k8s-backend-v2");
        assertThat(run(":control-plane:processResources", both)
                .task(":control-plane:composeControlPlaneOpenApi").getOutcome()).isEqualTo(SUCCESS);
        assertThat(projectDir.resolve(OUTPUT)).content().contains("/k8s-backend-v2").doesNotContain("/k8s-backend-v1");
    }

    @Test
    void ignoresSymbolicLinks() throws IOException {
        writeFixture(NESTED);
        Files.createSymbolicLink(projectDir.resolve("platform/modules/alias"),
                projectDir.resolve("platform/modules/deployment-provider"));

        assertThat(run("printSelection", "-PcontrolPlaneModules=all").getOutput())
                .contains("modules=[k8s-deployment-provider, sync-queue]");
    }

    @Test
    void rejectsDuplicateIdsNamingBothDirectories() throws IOException {
        writeFixture(NESTED);
        writeModule("k8s-deployment-provider", "k8s-deployment-provider", false, "", "", "");

        assertThat(fails("help", "-PcontrolPlaneModules=none"))
                .contains("Duplicate control-plane module id 'k8s-deployment-provider'")
                .contains("platform/modules/deployment-provider/k8s")
                .contains("platform/modules/k8s-deployment-provider");
    }

    @Test
    void rejectsInvalidDescriptorNamingItsPath() throws IOException {
        writeFixture(NESTED);
        write("platform/modules/deployment-provider/broken/build.gradle", "");
        write("platform/modules/deployment-provider/broken/module.properties", "schemaVersion=1\nid=\n");

        assertThat(fails("help", "-PcontrolPlaneModules=none"))
                .contains("platform/modules/deployment-provider/broken/module.properties")
                .contains("missing or blank id");
    }

    @Test
    void rejectsIdsThatAreNotASingleModuleIdentifier() throws IOException {
        writeFixture(NESTED);
        for (String id : List.of("a,b", "deployment-provider/k8s", "x:y", "Upper", "all", "none")) {
            writeModule("deployment-provider/odd", id, false, "", "", "");

            assertThat(fails("help", "-PcontrolPlaneModules=none"))
                    .contains("platform/modules/deployment-provider/odd/module.properties")
                    .contains("'" + id + "' is not a single module identifier");
        }
    }

    @Test
    void ignoresLinkedDescriptorBesideBuildFile() throws IOException {
        writeFixture(NESTED);
        write("platform/modules/alias/build.gradle", "");
        Files.createSymbolicLink(projectDir.resolve("platform/modules/alias/module.properties"),
                projectDir.resolve("platform/modules/sync-queue/module.properties"));

        assertThat(modulePaths(run("printProjects").getOutput()))
                .noneMatch(path -> path.endsWith(" -> platform/modules/alias"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"build.gradle", "build.gradle.kts"})
    void rejectsDescriptorWhenOnlyBuildScriptIsALink(String buildFile) throws IOException {
        writeFixture(NESTED);
        write("platform/modules/alias/module.properties", descriptor("alias", true, "", "", ""));
        Files.createSymbolicLink(projectDir.resolve("platform/modules/alias/" + buildFile),
                projectDir.resolve("platform/modules/sync-queue/build.gradle"));

        assertThat(fails("help")).contains("platform/modules/alias/module.properties",
                "has no build.gradle or build.gradle.kts beside it");
    }

    @Test
    void usesRegularKotlinScriptWhenGroovyScriptIsALink() throws IOException {
        writeFixture(NESTED);
        write("platform/modules/mixed/module.properties", descriptor("mixed", true, "", "", ""));
        write("platform/modules/mixed/build.gradle.kts", "tasks.register(\"regularKotlinScript\") {}");
        Files.createSymbolicLink(projectDir.resolve("platform/modules/mixed/build.gradle"),
                projectDir.resolve("platform/modules/sync-queue/build.gradle"));

        assertThat(run(":control-plane-modules:mixed:regularKotlinScript")
                .task(":control-plane-modules:mixed:regularKotlinScript")).isNotNull();
    }

    @Test
    void rejectsDescriptorWithoutBuildFile() throws IOException {
        writeFixture(NESTED);
        write("platform/modules/deployment-provider/orphan/module.properties",
                descriptor("orphan", false, "", "", ""));

        assertThat(fails("help", "-PcontrolPlaneModules=none"))
                .contains("platform/modules/deployment-provider/orphan/module.properties")
                .contains("build.gradle or build.gradle.kts");
    }

    /**
     * A mixed layout: an ordinary module with its {@code api/}, a structural project with its {@code api/}
     * (no descriptors), a container directory with a shared API and two backends, and spurious descriptors in
     * places discovery must not visit.
     */
    private void writeFixture(String k8sDir) throws IOException {
        Files.writeString(projectDir.resolve("gradle.properties"), "nanofaasRole=java\n");
        write("settings.gradle", """
                plugins { id 'io.github.nanofaas.build' }
                include('control-plane'); project(':control-plane').projectDir = file('platform/control-plane')
                include('execution-runtime'); project(':execution-runtime').projectDir = file('platform/modules/execution-runtime')
                include('execution-runtime-api'); project(':execution-runtime-api').projectDir = file('platform/modules/execution-runtime/api')
                include('deployment-provider-api'); project(':deployment-provider-api').projectDir = file('platform/modules/deployment-provider/api')
                include('sync-queue-api'); project(':sync-queue-api').projectDir = file('platform/modules/sync-queue/api')
                """);
        write("build.gradle", """
                tasks.register('printSelection') { doLast { println "modules=${gradle.ext.nanofaasSelectedControlPlaneModules}" } }
                tasks.register('printProjects') {
                    doLast {
                        allprojects.each { println "project ${it.path} -> ${rootDir.toPath().relativize(it.projectDir.toPath())}" }
                    }
                }
                """);
        write("platform/control-plane/core/http/api/openapi/core.yaml", """
                openapi: 3.0.3
                info:
                  title: Core
                  version: "1"
                paths: {}
                components: {}
                """);
        write("platform/control-plane/build.gradle", "plugins { id 'java' }\ntasks.register('bootJar', Jar)\n");

        writeModule("sync-queue", "sync-queue", true, "", "", "");
        writeFragment("sync-queue", "sync-queue", "/sync");
        write("platform/modules/sync-queue/api/build.gradle", "");
        writeSpurious("platform/modules/sync-queue/api", "spurious-api");
        writeSpurious("platform/modules/sync-queue/src/test/resources/fixture", "spurious-fixture");
        writeSpurious("platform/modules/sync-queue/build/tmp", "spurious-build");

        write("platform/modules/execution-runtime/build.gradle", "");
        write("platform/modules/execution-runtime/api/build.gradle", "");

        write("platform/modules/deployment-provider/README.md", "Deployment providers\n");
        write("platform/modules/deployment-provider/api/build.gradle", "");
        writeModule(k8sDir, "k8s-deployment-provider", true, "sync-queue", "", "container-deployment-provider");
        writeFragment(k8sDir, "k8s-deployment-provider", "/k8s-backend-v1");
        writeSpurious("platform/modules/" + k8sDir + "/src/test/resources/fixture", "spurious-k8s-fixture");
        writeModule("deployment-provider/container", "container-deployment-provider", false, "", "",
                "k8s-deployment-provider");

        // Outputs and caches of the :control-plane-modules project itself sit in a container directory.
        writeSpurious("platform/modules/build/stale", "spurious-stale");
        writeSpurious("platform/modules/.gradle/cache", "spurious-cache");
        writeSpurious("platform/modules/deployment-provider/src/test/resources/fixture", "spurious-container-fixture");
    }

    @Test
    void swappingTwoFragmentContentsInvalidatesComposition() throws IOException {
        writeFixture(NESTED);
        Path k8s = projectDir.resolve("platform/modules/" + NESTED + "/openapi.yaml");
        Path sync = projectDir.resolve("platform/modules/sync-queue/openapi.yaml");
        String task = ":control-plane:composeControlPlaneOpenApi";
        run(task);
        String before = Files.readString(projectDir.resolve(OUTPUT));
        String k8sContents = Files.readString(k8s);
        Files.writeString(k8s, Files.readString(sync));
        Files.writeString(sync, k8sContents);

        assertThat(run(task).task(task).getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.readString(projectDir.resolve(OUTPUT))).isNotEqualTo(before);
    }

    @Test
    void manuallyConfiguredFlatTaskSelectsFragmentsById() throws IOException {
        writeFixture(FLAT);
        write("platform/control-plane/build.gradle", """
                plugins { id 'java' }
                tasks.register('bootJar', Jar)
                tasks.register('customOpenApi', it.unimib.datai.nanofaas.gradle.ComposeOpenApiTask) {
                    coreDocument = rootProject.file('platform/control-plane/core/http/api/openapi/core.yaml')
                    fragments.from(rootProject.file('platform/modules/k8s-deployment-provider/openapi.yaml'),
                                   rootProject.file('platform/modules/sync-queue/openapi.yaml'))
                    moduleIds.set(['sync-queue'])
                    outputFile = layout.buildDirectory.file('flat.yaml')
                }
                """);

        run(":control-plane:customOpenApi");
        assertThat(projectDir.resolve("platform/control-plane/build/flat.yaml")).content()
                .contains("/sync").doesNotContain("/k8s-backend");
    }

    private void writeModule(String directory, String id, boolean defaultEnabled, String strong, String weak,
                             String conflicts) throws IOException {
        write("platform/modules/" + directory + "/build.gradle", "");
        write("platform/modules/" + directory + "/module.properties",
                descriptor(id, defaultEnabled, strong, weak, conflicts));
    }

    private void writeSpurious(String directory, String id) throws IOException {
        write(directory + "/build.gradle", "");
        write(directory + "/module.properties", descriptor(id, true, "", "", ""));
    }

    private void writeFragment(String directory, String id, String path) throws IOException {
        write("platform/modules/" + directory + "/openapi.yaml", """
                paths:
                  %s:
                    get:
                      operationId: %sRoute
                      responses:
                        "200":
                          description: ok
                """.formatted(path, id.replace("-", "")));
    }

    private static String descriptor(String id, boolean defaultEnabled, String strong, String weak, String conflicts) {
        return "schemaVersion=1\nid=" + id + "\ndefaultEnabled=" + defaultEnabled + "\nrequires.strong=" + strong
                + "\nrequires.weak=" + weak + "\nrequires.oneOf=\nconflicts=" + conflicts + "\n";
    }

    private static List<String> modulePaths(String output) {
        return output.lines().map(String::strip)
                .filter(Pattern.compile("^project :control-plane-modules\\b").asPredicate())
                .map(line -> line.substring("project ".length()))
                .sorted().toList();
    }

    private void write(String relative, String content) throws IOException {
        Path file = projectDir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private BuildResult run(String... arguments) {
        return runner(arguments).build();
    }

    private String fails(String... arguments) {
        return runner(arguments).buildAndFail().getOutput();
    }

    private GradleRunner runner(String... arguments) {
        return GradleRunner.create()
                .withProjectDir(projectDir.toFile())
                .withArguments(arguments)
                .withPluginClasspath()
                .withEnvironment(Map.of())
                .forwardOutput();
    }
}
