package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RecipePluginTest {

    private static final String HEADER = "schemaVersion: 1\nname: demo\n";

    // TestKit runs fake Docker and Cargo with an isolated PATH.
    private static final String SCRIPT_HEADER = """
                #!/bin/sh
                if ! command -v sha256sum >/dev/null 2>&1; then
                  sha256sum() { shasum -a 256 "$@"; }
                fi
                """;

    @TempDir
    Path projectDir;

    @TempDir
    Path outsideDir;

    @BeforeEach
    void writeFixture() throws IOException {
        // Gradle resolves symlinks in project paths (notably /var on macOS).
        projectDir = projectDir.toRealPath();
        // These fake image builders model a Linux host. Individual tests can override it with -D.
        write("gradle.properties", "systemProp.os.name=Linux\n");
        write("settings.gradle", """
                plugins { id 'io.github.nanofaas.build' }
                include ':control-plane', ':sdks:java', ':sdks:java-lite', ':nanofaas-cli'
                include ':functions:java:word-stats', ':functions:java:word-stats-lite', ':functions:java:jvm-only', ':services:java:warm-echo'
                project(':control-plane').projectDir = file('platform/control-plane')
                project(':nanofaas-cli').projectDir = file('clients/cli')
                """);
        write("build.gradle", """
                tasks.register('clean', Delete) { delete layout.buildDirectory }
                tasks.register('printNative') { doLast { println "native=${gradle.ext.nanofaasNativeBuildRequested}" } }
                tasks.register('printSelection') { doLast { println "modules=${gradle.ext.nanofaasSelectedControlPlaneModules}" } }
                allprojects {
                    tasks.register('printRecipeProps') {
                        doLast {
                            def keys = ['nativeOptimization', 'nativeGc', 'nativeMonitoring', 'nanofaasBuildVariant',
                                        'nanofaasBuildOptimization', 'nanofaasRecipeBuildMode', 'nanofaasAotConfig']
                            println "props ${project.path} " + keys.collect { "${it}=${project.findProperty(it)}" }.join(' ')
                        }
                    }
                }
                """);
        // Fake build tasks produce real outputs and leave a marker, so tests can prove what did (not) run.
        write("marker.gradle", """
                ext.mark = { String name ->
                    def file = rootProject.file("markers/${project.name}-${name}")
                    file.parentFile.mkdirs(); file.text = 'ran'
                }
                ext.fakeBootJar = { String fileName -> tasks.register('bootJar', Jar) {
                    archiveFileName = fileName
                    destinationDirectory = layout.buildDirectory.dir('libs')
                    from(rootProject.file('marker.gradle'))
                    doLast { mark('bootJar') }
                } }
                ext.fakeNative = { String binary -> tasks.register('nativeCompile') {
                    ext.outputFile = layout.buildDirectory.file("native/nativeCompile/${binary}")
                    outputs.dir(layout.buildDirectory.dir('native/nativeCompile'))
                    doLast {
                        def file = outputFile.get().asFile
                        file.parentFile.mkdirs(); file.text = '#!/bin/sh\\n'; file.setExecutable(true)
                        new File(file.parentFile, 'unrelated.txt').text = 'not staged'
                        mark('nativeCompile')
                    }
                } }
                """);
        write("clients/cli/build.gradle", """
                plugins { id 'base' }
                tasks.register('distZip') {
                    def archive = layout.buildDirectory.file('distributions/nanofaas-cli.zip')
                    outputs.file(archive)
                    doLast { archive.get().asFile.parentFile.mkdirs(); archive.get().asFile.text = 'cli' }
                }
                """);
        write("platform/control-plane/build.gradle", """
                plugins { id 'java' }
                apply from: rootProject.file('marker.gradle')
                fakeBootJar('app.jar'); fakeNative('control-plane')
                """);
        write("deploy/recipes/Dockerfile.jvm", "FROM scratch\n");
        write("deploy/recipes/Dockerfile.native", "FROM scratch\n");
        write("bin/docker", SCRIPT_HEADER + """
                log=%s
                { printf '%%s\\n' "$@"; echo '--'; } >> "$log/docker.log"
                if [ -f "$log/fail-$1" ]; then echo "fake docker $1 failed" >&2; exit 1; fi
                if [ -f "$log/fail-buildx-$2" ]; then echo "fake buildx $2 failed" >&2; exit 1; fi
                if [ "$1" = buildx ] && [ "$2" = inspect ]; then
                  echo "Name: fake"
                  # Like buildx: an inactive builder lists no platforms until --bootstrap starts it.
                  case " $* " in *" --bootstrap "*) ;; *) echo "Status: inactive"; exit 0 ;; esac
                  cat "$log/builder-platforms" 2>/dev/null || echo "Platforms: linux/arm64, linux/amd64*"
                fi
                if [ "$1" = buildx ] && [ "$2" = build ]; then
                  prev=""; meta=""; ref=""; plats=""; prov=""
                  for a in "$@"; do
                    case "$prev" in --metadata-file) meta="$a" ;; -t) ref="$a" ;; --platform) plats="$a" ;; esac
                    case "$a" in --provenance=*) prov="${a#--provenance=}" ;; esac
                    prev="$a"
                  done
                  if [ -n "$meta" ]; then
                    n=$(grep -c '^--push$' "$log/docker.log")
                    if [ -f "$log/fail-push-$n" ]; then echo "fake push $n failed" >&2; exit 1; fi
                    d="sha256:$(printf 'index-%%s' "$ref" | sha256sum | cut -c1-64)"
                    [ -f "$log/no-digest" ] || printf '{"containerimage.digest": "%%s"}\\n' "$d" > "$meta"
                    [ -f "$log/remove-metadata" ] && rm -f "$meta"
                    raw="$log/raw-$d"
                    if [ "$prov" = false ] && [ "${plats#*,}" = "$plats" ]; then
                      printf '{"schemaVersion": 2, "config": {"digest": "%%s"}}\\n' "$d" > "$raw"
                    else
                      printf '{"manifests": [' > "$raw"
                      sep=""
                      for p in $(echo "$plats" | tr ',' ' '); do
                        [ -f "$log/drop-$(echo "$p" | tr / -)" ] && continue
                        m="sha256:$(printf '%%s@%%s' "$ref" "$p" | sha256sum | cut -c1-64)"
                        printf '%%s{"digest": "%%s", "platform": {"os": "%%s", "architecture": "%%s"}}' \\
                          "$sep" "$m" "${p%%/*}" "${p#*/}" >> "$raw"
                        sep=","
                      done
                      if [ "$prov" = mode=max ]; then
                        printf '%%s{"digest": "sha256:%%s", "annotations": {"vnd.docker.reference.type": "attestation-manifest"}, "platform": {"os": "unknown", "architecture": "unknown"}}' \\
                          "$sep" "$(printf 'att-%%s' "$ref" | sha256sum | cut -c1-64)" >> "$raw"
                      fi
                      echo ']}' >> "$raw"
                    fi
                  fi
                fi
                if [ "$1" = buildx ] && [ "$2" = imagetools ]; then cat "$log/raw-${4##*@}"; fi
                if [ "$1" = build ]; then
                  prev=""
                  for a in "$@"; do
                    if [ "$prev" = --output ]; then
                      d="${a#type=local,dest=}"; mkdir -p "$d"; printf '#!/bin/sh\\n' > "$d/application"; chmod +x "$d/application"
                    fi
                    prev="$a"
                  done
                fi
                if [ "$1" = push ]; then
                  n=$(grep -c '^push$' "$log/docker.log")
                  if [ -f "$log/fail-push-$n" ]; then echo "fake push $n failed" >&2; exit 1; fi
                  echo "The push refers to repository [${2%%:*}]"
                  [ -f "$log/no-digest" ] || echo "${2##*:}: digest: sha256:$(printf %%s "$2" | sha256sum | cut -c1-64) size: 528"
                fi
                if [ "$1" = image ] && [ "$4" = '{{.Id}}' ]; then
                  [ -f "$log/fail-inspect-id" ] && { echo "fake inspect failed" >&2; exit 1; }
                  echo "sha256:$(printf 'id-%%s' "$5" | sha256sum | cut -c1-64)"; exit 0
                fi
                if [ "$1" = image ]; then cat "$log/repo-digests" 2>/dev/null || echo '[]'; fi
                """.formatted(projectDir));
        projectDir.resolve("bin/docker").toFile().setExecutable(true);
        write("sdks/java/build.gradle", "plugins { id 'java' }\n");
        write("sdks/java-lite/build.gradle", "plugins { id 'java' }\n");
        writeJavaFunction("word-stats", ":sdks:java", "fakeBootJar('word-stats.jar'); fakeNative('word-stats')");
        write("functions/java/word-stats-lite/build.gradle", """
                plugins { id 'java'; id 'application' }
                apply from: rootProject.file('marker.gradle')
                dependencies { implementation project(':sdks:java-lite') }
                application { mainClass = 'demo.WordStatsLite' }
                fakeNative('word-stats-lite')
                """);
        writeJavaFunction("jvm-only", ":sdks:java", "fakeBootJar('jvm-only.jar')");
        write("services/java/warm-echo/build.gradle", """
                plugins { id 'java' }
                apply from: rootProject.file('marker.gradle')
                dependencies { implementation project(':sdks:java') }
                fakeBootJar('warm-echo.jar'); fakeNative('warm-echo')
                """);
        write("runtimes/watchdog/Dockerfile", "FROM scratch\n");
        write("functions/bash/word-stats/Dockerfile", "FROM scratch\n");
        write("functions/python/word-stats/Dockerfile", "FROM scratch\n");
        write("functions/go/qr-code/Dockerfile", "FROM scratch\n");
        write("functions/rust/word-stats/Dockerfile", "FROM scratch\n");
        Files.createDirectories(projectDir.resolve("functions/javascript/no-dockerfile"));
    }

    @Test
    void assemblesCliWithoutTouchingFullRecipeOutputsAndReportsModulesAndSize() throws IOException {
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: jvm}}\n");

        run("assembleRecipeCli", "-Precipe=recipe.yaml");

        Path cli = projectDir.resolve("build/recipe-cli/demo");
        assertThat(cli.resolve("nanofaas-cli.zip")).hasContent("cli");
        assertThat(cli.resolve("distribution.json")).exists();
        JsonNode report = new ObjectMapper().readTree(cli.resolve("distribution.json").toFile());
        assertThat(report.path("modules")).isEmpty();
        assertThat(report.at("/components/0/sizeBytes").asLong()).isEqualTo(3);
        assertThat(projectDir.resolve("markers")).doesNotExist();
        assertThat(projectDir.resolve("build/recipes/demo")).doesNotExist();
        run("assembleRecipeCli", "-Precipe=recipe.yaml");
    }

    @Test
    void cliOnlyAssemblyAcceptsHostNativeRecipeComponentsWithoutBuildingThem() throws IOException {
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: jvm}}\n"
                + "functions: [{name: word-stats, sdk: java, build: {mode: native}, container: {image: ws}}]\n");

        BuildResult result = run("clean", "assembleRecipeCli", "-Precipe=recipe.yaml", "-Dos.name=Mac OS X");
        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml", "-Dos.name=Mac OS X"))
                .contains("a native image needs a Linux host");

        assertThat(result.getOutput()).contains("BUILD SUCCESSFUL");
        assertThat(projectDir.resolve("markers")).doesNotExist();
        assertThat(projectDir.resolve("build/recipe-cli/demo/nanofaas-cli.zip")).hasContent("cli");
    }

    private static final String V3_HEADER = "schemaVersion: 3\nname: demo\n";

    @Test
    void functionsRoleValidatesARecipeWithoutServer() throws Exception {
        Map<String, String> env = Map.of("PATH", System.getenv("PATH"));
        write("catalog.yaml", """
                schemaVersion: 1
                version: 1.0.0
                sdkRange: '[1.0.0,2.0.0)'
                entries:
                  word-stats: {path: catalog/word-stats}
                  unavailable: {path: does-not-exist}
                """);
        write("catalog/word-stats/function.yaml", "schemaVersion: 1\nname: word-stats\ndescription: Count words\n");
        write("sdk/sdk.yaml", "schemaVersion: 1\nid: python\nruntime: python\nversion: 1.1.0\ntemplates: templates\n");
        write("sdk/templates/hello", "template");
        git("-C", "sdk", "init", "-q");
        git("-C", "sdk", "add", ".");
        git("-C", "sdk", "-c", "user.name=test", "-c", "user.email=t@example.org", "commit", "-qm", "SDK");
        String url = projectDir.resolve("sdk").toUri().toString().replaceFirst("/$", "");
        String rev = new String(new ProcessBuilder("git", "-C", projectDir.resolve("sdk").toString(),
                "rev-parse", "HEAD").start().getInputStream().readAllBytes()).strip();
        String python = "catalog/word-stats/python/";
        write(python + "pyproject.toml", """
                [project]
                dependencies = ["nanofaas-sdk"]
                [tool.uv.sources]
                nanofaas-sdk = {git = "%s", rev = "%s"}
                """.formatted(url, rev));
        write(python + "uv.lock", """
                [[package]]
                name = "nanofaas-sdk"
                version = "1.1.0"
                source = { git = "%s?rev=%s#%s" }
                """.formatted(url, rev, rev));
        write(python + "Dockerfile", "FROM scratch\n");
        String digest = sha256(projectDir.resolve(python + "uv.lock"));
        multirepoRecipe("functions-only.yaml");
        Files.writeString(projectDir.resolve("recipe.yaml"), Files.readString(projectDir.resolve("recipe.yaml"))
                + "    sdkSource: {id: python, git: '" + url + "', rev: '" + rev + "', version: 1.1.0}\n");
        assertThat(runner("validateRecipe", "-PnanofaasRole=functions", "-Precipe=recipe.yaml").withEnvironment(env).build().getOutput())
                .contains("word-stats").doesNotContain("Control-plane modules:");
        assertThat(projectDir.resolve("markers")).doesNotExist();
        assertThat(projectDir.resolve("docker.log")).doesNotExist();
        assertThat(runner("tasks", "--all", "-PnanofaasRole=functions", "-Precipe=recipe.yaml").withEnvironment(env).build().getOutput())
                .doesNotContain("assembleRecipeCli");
        runner("assembleRecipe", "-PnanofaasRole=functions", "-Precipe=recipe.yaml", docker()).withEnvironment(env).build();
        assertThat(report().at("/components/0/sdkSource/revision").asText()).isEqualTo(rev);
        assertThat(report().at("/components/0/files").isArray()).isTrue();
        assertThat(report().at("/components/0/artifact").isNull()).isTrue();
        assertThat(sha256(projectDir.resolve(python + "uv.lock"))).isEqualTo(digest);
        assertThat(runner("publishRecipe", "-PnanofaasRole=functions", "-Precipe=recipe.yaml", docker()).withEnvironment(env).buildAndFail().getOutput())
                .contains("local");
        assertThat(dockerCalls()).noneMatch(call -> call.contains("push"));
    }

    @Test
    void mixedV3RequiresThePlatformEvenWithoutAnExplicitRole() throws IOException {
        multirepoRecipe("mixed.yaml");
        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml")).contains("platform", "./gradlew assembleRecipe");
    }

    @Test
    void functionsOverrideUsesTheSelectedCheckoutEvenWithABom() throws IOException {
        write("catalog.yaml", """
                schemaVersion: 1
                version: 1.0.0
                sdkRange: '[1.0.0,2.0.0)'
                entries:
                  worker: {kind: service, path: worker}
                """);
        write("worker/function.yaml", "schemaVersion: 1\nname: worker\ndescription: Background worker\nkind: service\n");
        write("worker/dockerfile/Dockerfile", "FROM scratch\n");
        write("bom.yaml", "schemaVersion: 1\nversion: 0.1.0\npluginVersion: "
                + System.getProperty("nanofaas.test.pluginVersion") + "\nprofiles: {}\nimages: {}\nsources:\n  functions: {git: 'file:///missing', rev: '"
                + "f".repeat(40) + "', version: '1.0.0'}\n");
        recipe(V3_HEADER + "services: [{name: worker, sdk: dockerfile, container: {image: worker}}]\n");
        var result = runner("validateRecipe", "-PnanofaasRole=functions", "-Precipe=recipe.yaml",
                "-PnanofaasFunctionsDir=.", "-PnanofaasBom=bom.yaml")
                .withEnvironment(Map.of("PATH", System.getenv("PATH"))).build();
        assertThat(result.getOutput()).contains("worker/dockerfile");
    }

    @Test
    void v3NeverSubstitutesACachedDigestForMissingPushEvidence() throws IOException {
        recipe(PUBLISH_CP_ONLY.replace(HEADER, V3_HEADER));
        Files.writeString(projectDir.resolve("no-digest"), "");
        Files.writeString(projectDir.resolve("repo-digests"), "[\"registry.example:5000/team/control-plane@sha256:"
                + "d".repeat(64) + "\"]\n");
        assertThat(fails("publishRecipe", "-Precipe=recipe.yaml", "-PnanofaasRole=java", docker()))
                .contains("published-unverified");
        assertThat(report().at("/components/0/image/digest").isNull()).isTrue();
    }

    @Test
    void componentRolesRejectRecipesBeyondTheirCapabilitiesBeforeSelectingAnything() throws IOException {
        multirepoRecipe("mixed.yaml");
        for (String role : List.of("java", "rust", "functions", "sdks")) {
            assertThat(fails("assembleRecipe", "-PnanofaasRole=" + role, "-Precipe=recipe.yaml"))
                    .contains("platform", "./gradlew assembleRecipe -Precipe=").doesNotContain("Unknown control-plane module");
        }
    }

    @Test
    void cliOnlyResolvesModulesWithoutRequiringFunctionOrServerBuildTasks() throws IOException {
        write("platform/control-plane/build.gradle", "");
        recipe(V3_HEADER + CP_JVM + "functions: [{name: absent, sdk: java, build: {mode: jvm}}]\n");
        run("clean", ":assembleRecipeCli", "-PnanofaasRole=java", "-Precipe=recipe.yaml");
        assertThat(projectDir.resolve("build/recipe-cli/demo/nanofaas-cli.zip")).hasContent("cli");
    }

    @Test
    void platformSettingsAcceptServerRecipesWithoutAnyJavaProjects() throws IOException {
        write("settings.gradle", "plugins { id 'io.github.nanofaas.build' }\n");
        recipe(V3_HEADER + "controlPlane: {modules: [external], build: {mode: jvm}}\n"
                + "cli: {build: {mode: jvm}}\n");
        assertThat(run("tasks", "--all", "-PnanofaasRole=platform", "-Precipe=recipe.yaml").getOutput())
                .contains("assembleRecipeCli", "assembleRecipe", "validateRecipe");
    }

    @Test
    void rustSettingsLeaveNativeRecipeToTheWrapper() throws IOException {
        write("gradle.properties", "nanofaasRole=rust\n");
        write("build.gradle", "tasks.register('assembleRecipeCli') { doLast { println 'native wrapper owns CLI' } }");
        recipe("kind: nanofaas-rust\nmodules: []\n");
        assertThat(run("assembleRecipeCli", "-Precipe=recipe.yaml").getOutput()).contains("native wrapper owns CLI");
    }

    @Test
    void taskVisibilityFollowsRepositoryRoleWithoutRecipe() {
        assertThat(run("tasks", "--all", "-PnanofaasRole=sdks").getOutput())
                .doesNotContain("validateRecipe", "assembleRecipe", "listRecipeFunctions");
        assertThat(run("tasks", "--all", "-PnanofaasRole=java").getOutput())
                .contains("validateRecipe", "assembleRecipe").doesNotContain("listRecipeFunctions");
        assertThat(run("tasks", "--all", "-PnanofaasRole=functions").getOutput())
                .contains("listRecipeFunctions", "validateRecipe").doesNotContain("assembleRecipeCli");
        assertThat(fails("tasks", "-PnanofaasRole=invalid")).contains("nanofaasRole", "invalid");
    }

    @Test
    void fullAssemblyIncludesOptInCliArtifactAndSize() throws IOException {
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: jvm}}\ncli: {build: {mode: jvm}}\n");

        run("assembleRecipe", "-Precipe=recipe.yaml");

        Path output = projectDir.resolve("build/recipes/demo");
        assertThat(output.resolve("cli/nanofaas-cli.zip")).hasContent("cli");
        JsonNode report = new ObjectMapper().readTree(output.resolve("distribution.json").toFile());
        assertThat(report.at("/components/1/kind").asText()).isEqualTo("cli");
        assertThat(RecipeOutput.validReport(report)).isTrue();
        assertThat(report.at("/components/1/sizeBytes").asLong()).isEqualTo(3);
        assertThat(report.at("/components/1/artifact").asText()).isEqualTo("cli/nanofaas-cli.zip");
        assertThat(report.at("/components/1/files/0/path").asText()).isEqualTo("cli/nanofaas-cli.zip");
        assertThat(report.at("/components/1/files/0/sha256").asText()).isEqualTo(sha256(output.resolve("cli/nanofaas-cli.zip")));
        assertThat(report.at("/components/0/source/local").isBoolean()).isTrue();
    }

    @Test
    void listsCatalogWithoutRecipe() {
        BuildResult result = run("listRecipeFunctions");

        assertThat(result.getOutput())
                .containsSubsequence(
                        "jvm-only", "java", "functions/java/jvm-only", "jvm",
                        "qr-code", "go", "functions/go/qr-code", "container",
                        "word-stats", "java", "functions/java/word-stats", "jvm, native",
                        "word-stats", "java-lite", "functions/java/word-stats-lite", "jvm, native",
                        "word-stats", "python", "functions/python/word-stats", "container",
                        "word-stats", "rust", "functions/rust/word-stats", "container")
                .doesNotContain("no-dockerfile")
                .doesNotContainPattern("word-stats-lite\\s+java\\s");
        assertThat(projectDir.resolve("markers")).doesNotExist();
    }

    @Test
    void validateRequiresRecipe() {
        BuildResult result = runner("validateRecipe").buildAndFail();

        assertThat(result.getOutput()).contains("validateRecipe requires -Precipe=<file>");
    }

    @Test
    void previewsTwoSdksOfTheSameFunctionWithoutBuilding() throws IOException {
        recipe(HEADER + """
                registry: {repository: registry.example:5000/team, tag: "1.0.0"}
                controlPlane: {modules: [], build: {mode: jvm}, container: {image: control-plane}}
                functions:
                  - {name: word-stats, sdk: java-lite, build: {mode: native}, container: {image: ws-lite}}
                  - {name: word-stats, sdk: python, container: {image: ws-python}}
                """);

        BuildResult result = run("validateRecipe", "-Precipe=recipe.yaml", "-PrecipeTag=1.0.1");

        assertThat(result.getOutput())
                .contains("Tag: 1.0.1")
                .contains("Control-plane modules: (core only)")
                .containsSubsequence("control-plane", "java", "jvm", ":control-plane:bootJar",
                        "control-plane/", "registry.example:5000/team/control-plane:1.0.1")
                .containsSubsequence("word-stats", "java-lite", "native", ":functions:java:word-stats-lite:nativeCompile",
                        "functions/java-lite/word-stats/", "registry.example:5000/team/ws-lite:1.0.1")
                .containsSubsequence("word-stats", "python", "container", "functions/python/word-stats/Dockerfile",
                        "registry.example:5000/team/ws-python:1.0.1");
        assertThat(projectDir.resolve("markers")).doesNotExist();
        assertThat(projectDir.resolve("build/recipes")).doesNotExist();
        assertThat(projectDir.resolve("docker.log")).doesNotExist();
    }

    @Test
    void previewUsesLocalReferencesWithoutRegistry() throws IOException {
        recipe(HEADER + """
                controlPlane: {modules: [], build: {mode: jvm}, container: {image: control-plane}}
                """);

        assertThat(run("validateRecipe", "-Precipe=recipe.yaml").getOutput())
                .contains("nanofaas/demo/control-plane:local");
    }

    @Test
    void rejectsMissingImplementation() throws IOException {
        recipe(HEADER + CP_JVM + "functions: [{name: figlet, sdk: python, container: {image: figlet}}]\n");

        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("recipe.yaml: functions[0]: python implementation of figlet is not available");
    }

    @Test
    void rejectsUnavailableMode() throws IOException {
        recipe(HEADER + CP_JVM + "functions: [{name: jvm-only, sdk: java, build: {mode: native}}]\n");

        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("functions[0].build.mode: java implementation of jvm-only does not support native");
    }

    @Test
    void rejectsDuplicateImplementationAndImage() throws IOException {
        recipe(HEADER + CP_JVM + """
                functions:
                  - {name: word-stats, sdk: python, container: {image: ws}}
                  - {name: word-stats, sdk: python, container: {image: other}}
                """);
        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("functions[1]: word-stats (python) is already declared");

        recipe(HEADER + CP_JVM + """
                functions:
                  - {name: word-stats, sdk: python, container: {image: ws}}
                  - {name: qr-code, sdk: go, container: {image: ws}}
                """);
        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("functions[1].container.image: image nanofaas/demo/ws:local is already used");
    }

    @Test
    void rejectsSourcesOutsideTheRepository() throws IOException {
        Files.writeString(outsideDir.resolve("Dockerfile"), "FROM scratch\n");
        Files.createSymbolicLink(projectDir.resolve("functions/python/escape"), outsideDir);
        recipe(HEADER + CP_JVM + "functions: [{name: escape, sdk: python, container: {image: escape}}]\n");

        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("functions[0]: python implementation of escape is not available");
        assertThat(run("listRecipeFunctions").getOutput()).doesNotContain("escape");
    }

    @Test
    void recipeModulesDriveSelectionAndIgnoreEnvironment() throws IOException {
        writeModule("alpha", "");
        writeModule("beta", "");
        write("platform/modules/broken/module.properties", "schemaVersion=unknown\n");
        write("platform/modules/broken/build.gradle", "throw new GradleException('not selected')\n");
        recipe(HEADER + "controlPlane: {modules: [beta], build: {mode: jvm}}\n");

        BuildResult result = runner("printSelection", "validateRecipe", "-Precipe=recipe.yaml")
                .withEnvironment(Map.of("NANOFAAS_CONTROL_PLANE_MODULES", "alpha")).build();

        assertThat(result.getOutput()).contains("modules=[beta]").contains("Control-plane modules: beta");
    }

    @Test
    void versionedJavaRecipesRequireTheSelectedApiProjectBeforeAssembly() throws IOException {
        writeModule("alpha", "");
        write("platform/modules/alpha/build.gradle", "version = '1.2.3'\n");
        recipe(HEADER + "controlPlane: {modules: [alpha], build: {mode: jvm}}\n");

        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", "-PnanofaasCoreVersion=1.2.3"))
                .contains("alpha: missing project :alpha-api");
        assertThat(projectDir.resolve("markers/control-plane-bootJar")).doesNotExist();
    }

    @Test
    void rejectsModuleSelectorTogetherWithRecipe() throws IOException {
        recipe(HEADER + CP_JVM);

        assertThat(fails("printSelection", "-Precipe=recipe.yaml", "-PcontrolPlaneModules=all"))
                .contains("-PcontrolPlaneModules cannot be combined with -Precipe");
    }

    @Test
    void rejectsIncompatibleAndUnknownModules() throws IOException {
        writeModule("alpha", "beta");
        writeModule("beta", "");
        recipe(HEADER + "controlPlane: {modules: [alpha, beta], build: {mode: jvm}}\n");
        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("recipe.yaml: controlPlane.modules:").contains("conflict");

        recipe(HEADER + "controlPlane: {modules: [gamma], build: {mode: jvm}}\n");
        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("recipe.yaml: controlPlane.modules: Unknown control-plane module(s): [gamma]");
    }

    @Test
    void nativeFunctionKeepsJvmControlPlane() throws IOException {
        recipe(HEADER + CP_JVM + "functions: [{name: word-stats, sdk: java, build: {mode: native}}]\n");

        assertThat(run("printNative", "-Precipe=recipe.yaml").getOutput()).contains("native=false");
    }

    @Test
    void nativeControlPlaneWithJvmFunction() throws IOException {
        recipe(HEADER + "controlPlane: {modules: [], build: {mode: native}}\n"
                + "functions: [{name: word-stats, sdk: java, build: {mode: jvm}}]\n");

        assertThat(run("printNative", "-Precipe=recipe.yaml").getOutput()).contains("native=true");
    }

    @Test
    void rejectsDirectNativeRequestAgainstJvmControlPlane() throws IOException {
        recipe(HEADER + CP_JVM);

        assertThat(fails("nativeCompile", "-Precipe=recipe.yaml"))
                .contains("declares a jvm control plane");
        assertThat(fails("printNative", "-Precipe=recipe.yaml", "-PnanofaasBuildType=native"))
                .contains("-PnanofaasBuildType=native contradicts controlPlane.build.mode jvm");
    }

    @Test
    void reportsInvalidRecipeAtConfiguration() throws IOException {
        recipe(HEADER + "controlPlane: {modules: [], build: {mode: jvm}, typo: 1}\n");

        assertThat(fails("listRecipeFunctions", "-Precipe=recipe.yaml")).contains("typo");
    }

    @Test
    void withoutRecipeNativeFlagStillFollowsTaskNames() {
        assertThat(run("printNative").getOutput()).contains("native=false");
    }

    private static final String V2_HEADER = "schemaVersion: 2\nname: demo\n";

    @Test
    void recipeNativeOptionsReachEachProject() throws IOException {
        writeModule("build-metadata", "");
        recipe(V2_HEADER + """
                controlPlane: {modules: [build-metadata], build: {mode: native, variant: native-os, native: {optimization: s}}}
                functions: [{name: word-stats, sdk: java, build: {mode: native, native: {gc: G1}}}]
                """);

        String output = run("printRecipeProps", "-Precipe=recipe.yaml").getOutput();

        assertThat(output)
                .contains("props :control-plane nativeOptimization=s nativeGc=null")
                .contains("props :functions:java:word-stats nativeOptimization=null nativeGc=G1")
                .contains("props :control-plane-modules:build-metadata nativeOptimization=null nativeGc=null"
                        + " nativeMonitoring=null nanofaasBuildVariant=native-os nanofaasBuildOptimization=s")
                .contains("props :functions:java:word-stats-lite nativeOptimization=null");
    }

    @Test
    void recipeOwnedFlagsAreRejectedAndBuilderFlagsAccepted() throws IOException {
        recipe(V2_HEADER + CP_JVM);

        assertThat(fails("printRecipeProps", "-Precipe=recipe.yaml", "-PnativeOptimization=s"))
                .contains("-PnativeOptimization cannot be combined with -Precipe");
        run("printRecipeProps", "-Precipe=recipe.yaml", "-PnativeBuildMemory=6g", "-PnativeParallelism=2",
                "-PcontainerdMavenLocal=true", "-Dmaven.repo.local=" + outsideDir);
    }

    @Test
    void aNativeControlPlaneHandsItsConfigurationToSpringAot() throws IOException {
        recipe(V2_HEADER + """
                controlPlane:
                  modules: []
                  build: {mode: native}
                  config: {nanofaas: {admin: {runtime-config: {enabled: true}}}}
                """);

        String output = run("printRecipeProps", "-Precipe=recipe.yaml").getOutput();

        String line = output.lines().filter(l -> l.startsWith("props :control-plane ")).findFirst().orElseThrow();
        String path = line.substring(line.indexOf("nanofaasAotConfig=") + "nanofaasAotConfig=".length());
        assertThat(path).endsWith("/.gradle/recipe-aot/demo/control-plane.yaml");
        assertThat(Files.readString(Path.of(path))).isEqualTo("nanofaas:\n  admin:\n    runtime-config:\n      enabled: true\n");
        assertThat(output.lines().filter(l -> l.contains("nanofaasAotConfig=/"))).as("only the control plane").hasSize(1);
    }

    @Test
    void theAotConfigurationSurvivesACleanInTheSameInvocation() throws IOException {
        // The file is written at settings time, and processAot reads it long after: `clean` runs in between.
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: native}, config: {nanofaas: {metrics: {profile: soak}}}}\n");

        String output = run("clean", "printRecipeProps", "-Precipe=recipe.yaml").getOutput();

        String line = output.lines().filter(l -> l.startsWith("props :control-plane ")).findFirst().orElseThrow();
        Path path = Path.of(line.substring(line.indexOf("nanofaasAotConfig=") + "nanofaasAotConfig=".length()));
        assertThat(path).content().isEqualTo("nanofaas:\n  metrics:\n    profile: soak\n");
    }

    @Test
    void onlyANativeControlPlaneWithAConfigurationGetsAnAotConfiguration() throws IOException {
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: jvm}, config: {nanofaas: {metrics: {profile: basic}}}}\n");
        assertThat(run("printRecipeProps", "-Precipe=recipe.yaml").getOutput()).contains("nanofaasAotConfig=null")
                .doesNotContain("recipe-aot");

        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: native}}\n");
        assertThat(run("printRecipeProps", "-Precipe=recipe.yaml").getOutput()).doesNotContain("recipe-aot");
        assertThat(projectDir.resolve(".gradle/recipe-aot")).doesNotExist();
    }

    @Test
    void theAotConfigurationFlagBelongsToTheRecipe() throws IOException {
        recipe(V2_HEADER + CP_JVM);

        assertThat(fails("printRecipeProps", "-Precipe=recipe.yaml", "-PnanofaasAotConfig=aot.yaml"))
                .contains("-PnanofaasAotConfig cannot be combined with -Precipe").contains("controlPlane.config");
    }

    @Test
    void buildIdentityWithoutBuildMetadataFailsBeforeBuilding() throws IOException {
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: jvm, variant: jvm}}\n");

        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker()))
                .contains("controlPlane.build.variant requires the build-metadata module");
        assertThat(projectDir.resolve("markers")).doesNotExist();
    }

    @Test
    void catalogListsServicesAndBashFunctions() {
        assertThat(run("listRecipeFunctions").getOutput())
                .containsSubsequence("word-stats", "bash", "functions/bash/word-stats", "container")
                .containsSubsequence("Services:", "warm-echo", "java", "services/java/warm-echo", "jvm, native",
                        "watchdog", "dockerfile", "runtimes/watchdog", "container");
    }

    @Test
    void stagesNativeSharedLibrariesBesideTheExecutable() throws IOException {
        Files.writeString(projectDir.resolve("services/java/warm-echo/build.gradle"), """
                tasks.named('nativeCompile') {
                    doLast {
                        new File(outputFile.get().asFile.parentFile, 'libawt.so').text = 'awt library'
                        new File(outputFile.get().asFile.parentFile, 'libawt_headless.so').text = 'headless library'
                    }
                }
                """, java.nio.file.StandardOpenOption.APPEND);
        recipe(V2_HEADER + CP_JVM + """
                services: [{name: warm-echo, sdk: java, build: {mode: native}}]
                """);

        run("stageRecipe", "-Precipe=recipe.yaml");

        Path staged = projectDir.resolve("build/recipes/demo/services/java/warm-echo");
        assertThat(staged.resolve("application")).isExecutable();
        assertThat(staged.resolve("libawt.so")).hasContent("awt library");
        assertThat(staged.resolve("libawt_headless.so")).hasContent("headless library");
        assertThat(staged.resolve("unrelated.txt")).doesNotExist();
    }

    @Test
    void servicesAndBashBuildWithTheirOwnContexts() throws IOException {
        recipe(V2_HEADER + CP_JVM + """
                functions: [{name: word-stats, sdk: bash, container: {image: ws-bash}}]
                services:
                  - {name: warm-echo, sdk: java, build: {mode: native, native: {optimization: s}}, container: {image: echo}}
                  - {name: watchdog, sdk: dockerfile, container: {image: watchdog}}
                """);

        BuildResult result = run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        assertThat(result.task(":services:java:warm-echo:nativeCompile").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        Path root = projectDir.toRealPath();
        assertThat(projectDir.resolve("build/recipes/demo/services/java/warm-echo/application")).isExecutable();
        assertThat(dockerCalls().stream().filter(call -> call.getFirst().equals("build")).toList()).containsExactlyInAnyOrder(
                List.of("build", "-f", root.resolve("functions/bash/word-stats/Dockerfile").toString(),
                        "-t", "nanofaas/demo/ws-bash:local", root.toString()),
                List.of("build", "-f", root.resolve("deploy/recipes/Dockerfile.native").toString(),
                        "-t", "nanofaas/demo/echo:local", root.resolve("build/recipes/demo/services/java/warm-echo").toString()),
                List.of("build", "-f", root.resolve("runtimes/watchdog/Dockerfile").toString(),
                        "-t", "nanofaas/demo/watchdog:local", root.resolve("runtimes/watchdog").toString()));
    }

    @Test
    void rustFunctionsResolveSharedDockerfileBeforeBuilding() throws IOException {
        Path shared = projectDir.resolve("functions/rust/shared/Dockerfile");
        Files.createDirectories(shared.getParent());
        Path dockerfile = projectDir.resolve("functions/rust/word-stats/Dockerfile");
        Files.move(dockerfile, shared);
        Files.createSymbolicLink(dockerfile, Path.of("../shared/Dockerfile"));
        recipe(V2_HEADER + CP_JVM + "functions: [{name: word-stats, sdk: rust, container: {image: ws-rust}}]\n");

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        assertThat(dockerCalls().stream().filter(call -> call.getFirst().equals("build")).toList())
                .containsExactly(List.of("build", "-f", shared.toRealPath().toString(),
                        "-t", "nanofaas/demo/ws-rust:local", projectDir.toRealPath().toString()));
    }

    @Test
    void rustFunctionsBuildFromTheRepositoryRoot() throws IOException {
        recipe(V2_HEADER + CP_JVM + """
                functions: [{name: word-stats, sdk: rust, container: {image: ws-rust}}]
                """);

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        Path root = projectDir.toRealPath();
        assertThat(dockerCalls().stream().filter(call -> call.getFirst().equals("build")).toList()).containsExactly(
                List.of("build", "-f", root.resolve("functions/rust/word-stats/Dockerfile").toString(),
                        "-t", "nanofaas/demo/ws-rust:local", root.toString()));
    }

    @Test
    void previewShowsServices() throws IOException {
        recipe(V2_HEADER + CP_JVM + "services: [{name: watchdog, sdk: dockerfile, container: {image: watchdog}}]\n");

        assertThat(run("validateRecipe", "-Precipe=recipe.yaml").getOutput())
                .containsSubsequence("watchdog", "dockerfile", "container",
                        "docker build -f runtimes/watchdog/Dockerfile runtimes/watchdog", "nanofaas/demo/watchdog:local");
    }

    @Test
    void rejectsUnknownServiceAndImagesSharedAcrossKinds() throws IOException {
        recipe(V2_HEADER + CP_JVM + "services: [{name: echo-server, sdk: dockerfile, container: {image: x}}]\n");
        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("services[0]: dockerfile implementation of echo-server is not available");

        recipe(V2_HEADER + CP_JVM + """
                functions: [{name: word-stats, sdk: bash, container: {image: shared}}]
                services: [{name: watchdog, sdk: dockerfile, container: {image: shared}}]
                """);
        assertThat(fails("validateRecipe", "-Precipe=recipe.yaml"))
                .contains("services[0].container.image: image nanofaas/demo/shared:local is already used");
    }

    private String output(Path dir) {
        return "-PrecipeOutput=" + dir;
    }

    @Test
    void assemblesIntoAnOutputOutsideTheCheckout() throws IOException {
        recipe(HEADER + CP_JVM);
        Path out = outsideDir.resolve("run-1");

        run("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(out));

        assertThat(out.resolve("distribution.json")).isRegularFile();
        assertThat(Files.readString(out.resolve(".nanofaas-recipe-output"))).isEqualTo("nanofaas-recipe-output-v1\n");
        assertThat(projectDir.resolve("build/recipes")).doesNotExist();
    }

    @Test
    void unchangedRecipeStillCleansAndPreservesOwnershipDuringRestaging() throws IOException {
        recipe(HEADER + CP_JVM);
        run("assembleRecipe", "-Precipe=recipe.yaml", docker());
        Path out = projectDir.resolve("build/recipes/demo");
        Files.writeString(out.resolve("stale.txt"), "previous assembly");
        BuildResult second = run("assembleRecipe", "-Precipe=recipe.yaml", docker());
        assertThat(second.task(":cleanRecipe").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(out.resolve("stale.txt")).doesNotExist();
        assertThat(out.resolve("control-plane/app.jar")).isRegularFile();
        assertThat(Files.readString(out.resolve(".nanofaas-recipe-output")))
                .isEqualTo("nanofaas-recipe-output-v1\n");
        assertThat(out.resolve("distribution.json")).isRegularFile();
    }

    @Test
    void refusesOutputsItDoesNotOwn() throws IOException {
        recipe(HEADER + CP_JVM);
        Path unrelated = Files.createDirectories(outsideDir.resolve("unrelated"));
        Files.writeString(unrelated.resolve("keep.txt"), "user data");
        Path malformed = Files.createDirectories(outsideDir.resolve("malformed"));
        Files.writeString(malformed.resolve(".nanofaas-recipe-output"), "nanofaas-recipe-output-v2\n");
        Files.writeString(malformed.resolve("keep.txt"), "user data");
        Path file = Files.writeString(outsideDir.resolve("a-file"), "user data");
        Path link = Files.createSymbolicLink(outsideDir.resolve("link-to-repo"), projectDir);

        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(unrelated)))
                .contains("is not empty and holds no recipe output");
        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(malformed)))
                .contains("is not empty and holds no recipe output");
        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(file)))
                .contains("is not a directory");
        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(link)))
                .contains("is the repository or one of its ancestors");
        assertThat(fails("cleanRecipe", "-Precipe=recipe.yaml", output(unrelated)))
                .contains("is not empty and holds no recipe output");
        assertThat(fails("stageRecipe", "-Precipe=recipe.yaml", output(unrelated)))
                .contains("is not empty and holds no recipe output");

        assertThat(unrelated.resolve("keep.txt")).hasContent("user data");
        assertThat(malformed.resolve("keep.txt")).hasContent("user data");
        assertThat(file).hasContent("user data");
        assertThat(projectDir.resolve("recipe.yaml")).isRegularFile();
    }

    @Test
    void reusesAnOutputHoldingALegacyReport() throws IOException {
        recipe(HEADER + CP_JVM);
        Path legacy = Files.createDirectories(outsideDir.resolve("legacy"));
        Files.writeString(legacy.resolve("distribution.json"), legacyReport().toPrettyString());
        Files.writeString(Files.createDirectories(legacy.resolve("control-plane")).resolve("stale.txt"), "old");

        run("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(legacy));

        assertThat(legacy.resolve("control-plane/stale.txt")).doesNotExist();
        assertThat(legacy.resolve(".nanofaas-recipe-output")).isRegularFile();
    }

    /** Complete report emitted by the v1 writer for HEADER + CP_JVM in this fixture (no Git repository). */
    private JsonNode legacyReport() throws IOException {
        return new ObjectMapper().readTree("""
                {
                  "schemaVersion": 1,
                  "recipe": {"name": "demo", "sha256": "%s"},
                  "tag": "local",
                  "source": null,
                  "modules": [],
                  "components": [{"name": "control-plane", "sdk": "java", "mode": "jvm",
                                  "artifact": "control-plane/", "image": null}]
                }
                """.formatted(sha256(projectDir.resolve("recipe.yaml"))));
    }

    @Test
    void incompleteLegacyReportsDoNotAuthorizeDeletion() throws IOException {
        recipe(HEADER + CP_JVM);
        Path out = Files.createDirectories(outsideDir.resolve("incomplete-report"));
        Files.writeString(out.resolve("keep.txt"), "user data");
        List<JsonNode> invalid = new ArrayList<>();
        invalid.add(new ObjectMapper().readTree("{\"schemaVersion\":1,\"recipe\":{\"name\":\"\"}}"));
        for (String field : List.of("recipe", "tag", "source", "modules", "components")) {
            ObjectNode report = (ObjectNode) legacyReport();
            report.remove(field);
            invalid.add(report);
        }
        ObjectNode wrongVersion = (ObjectNode) legacyReport();
        wrongVersion.put("schemaVersion", "1");
        invalid.add(wrongVersion);
        ObjectNode incompleteComponent = (ObjectNode) legacyReport();
        ((ObjectNode) incompleteComponent.at("/components/0")).remove("artifact");
        invalid.add(incompleteComponent);
        ObjectNode incompleteImage = (ObjectNode) legacyReport();
        ((ObjectNode) incompleteImage.at("/components/0")).putObject("image")
                .put("reference", "nanofaas/demo/control-plane:local");
        invalid.add(incompleteImage);

        for (JsonNode report : invalid) {
            String contents = report.toPrettyString();
            Files.writeString(out.resolve("distribution.json"), contents);
            assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(out)))
                    .contains("is not empty and holds no recipe output");
            assertThat(out.resolve("keep.txt")).hasContent("user data");
            assertThat(out.resolve("distribution.json")).hasContent(contents);
        }
    }

    @Test
    void failedAssemblyCanBeRetriedInTheSameOutput() throws IOException {
        recipe(PUBLISH_CP_ONLY);
        Path out = outsideDir.resolve("retry");
        Files.writeString(projectDir.resolve("fail-build"), "");

        fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(out));

        assertThat(out.resolve(".nanofaas-recipe-output")).isRegularFile();
        assertThat(out.resolve("distribution.json")).doesNotExist();
        Files.delete(projectDir.resolve("fail-build"));
        run("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(out));
        assertThat(out.resolve("distribution.json")).isRegularFile();
    }

    private static String hex64(char c) {
        return String.valueOf(c).repeat(64);
    }

    @Test
    void reusesOutputsHoldingACompleteV2OrPublishedReport() throws IOException {
        recipe(HEADER + CP_JVM);
        ObjectNode v2 = (ObjectNode) legacyReport();
        v2.put("schemaVersion", 2);
        ((ObjectNode) v2.at("/components/0")).put("kind", "control-plane").putObject("image")
                .put("reference", "nanofaas/demo/control-plane:local").put("status", "built").put("id", "sha256:" + hex64('a'));
        ObjectNode published = (ObjectNode) legacyReport();
        ((ObjectNode) published.at("/components/0")).putObject("image")
                .put("reference", "nanofaas/demo/control-plane:local").put("status", "published")
                .put("digest", "sha256:" + hex64('b'));

        for (Map.Entry<String, JsonNode> report : Map.of("v2", (JsonNode) v2, "published", published).entrySet()) {
            Path out = Files.createDirectories(outsideDir.resolve("reuse-" + report.getKey()));
            Files.writeString(out.resolve("distribution.json"), report.getValue().toPrettyString());
            Files.writeString(Files.createDirectories(out.resolve("control-plane")).resolve("stale.txt"), "old");

            run("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(out));

            assertThat(out.resolve("control-plane/stale.txt")).as(report.getKey()).doesNotExist();
            assertThat(out.resolve(".nanofaas-recipe-output")).as(report.getKey()).isRegularFile();
        }
    }

    @Test
    void malformedReportsDoNotAuthorizeDeletion() throws IOException {
        recipe(HEADER + CP_JVM);
        Path out = Files.createDirectories(outsideDir.resolve("malformed-report"));
        Files.writeString(out.resolve("keep.txt"), "user data");
        List<JsonNode> invalid = new ArrayList<>();
        ObjectNode noHash = (ObjectNode) legacyReport();
        ((ObjectNode) noHash.get("recipe")).remove("sha256");
        invalid.add(noHash);
        ObjectNode badSource = (ObjectNode) legacyReport();
        badSource.putObject("source").put("revision", "abc").put("dirty", false);
        invalid.add(badSource);
        ObjectNode badModule = (ObjectNode) legacyReport();
        badModule.putArray("modules").add("Not A Slug");
        invalid.add(badModule);
        ObjectNode noComponents = (ObjectNode) legacyReport();
        noComponents.putArray("components");
        invalid.add(noComponents);
        ObjectNode v2WithoutId = (ObjectNode) legacyReport();
        v2WithoutId.put("schemaVersion", 2);
        ((ObjectNode) v2WithoutId.at("/components/0")).put("kind", "control-plane").putObject("image")
                .put("reference", "nanofaas/demo/control-plane:local").put("status", "built");
        invalid.add(v2WithoutId);
        ObjectNode publishedWithoutDigest = (ObjectNode) legacyReport();
        ((ObjectNode) publishedWithoutDigest.at("/components/0")).putObject("image")
                .put("reference", "nanofaas/demo/control-plane:local").put("status", "published");
        invalid.add(publishedWithoutDigest);

        for (JsonNode report : invalid) {
            String contents = report.toPrettyString();
            Files.writeString(out.resolve("distribution.json"), contents);
            assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(out)))
                    .contains("is not empty and holds no recipe output");
            assertThat(out.resolve("keep.txt")).hasContent("user data");
            assertThat(out.resolve("distribution.json")).hasContent(contents);
        }
    }

    @Test
    void reportRecordsKindsIdentityNativeOptionsAndImageIds() throws IOException {
        writeModule("build-metadata", "");
        recipe(V2_HEADER + """
                registry: {repository: registry.example:5000/team, tag: "1.0.0"}
                controlPlane:
                  modules: [build-metadata]
                  build: {mode: native, variant: native-o3-g1, native: {optimization: 3.0, gc: G1, monitoring: [jvmstat], maxHeap: 64m}}
                  container: {image: control-plane}
                services: [{name: watchdog, sdk: dockerfile, container: {image: watchdog}}]
                """);

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        JsonNode report = report();
        JsonNode controlPlane = report.get("components").get(0);
        assertThat(report.get("schemaVersion").asInt()).isEqualTo(2);
        assertThat(report.at("/recipe/schemaVersion").asInt()).isEqualTo(2);
        assertThat(controlPlane.get("kind").asText()).isEqualTo("control-plane");
        assertThat(controlPlane.get("variant").asText()).isEqualTo("native-o3-g1");
        assertThat(controlPlane.get("optimization").asText()).isEqualTo("3");
        assertThat(controlPlane.get("native").toString())
                .isEqualTo("{\"optimization\":\"3\",\"gc\":\"G1\",\"monitoring\":[\"jvmstat\",\"jfr\"],\"builder\":\"host\",\"maxHeap\":\"64m\"}");
        assertThat(report.get("components").get(1).get("kind").asText()).isEqualTo("service");
        String reference = "registry.example:5000/team/control-plane:1.0.0";
        assertThat(image(report, reference).get("id").asText()).isEqualTo(imageIdOf(reference));
        assertThat(dockerCalls()).contains(List.of("image", "inspect", "--format", "{{.Id}}", reference));
    }

    @Test
    void legacyRustRecipeRequiresExplicitCheckoutEvenWithSibling() throws IOException {
        Path sibling = Files.move(rustCargo().getParent(), projectDir.resolve("nanofaas-rust"));
        write("host/settings.gradle", "plugins { id 'io.github.nanofaas.build' }\n");
        write("host/recipe.yaml", V2_HEADER + "controlPlane: {modules: [], build: {mode: rust}}\n");
        GradleRunner host = runner("validateRecipe", "-Precipe=recipe.yaml")
                .withProjectDir(projectDir.resolve("host").toFile())
                .withEnvironment(Map.of("CARGO", sibling.resolve("cargo").toString()));

        assertThat(host.buildAndFail().getOutput()).contains("Rust builds require -PnanofaasRustDir");
        assertThat(sibling.resolve("cargo.log")).doesNotExist();

        host.withArguments("validateRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=" + sibling).build();
        assertThat(Files.readAllLines(sibling.resolve("cargo.log")))
                .containsExactly("run -p xtask --locked -- modules validate --preset core");
    }

    @Test
    void blankRustOverrideCannotSelectTheHostProject() throws IOException {
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: rust}}\n");
        write("xtask/Cargo.toml", "");
        write("Cargo.toml", "[workspace.package]\nversion = \"0.1.0\"\n");
        Path cargo = rustCargo();
        BuildResult result = runner("validateRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=")
                .withEnvironment(Map.of("CARGO", cargo.toString())).buildAndFail();
        assertThat(result.getOutput()).contains("nanofaasRustDir must not be blank");
        assertThat(projectDir.resolve("cargo.log")).doesNotExist();
    }

    @Test
    void rustRoleUsesItsOwnCheckoutWithoutAnOverride() throws IOException {
        Path cargo = rustCargo();
        write("rust-checkout/settings.gradle", "plugins { id 'io.github.nanofaas.build' }\n");
        write("rust-checkout/recipe.yaml", "schemaVersion: 3\nname: demo\ncontrolPlane: {modules: [], build: {mode: rust}}\n");
        runner("validateRecipe", "-Precipe=recipe.yaml", "-PnanofaasRole=rust")
                .withProjectDir(cargo.getParent().toFile())
                .withEnvironment(Map.of("CARGO", cargo.toString())).build();
        assertThat(Files.readAllLines(cargo.resolveSibling("cargo.log")))
                .containsExactly("run -p xtask --locked -- modules validate --preset core");
    }

    @Test
    void validatesMixedRustImageRecipeOnMacOs() throws IOException {
        recipe(V2_HEADER + """
                registry: {repository: registry.example/team, tag: rust, platforms: [linux/amd64, linux/arm64]}
                controlPlane: {modules: [], build: {mode: rust}, container: {image: control-plane}}
                functions:
                  - {name: word-stats, sdk: java, build: {mode: jvm}, container: {image: word-stats}}
                """);
        Path cargo = rustCargo();
        BuildResult result = runner("validateRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout",
                "-Dos.name=Mac OS X", docker()).withEnvironment(Map.of("CARGO", cargo.toString())).build();

        assertThat(result.task(":validateRustRecipe").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(result.task(":validateRecipe").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(Files.readAllLines(projectDir.resolve("rust-checkout/cargo.log")))
                .containsExactly("run -p xtask --locked -- modules validate --preset core");
        assertThat(projectDir.resolve("docker.log")).doesNotExist();
        assertThat(projectDir.resolve("markers")).doesNotExist();
        assertThat(projectDir.resolve("build/recipes/demo")).doesNotExist();
    }

    @Test
    void rustImagePackagingRequiresLinuxBeforeAnyTaskRuns() throws IOException {
        recipe(V2_HEADER + """
                registry: {repository: registry.example/team, tag: rust}
                controlPlane: {modules: [], build: {mode: rust}, container: {image: control-plane}}
                functions:
                  - {name: word-stats, sdk: java, build: {mode: jvm}, container: {image: word-stats}}
                """);
        Path cargo = rustCargo();
        for (String task : List.of("stageRecipe", "assembleRecipe", "publishRecipe")) {
            assertThat(runner(task, "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout", "-Dos.name=Mac OS X",
                    docker())
                    .withEnvironment(Map.of("CARGO", cargo.toString())).buildAndFail().getOutput())
                    .contains("controlPlane.container.image: a Rust control-plane image needs a Linux build host");
        }
        assertThat(runner("validateRecipe", "assembleRecipe", "--dry-run",
                "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout", "-Dos.name=Mac OS X", docker())
                .withEnvironment(Map.of("CARGO", cargo.toString())).buildAndFail().getOutput())
                .contains("controlPlane.container.image: a Rust control-plane image needs a Linux build host");

        assertThat(projectDir.resolve("rust-checkout/cargo.log")).doesNotExist();
        assertThat(projectDir.resolve("docker.log")).doesNotExist();
        assertThat(projectDir.resolve("markers")).doesNotExist();
        assertThat(projectDir.resolve("build/recipes/demo")).doesNotExist();
    }

    @Test
    void publishesRustControlPlaneAndOriginalJavaFunction() throws IOException {
        recipe(V2_HEADER + """
                registry: {repository: registry.example:5000/team, tag: rust}
                controlPlane:
                  modules:
                    - rust-only
                    - alpha
                    - {id: git-addon, git: ssh://git@example.org/addon.git, rev: 0123456789012345678901234567890123456789, version: "1.4.0"}
                  build: {mode: rust, profile: dev}
                  container: {image: control-plane}
                  args: ["--listen", "0.0.0.0:9090", "--management-listen=0.0.0.0:9091"]
                functions:
                  - name: word-stats
                    sdk: java
                    build: {mode: jvm}
                    container: {image: word-stats}
                """);
        Path cargo = rustCargo();
        runner("publishRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout", docker())
                .withEnvironment(Map.of("CARGO", cargo.toString())).build();

        JsonNode distribution = report();
        JsonNode controlPlane = distribution.at("/components/0");
        String reference = "registry.example:5000/team/control-plane:rust";
        assertThat(distribution.path("modules").toString()).isEqualTo("[\"alpha\",\"git-addon\",\"rust-only\"]");
        assertThat(controlPlane.path("sdk").asText()).isEqualTo("rust");
        assertThat(controlPlane.path("mode").asText()).isEqualTo("rust");
        assertThat(controlPlane.at("/rust/profile").asText()).isEqualTo("dev");
        assertThat(controlPlane.at("/rust/manifest").asText()).isEqualTo("control-plane/artifact-manifest.json");
        assertThat(controlPlane.at("/rust/binarySha256").asText()).matches("[0-9a-f]{64}");
        assertThat(controlPlane.at("/image/digest").asText()).matches("sha256:[0-9a-f]{64}");
        assertThat(controlPlane.at("/image/status").asText()).isEqualTo("published");
        assertThat(projectDir.resolve("markers/control-plane-bootJar")).doesNotExist();
        assertThat(projectDir.resolve("markers/word-stats-bootJar")).exists();
        Path staged = projectDir.resolve("build/recipes/demo/control-plane");
        assertThat(staged.resolve("Dockerfile"))
                .content().contains("CMD [\"--listen\",\"0.0.0.0:9090\",\"--management-listen=0.0.0.0:9091\"]");
        assertThat(staged.resolve("rootfs/bin/nanofaas")).isExecutable();
        assertThat(dockerCalls()).contains(List.of("push", reference),
                List.of("push", "registry.example:5000/team/word-stats:rust"));
        assertThat(projectDir.resolve("rust-checkout/cargo.log")).content()
                .contains("run -p xtask --locked -- modules validate --module-sources-file")
                .contains("run -p xtask --locked -- build --module-sources-file")
                .contains("--profile dev --output")
                .contains("--verify");
        String selection = "[\"rust-only\",\"alpha\",{\"id\":\"git-addon\",\"git\":\"ssh://git@example.org/addon.git\",\"rev\":\"0123456789012345678901234567890123456789\",\"version\":\"1.4.0\"}]";
        assertThat(Files.readAllLines(projectDir.resolve("rust-checkout/module-sources.log")))
                .containsExactly(selection, selection);
    }

    @Test
    void assemblesRustCoreWithoutDockerAndRejectsBadBinaryDigest() throws IOException {
        recipe(V2_HEADER + """
                controlPlane: {modules: [], build: {mode: rust}}
                """);
        Path cargo = rustCargo();
        runner("assembleRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout", docker())
                .withEnvironment(Map.of("CARGO", cargo.toString())).build();
        assertThat(report().at("/components/0/rust/profile").asText()).isEqualTo("release");
        assertThat(report().at("/components/0/image").isNull()).isTrue();
        assertThat(projectDir.resolve("rust-checkout/cargo.log")).content()
                .contains("modules validate --preset core").contains("build --preset core --profile release");
        assertThat(projectDir.resolve("docker.log")).doesNotExist();

        Files.delete(projectDir.resolve("build/recipes/demo/.nanofaas-recipe-output"));
        write("rust-checkout/bad-digest", "");
        assertThat(runner("assembleRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout", docker())
                .withEnvironment(Map.of("CARGO", cargo.toString())).buildAndFail().getOutput())
                .contains("Rust artifact manifest or executable does not match the recipe");
        assertThat(projectDir.resolve("build/recipes/demo/distribution.json")).doesNotExist();
        assertThat(projectDir.resolve("docker.log")).doesNotExist();
    }

    @Test
    void rustCliIsVerifiedWithoutAssemblingServerOrFunctions() throws IOException {
        recipe("schemaVersion: 3\nname: demo\ncontrolPlane: {modules: [], build: {mode: rust}}\n"
                + "cli: {build: {mode: rust}}\n"
                + "functions: [{name: missing, sdk: python, container: {image: missing}}]\n");
        Path cargo = rustCargo();
        runner("assembleRecipeCli", "-PnanofaasRole=rust", "-Precipe=recipe.yaml",
                "-PnanofaasRustDir=rust-checkout").withEnvironment(Map.of("CARGO", cargo.toString())).build();
        Path cli = projectDir.resolve("build/recipe-cli/demo");
        assertThat(cli.resolve("cli/nanofaas")).isExecutable();
        JsonNode distribution = new ObjectMapper().readTree(cli.resolve("distribution.json").toFile());
        assertThat(RecipeOutput.validReport(distribution)).isTrue();
        assertThat(distribution.path("components").size()).isEqualTo(1);
        assertThat(distribution.at("/components/0/source/local").asBoolean()).isTrue();
        assertThat(distribution.at("/components/0/rust/binarySha256").asText()).isEqualTo(sha256(cli.resolve("cli/nanofaas")));
        assertThat(projectDir.resolve("rust-checkout/cargo.log")).content().contains("recipe cli").doesNotContain("-- build");
        assertThat(projectDir.resolve("build/recipes/demo")).doesNotExist();
    }

    @Test
    void rejectsRustManifestWithWrongExternalOrigin() throws IOException {
        assertExternalManifestRejected("origin");
    }

    @Test
    void rejectsRustManifestWithWrongExternalVersion() throws IOException {
        assertExternalManifestRejected("version");
    }

    @Test
    void rejectsRustManifestWithMalformedExternalRevision() throws IOException {
        assertExternalManifestRejected("revision");
    }

    @Test
    void rejectsRustManifestWithWrongRequestedModules() throws IOException {
        assertExternalManifestRejected("requested");
    }

    @Test
    void rejectsRustManifestWithWrongEffectiveModules() throws IOException {
        assertExternalManifestRejected("effective");
    }

    private void assertExternalManifestRejected(String mutation) throws IOException {
        recipe(V2_HEADER + """
                controlPlane:
                  modules:
                    - rust-only
                    - alpha
                    - {id: git-addon, git: ssh://git@example.org/addon.git, rev: 0123456789012345678901234567890123456789, version: "1.4.0"}
                  build: {mode: rust, profile: dev}
                """);
        Path cargo = rustCargo();
        assertThat(runner("assembleRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout", docker())
                .withEnvironment(Map.of("CARGO", cargo.toString(), "BAD_MANIFEST_SOURCE", mutation))
                .buildAndFail().getOutput())
                .contains("Rust artifact manifest or executable does not match the recipe");
    }

    @Test
    void rustBuildxUsesTheStagedHostBinary() throws IOException {
        String platform = RecipeBuildx.hostPlatform(System.getProperty("os.arch"));
        recipe(V2_HEADER + ("""
                registry: {repository: registry.example:5000/team, tag: rust, platforms: [%s]}
                controlPlane: {modules: [], build: {mode: rust}, container: {image: control-plane}}
                """).formatted(platform));
        Path cargo = rustCargo();
        runner("publishRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout", docker())
                .withEnvironment(Map.of("CARGO", cargo.toString())).build();

        JsonNode image = report().at("/components/0/image");
        assertThat(image.path("platforms").get(0).asText()).isEqualTo(platform);
        assertThat(image.path("status").asText()).isEqualTo("published");
        assertThat(image.path("digest").asText()).matches("sha256:[0-9a-f]{64}");
        assertThat(dockerCalls()).anySatisfy(command -> assertThat(command)
                .containsSubsequence("buildx", "build", "--platform", platform)
                .contains("--push")
                .contains(projectDir.resolve("build/recipes/demo/control-plane/Dockerfile").toString()));

        String foreign = "linux/amd64".equals(platform) ? "linux/arm64" : "linux/amd64";
        recipe(V2_HEADER + ("""
                registry: {repository: registry.example:5000/team, tag: rust, platforms: [%s]}
                controlPlane: {modules: [], build: {mode: rust}, container: {image: control-plane}}
                """).formatted(foreign));
        assertThat(fails("publishRecipe", "-Precipe=recipe.yaml", "-PnanofaasRustDir=rust-checkout", docker()))
                .contains("registry.platforms must identify that single platform");
    }

    private Path rustCargo() throws IOException {
        write("rust-checkout/Cargo.toml", "[workspace.package]\nversion = \"0.1.0\"\n");
        write("rust-checkout/xtask/Cargo.toml", "");
        write("rust-checkout/scripts/stage-control-plane-rootfs.sh", "#!/bin/sh\ntest -x \"$1/bin/nanofaas\"\n");
        write("rust-checkout/cargo", SCRIPT_HEADER + """
                set -eu
                printf '%s\\n' "$*" >> cargo.log
                shift 5
                if [ "$1" = modules ]; then
                    if [ "$3" = --module-sources-file ]; then cat "$4" >> module-sources.log; fi
                    exit 0
                fi
                if [ "$1" = recipe ]; then
                    test "$2" = cli && test "$3" = --recipe && test "$5" = --output
                    grep -q '"modules":\\[\\]' "$4"
                    mkdir -p "$6"
                    printf '#!/bin/sh\\nexit 0\\n' > "$6/nanofaas"
                    chmod +x "$6/nanofaas"
                    sha=$(sha256sum "$6/nanofaas")
                    printf '{"schemaVersion":1,"artifact":"cli","modules":[],"moduleSources":[],"sourceCommit":"%040d","lockfileSha256":"%064d","profile":"release","target":"x86_64-unknown-linux-gnu","binarySha256":"%s"}\\n' \\
                        1 1 "${sha%% *}" > "$6/artifact-manifest.json"
                    exit 0
                fi
                test "$1" = build
                if [ "$2" = --module-sources-file ]; then
                    cat "$3" >> module-sources.log
                    modules='["alpha","git-addon@ssh://example.org/addon.git","rust-only"]'
                    module_sources='[{"id":"alpha","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"},{"id":"git-addon","origin":"ssh://example.org/addon.git","version":"1.4.0","revision":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},{"id":"rust-only","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"}]'
                elif [ "$2" = --preset ]; then modules='[]'; else modules='["alpha","rust-only"]'; fi
                if [ -z "${module_sources:-}" ]; then
                    if [ "$modules" = '[]' ]; then module_sources='[]'; else
                        module_sources='[{"id":"alpha","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"},{"id":"rust-only","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"}]'
                    fi
                fi
                requested_modules=$modules
                effective_modules=$modules
                case "${BAD_MANIFEST_SOURCE:-}" in
                    origin) module_sources='[{"id":"alpha","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"},{"id":"git-addon","origin":"ssh://wrong.example/addon.git","version":"1.4.0","revision":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},{"id":"rust-only","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"}]' ;;
                    version) module_sources='[{"id":"alpha","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"},{"id":"git-addon","origin":"ssh://example.org/addon.git","version":"1.4.1","revision":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},{"id":"rust-only","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"}]' ;;
                    revision) module_sources='[{"id":"alpha","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"},{"id":"git-addon","origin":"ssh://example.org/addon.git","version":"1.4.0","revision":"bad"},{"id":"rust-only","origin":"official","version":"0.1.0","revision":"0000000000000000000000000000000000000001"}]' ;;
                    requested) requested_modules='[]' ;;
                    effective) effective_modules='[]' ;;
                esac
                profile=$5
                output=$7
                mkdir -p "$output"
                printf '#!/bin/sh\\nexit 0\\n' > "$output/nanofaas-control-plane"
                chmod +x "$output/nanofaas-control-plane"
                sha=$(sha256sum "$output/nanofaas-control-plane")
                digest=${sha%% *}
                if [ -f bad-digest ]; then digest=bad; fi
                printf '{"schemaVersion":1,"sourceCommit":"%040d","lockfileSha256":"%064d","profile":"%s","target":"x86_64-unknown-linux-gnu","requestedModules":%s,"moduleSources":%s,"effectiveModules":%s,"binarySha256":"%s"}\\n' \\
                    1 1 "$profile" "$requested_modules" "$module_sources" "$effective_modules" "$digest" > "$output/artifact-manifest.json"
                """);
        Path cargo = projectDir.resolve("rust-checkout/cargo");
        assertThat(cargo.toFile().setExecutable(true)).isTrue();
        return cargo;
    }

    @Test
    void imageIdSurvivesPublication() throws IOException {
        recipe(PUBLISH_CP_ONLY);

        run("publishRecipe", "-Precipe=recipe.yaml", docker());

        JsonNode image = image(report(), "registry.example:5000/team/control-plane:1.0.0");
        assertThat(image.get("status").asText()).isEqualTo("published");
        assertThat(image.get("id").asText()).isEqualTo(imageIdOf("registry.example:5000/team/control-plane:1.0.0"));
    }

    @Test
    void failedInspectFailsTheAssemblyAndCanBeRetried() throws IOException {
        recipe(PUBLISH_CP_ONLY);
        Files.writeString(projectDir.resolve("fail-inspect-id"), "");

        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker()))
                .contains("docker image inspect registry.example:5000/team/control-plane:1.0.0 did not return an image ID");
        assertThat(projectDir.resolve("build/recipes/demo/distribution.json")).doesNotExist();
        assertThat(projectDir.resolve("build/recipes/demo/.nanofaas-recipe-output")).isRegularFile();

        Files.delete(projectDir.resolve("fail-inspect-id"));
        run("assembleRecipe", "-Precipe=recipe.yaml", docker());
        assertThat(projectDir.resolve("build/recipes/demo/distribution.json")).isRegularFile();
    }

    @Test
    void v1RecipeReportsAdditiveFieldsOnly() throws IOException {
        recipe(FULL_RECIPE);

        run("assembleRecipe", "-Precipe=recipe.yaml", "-PrecipeTag=2.0.0", docker());

        assertThat(report().at("/recipe/schemaVersion").asInt()).isEqualTo(1);
        JsonNode component = report().get("components").get(0);
        assertThat(component.get("kind").asText()).isEqualTo("control-plane");
        assertThat(component.has("variant")).isFalse();
        assertThat(component.has("native")).isFalse();
        assertThat(component.get("image").get("status").asText()).isEqualTo("built");
    }


    @Test
    void skippingCleanRecipeStillRefusesAnUnownedOutput() throws IOException {
        recipe(HEADER + CP_JVM);
        Path unrelated = Files.createDirectories(outsideDir.resolve("skip-clean"));
        Files.writeString(unrelated.resolve("keep.txt"), "user data");

        assertThat(fails("assembleRecipe", "-x", "cleanRecipe", "-Precipe=recipe.yaml", docker(), output(unrelated)))
                .contains("is not empty and holds no recipe output");
        assertThat(unrelated.resolve("keep.txt")).hasContent("user data");
    }

    @Test
    void aCopiedReportDoesNotMakeADirectoryOwned() throws IOException {
        recipe(HEADER + CP_JVM);
        Path evidence = Files.createDirectories(outsideDir.resolve("evidence"));
        String report = legacyReport().toPrettyString();
        Files.writeString(evidence.resolve("distribution.json"), report);
        Files.writeString(evidence.resolve("soak-metrics.csv"), "user data");

        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), output(evidence)))
                .contains("is not empty and holds no recipe output");
        assertThat(evidence.resolve("soak-metrics.csv")).hasContent("user data");
        assertThat(evidence.resolve("distribution.json")).hasContent(report);
    }


    @Test
    void reportOmitsVariantWhenOnlyTheOptimizationIsRecorded() throws IOException {
        writeModule("build-metadata", "");
        recipe(V2_HEADER + "controlPlane: {modules: [build-metadata], build: {mode: native, native: {optimization: s}}}\n");

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        JsonNode controlPlane = report().get("components").get(0);
        assertThat(controlPlane.get("optimization").asText()).isEqualTo("s");
        assertThat(controlPlane.has("variant")).isFalse();
    }


    @Test
    void jvmTierReachesBuildMetadataAndTheReport() throws IOException {
        writeModule("build-metadata", "");
        for (String[] tier : new String[][] {{"-XX:TieredStopAtLevel=1", "c1"}, {"-Xmx128m", "c2"}, {"-Xint", "interpreted"}}) {
            recipe(V2_HEADER + "controlPlane: {modules: [build-metadata], build: {mode: jvm, variant: jvm-" + tier[1]
                    + "}, jvm: {args: ['" + tier[0] + "']}}\n");

            assertThat(run("printRecipeProps", "-Precipe=recipe.yaml").getOutput()).contains(
                    "props :control-plane-modules:build-metadata nativeOptimization=null nativeGc=null nativeMonitoring=null"
                            + " nanofaasBuildVariant=jvm-" + tier[1] + " nanofaasBuildOptimization=" + tier[1]);
            run("assembleRecipe", "-Precipe=recipe.yaml", docker());
            assertThat(report().at("/components/0/optimization").asText()).isEqualTo(tier[1]);
        }
    }

    private List<String> containerBuild() throws IOException {
        List<List<String>> calls = dockerCalls();
        return calls.stream().filter(call -> call.contains("native-executable")).findFirst()
                .orElseThrow(() -> new AssertionError("no container build in " + calls));
    }

    private List<String> buildxBuild(String reference, boolean push) throws IOException {
        List<List<String>> calls = dockerCalls();
        return calls.stream().filter(call -> call.size() > 1 && call.get(0).equals("buildx") && call.get(1).equals("build")
                        && call.contains(reference) && call.contains("--push") == push).findFirst()
                .orElseThrow(() -> new AssertionError("no buildx build of " + reference + " (push " + push + ") in " + calls));
    }

    private static final String MULTI_ARCH = V2_HEADER + """
            registry: {repository: registry.example:5000/team, tag: "1.0.0", platforms: [linux/amd64, linux/arm64], provenance: true}
            controlPlane:
              modules: []
              build: {mode: native, builder: container}
              container: {image: control-plane}
              config: {nanofaas: {metrics: {profile: basic}}}
            functions:
              - {name: word-stats, sdk: java, build: {mode: jvm}, container: {image: ws-java}}
              - {name: word-stats, sdk: python, container: {image: ws-python}}
            services: [{name: warm-echo, sdk: java, build: {mode: native, builder: container}, container: {image: warm-echo}}]
            """;
    private static final String MA_CP = "registry.example:5000/team/control-plane:1.0.0";

    @Test
    void containerBuilderCompilesInsideTheBuilderAndPackagesAsUsual() throws IOException {
        recipe(V2_HEADER + """
                controlPlane:
                  modules: []
                  build: {mode: native, builder: container, native: {gc: G1}}
                  container: {image: control-plane}
                  config: {nanofaas: {metrics: {profile: basic}}}
                """);

        run("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-PnativeParallelism=2");

        Path root = projectDir.toRealPath();
        Path staged = projectDir.resolve("build/recipes/demo/control-plane");
        assertThat(projectDir.resolve("markers/control-plane-nativeCompile")).doesNotExist();
        assertThat(staged.resolve("application")).isExecutable();
        assertThat(staged.resolve("config/recipe.yaml")).content().contains("profile: basic");
        assertThat(containerBuild()).containsExactly("build", "-f", root.resolve("tools/native-java/Dockerfile").toString(),
                "--target", "native-executable", "--output", "type=local,dest=" + root.resolve("build/recipes/demo/control-plane"),
                "--build-context", "containerd_maven_repo=" + root.resolve("tools/native-java/empty-maven-repo"),
                "--build-arg", "NATIVE_TASK=:control-plane:nativeCompile",
                "--build-arg", "NATIVE_BINARY=platform/control-plane/build/native/nativeCompile/control-plane",
                "--build-arg", "GRAALVM_DISTRIBUTION=oracle",
                "--build-arg", "GRADLE_ARGS=-PnanofaasBuildType=native -PnativeGc=G1 -PcontrolPlaneModules=none -PnativeParallelism=2",
                "--build-arg", "NATIVE_AOT_CONFIG=" + base64("nanofaas:\n  metrics:\n    profile: basic\n"),
                root.toString());
        List<String> commands = dockerCalls().stream().map(call -> String.join(" ", call)).toList();
        assertThat(commands.indexOf(String.join(" ", containerBuild())))
                .isLessThan(commands.indexOf(commands.stream().filter(c -> c.contains("Dockerfile.native")).findFirst().orElseThrow()));
        assertThat(report().at("/components/0/native").toString()).isEqualTo(
                "{\"optimization\":\"3\",\"gc\":\"G1\",\"monitoring\":[\"jfr\"],\"builder\":\"container\",\"distribution\":\"oracle\"}");
    }

    @Test
    void hostAndContainerBuildersMixAndImagelessComponentsStillBuild() throws IOException {
        recipe(V2_HEADER + CP_JVM + """
                functions: [{name: word-stats, sdk: java, build: {mode: native}}]
                services: [{name: warm-echo, sdk: java, build: {mode: native, builder: container}}]
                """);

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        assertThat(projectDir.resolve("markers/word-stats-nativeCompile")).exists();
        assertThat(projectDir.resolve("markers/warm-echo-nativeCompile")).doesNotExist();
        assertThat(projectDir.resolve("build/recipes/demo/services/java/warm-echo/application")).isExecutable();
        assertThat(containerBuild()).contains("NATIVE_TASK=:services:java:warm-echo:nativeCompile",
                "GRAALVM_DISTRIBUTION=community", "GRADLE_ARGS=-PnanofaasBuildType=native");
        assertThat(containerBuild()).noneMatch(argument -> argument.startsWith("NATIVE_AOT_CONFIG="));
        assertThat(report().at("/components/1/native/builder").asText()).isEqualTo("host");
        assertThat(report().at("/components/1/native").has("distribution")).isFalse();
    }

    @Test
    void containerBuilderFailsEarlyOnSplittableArgumentsAndMissingContainerdRepository() throws IOException {
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: native, builder: container}}\n");
        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-PnativeBuildMemory=6 g"))
                .contains("-PnativeBuildMemory=6 g").contains("whitespace");

        writeModule("containerd-deployment-provider", "");
        recipe(V2_HEADER + "controlPlane: {modules: [containerd-deployment-provider], build: {mode: native, builder: container}}\n");
        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-PcontainerdMavenLocal=true"))
                .contains("needs -Dmaven.repo.local");
        assertThat(projectDir.resolve("docker.log")).doesNotExist();
    }

    @Test
    void containerBuilderHandsTheStagedContainerdRepositoryToTheBuilder() throws IOException {
        writeModule("containerd-deployment-provider", "");
        recipe(V2_HEADER + "controlPlane: {modules: [containerd-deployment-provider], build: {mode: native, builder: container}}\n");
        Path repository = Files.createDirectories(outsideDir.resolve("containerd-m2"));

        run("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-PcontainerdMavenLocal=true",
                "-Dmaven.repo.local=" + repository);

        assertThat(containerBuild()).contains("containerd_maven_repo=" + repository,
                "GRADLE_ARGS=-PnanofaasBuildType=native -PcontrolPlaneModules=containerd-deployment-provider"
                        + " -PcontainerdMavenLocal=true -Dmaven.repo.local=/tmp/containerd-m2");
    }

    @Test
    void containerdDefaultsToCentralEvenWithGenericMavenRepository() throws IOException {
        writeModule("containerd-deployment-provider", "");
        recipe(V2_HEADER + "controlPlane: {modules: [containerd-deployment-provider], build: {mode: native, builder: container}}\n");
        run("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-Dmaven.repo.local=" + outsideDir);
        assertThat(containerBuild()).contains("containerd_maven_repo="
                + projectDir.resolve("tools/native-java/empty-maven-repo"));
        assertThat(containerBuild()).noneMatch(argument -> argument.contains("-PcontainerdMavenLocal=true")
                || argument.contains("-Dmaven.repo.local="));
    }

    @Test
    void multiArchContainerdUsesExplicitLocalRepositoryOnly() throws IOException {
        writeModule("containerd-deployment-provider", "");
        recipe(MULTI_ARCH.replace("modules: []", "modules: [containerd-deployment-provider]"));
        Path repository = Files.createDirectories(outsideDir.resolve("maven repo with spaces"));
        run("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-PrecipeBuilder=multi",
                "-PcontainerdMavenLocal=true", "-Dmaven.repo.local=" + repository);
        assertThat(buildxBuild(MA_CP, false)).contains("containerd_maven_repo=" + repository,
                "GRADLE_ARGS=-PnanofaasBuildType=native -PcontrolPlaneModules=containerd-deployment-provider"
                        + " -PcontainerdMavenLocal=true -Dmaven.repo.local=/tmp/containerd-m2");
    }

    @Test
    void previewShowsTheContainerBuilder() throws IOException {
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: native, builder: container, native: {gc: G1}}}\n");

        assertThat(run("validateRecipe", "-Precipe=recipe.yaml").getOutput()).contains(
                "docker build -f tools/native-java/Dockerfile --target native-executable (container builder, oracle)");
    }

    @Test
    void onlyHostBuiltNativeImagesNeedALinuxHost() {
        RecipeTasks.Target host = new RecipeTasks.Target("controlPlane", "control-plane", "control-plane", "java", "native",
                ":control-plane:nativeCompile", null, null, "control-plane/", "img", null, null,
                new RecipeBuildProperties.NativeOptions("3", "serial", List.of(), "host", null, null));
        RecipeTasks.Target container = new RecipeTasks.Target("controlPlane", "control-plane", "control-plane", "java",
                "native", ":control-plane:nativeCompile", null, null, "control-plane/", "img", null, null,
                new RecipeBuildProperties.NativeOptions("3", "serial", List.of(), "container", "community", null));

        assertThat(RecipeTasks.hostProblem("Mac OS X", host, 2)).contains("Linux host")
                .contains("use build.builder: container");
        // v1 has no build.builder: point to the version that does instead of suggesting an invalid field.
        assertThat(RecipeTasks.hostProblem("Mac OS X", host, 1)).contains("Linux host")
                .contains("build.builder: container needs schemaVersion: 2").doesNotContain("; use build.builder");
        assertThat(RecipeTasks.hostProblem("Mac OS X", container, 2)).isNull();
        assertThat(RecipeTasks.hostProblem("Linux", host, 1)).isNull();
    }


    @Test
    void skippingCleanRecipeStillRefusesAnUnownedOutputWhenEveryComponentIsContainerBuilt() throws IOException {
        // Nothing for stageRecipe to copy: its Sync is skipped as NO-SOURCE, and so is its own ownership check.
        recipe(V2_HEADER + "controlPlane: {modules: [], build: {mode: native, builder: container}, config: {a: 1}}\n");
        Path unrelated = Files.createDirectories(outsideDir.resolve("skip-clean-container"));
        Files.writeString(unrelated.resolve("keep.txt"), "user data");
        Files.writeString(unrelated.resolve("distribution.json"), "user report");

        assertThat(fails("assembleRecipe", "-x", "cleanRecipe", "-Precipe=recipe.yaml", docker(), output(unrelated)))
                .contains("is not empty and holds no recipe output");
        assertThat(unrelated.resolve("keep.txt")).hasContent("user data");
        assertThat(unrelated.resolve("distribution.json")).hasContent("user report");
        assertThat(unrelated.resolve("control-plane")).doesNotExist();
    }

    @Test
    void multiArchAssemblyBuildsEveryImageWithBuildxIntoTheCacheOnly() throws IOException {
        recipe(MULTI_ARCH);

        run("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-PrecipeBuilder=multi");

        Path root = projectDir.toRealPath();
        List<List<String>> calls = dockerCalls();
        assertThat(calls.getFirst()).containsExactly("buildx", "inspect", "--bootstrap", "--builder", "multi");
        assertThat(buildxBuild(MA_CP, false)).containsExactly("buildx", "build", "--builder", "multi",
                "--platform", "linux/amd64,linux/arm64", "--provenance=mode=max", "-t", MA_CP,
                "-f", root.resolve("tools/native-java/Dockerfile").toString(), "--target", "recipe-native",
                "--build-context", "recipe=" + root.resolve("build/recipes/demo/control-plane"),
                "--build-context", "containerd_maven_repo=" + root.resolve("tools/native-java/empty-maven-repo"),
                "--build-arg", "NATIVE_TASK=:control-plane:nativeCompile",
                "--build-arg", "NATIVE_BINARY=platform/control-plane/build/native/nativeCompile/control-plane",
                "--build-arg", "GRAALVM_DISTRIBUTION=community",
                "--build-arg", "GRADLE_ARGS=-PnanofaasBuildType=native -PcontrolPlaneModules=none",
                "--build-arg", "NATIVE_AOT_CONFIG=" + base64("nanofaas:\n  metrics:\n    profile: basic\n"),
                root.toString());
        assertThat(buildxBuild("registry.example:5000/team/ws-java:1.0.0", false)).endsWith("-f",
                root.resolve("deploy/recipes/Dockerfile.jvm").toString(),
                root.resolve("build/recipes/demo/functions/java/word-stats").toString());
        assertThat(buildxBuild("registry.example:5000/team/ws-python:1.0.0", false)).endsWith("-f",
                root.resolve("functions/python/word-stats/Dockerfile").toString(), root.toString());
        assertThat(buildxBuild("registry.example:5000/team/warm-echo:1.0.0", false)).contains("--target", "recipe-native",
                "recipe=" + root.resolve("build/recipes/demo/services/java/warm-echo"));
        assertThat(calls).noneMatch(call -> call.getFirst().equals("build") || call.getFirst().equals("image")
                || call.contains("--push"));

        Path staged = projectDir.resolve("build/recipes/demo");
        assertThat(projectDir.resolve("markers/control-plane-nativeCompile")).doesNotExist();
        assertThat(staged.resolve("control-plane/config/recipe.yaml")).content().contains("profile: basic");
        assertThat(staged.resolve("control-plane/application")).doesNotExist();
        assertThat(staged.resolve("services/java/warm-echo")).isDirectory();
        assertThat(report().at("/components/3/artifact").isNull()).isTrue();
        assertThat(report().at("/components/3/files").isEmpty()).isTrue();
        assertThat(RecipeOutput.validReport(report())).isTrue();
        JsonNode image = image(report(), MA_CP);
        assertThat(image.get("status").asText()).isEqualTo("built");
        assertThat(image.get("platforms").toString()).isEqualTo("[\"linux/amd64\",\"linux/arm64\"]");
        assertThat(image.get("provenance").asBoolean()).isTrue();
        assertThat(image.has("id")).isFalse();
    }

    @Test
    void multiArchChecksTheBuilderBeforeEmptyingTheOutput() throws IOException {
        recipe(V2_HEADER + "registry: {repository: registry.example/team, tag: t, platforms: [linux/amd64, linux/arm64]}\n"
                + "controlPlane: {modules: [], build: {mode: jvm}, container: {image: cp}}\n");
        run("assembleRecipe", "-Precipe=recipe.yaml", docker());
        Files.writeString(projectDir.resolve("builder-platforms"), "Platforms: linux/arm64\n");
        Files.delete(projectDir.resolve("docker.log"));

        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker()))
                .contains("cannot build [linux/amd64]").contains("-PrecipeBuilder");
        assertThat(projectDir.resolve("build/recipes/demo/distribution.json")).exists();
        assertThat(dockerCalls()).containsExactly(List.of("buildx", "inspect", "--bootstrap"));
    }

    @Test
    void multiArchRejectsHostBuiltNativeImagesAndAStrayBuilder() throws IOException {
        recipe(V2_HEADER + "registry: {repository: registry.example/team, tag: t, platforms: [linux/amd64, linux/arm64]}\n"
                + "controlPlane: {modules: [], build: {mode: native}, container: {image: cp}}\n");
        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker())).contains("controlPlane.container.image")
                .contains("builder: host").contains("use build.builder: container");

        recipe(V2_HEADER + "registry: {repository: registry.example/team, tag: t}\n"
                + "controlPlane: {modules: [], build: {mode: jvm}, container: {image: cp}}\n");
        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-PrecipeBuilder=multi"))
                .contains("-PrecipeBuilder").contains("registry.platforms");
        assertThat(projectDir.resolve("docker.log")).doesNotExist();
    }

    @Test
    void multiArchWithoutImagesNeedsNoBuilder() throws IOException {
        recipe(V2_HEADER + "registry: {repository: registry.example/team, tag: t, platforms: [linux/amd64]}\n" + CP_JVM);

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        assertThat(projectDir.resolve("docker.log")).as("no image, so no builder to check").doesNotExist();
    }

    @Test
    void hostBuiltNativeImageOnTheHostPlatformPackagesTheStagedExecutable() throws IOException {
        String host = RecipeBuildx.hostPlatform(System.getProperty("os.arch"));
        org.junit.jupiter.api.Assumptions.assumeTrue(host != null, "no image platform for this architecture");
        recipe(V2_HEADER + "registry: {repository: registry.example/team, tag: t, platforms: [" + host + "]}\n"
                + "controlPlane: {modules: [], build: {mode: native}, container: {image: cp}}\n");

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        Path root = projectDir.toRealPath();
        assertThat(projectDir.resolve("markers/control-plane-nativeCompile")).exists();
        assertThat(projectDir.resolve("build/recipes/demo/control-plane/application")).isExecutable();
        assertThat(buildxBuild("registry.example/team/cp:t", false)).containsSubsequence("--platform", host,
                "--provenance=false", "-f", root.resolve("deploy/recipes/Dockerfile.native").toString(),
                root.resolve("build/recipes/demo/control-plane").toString());
    }

    @Test
    void previewShowsTheBuildxPath() throws IOException {
        recipe(V2_HEADER + "registry: {repository: registry.example/team, tag: t, platforms: [linux/amd64, linux/arm64],"
                + " provenance: true}\ncontrolPlane: {modules: [], build: {mode: native, builder: container},"
                + " container: {image: cp}}\n");

        assertThat(run("validateRecipe", "-Precipe=recipe.yaml").getOutput())
                .contains("docker buildx build -f tools/native-java/Dockerfile --target recipe-native"
                        + " (container builder, community)")
                .contains("image registry.example/team/cp:t (docker buildx build --platform linux/amd64,linux/arm64,"
                        + " provenance: max)");
    }

    private static final String MULTI_ARCH_PUBLISH = V2_HEADER + """
            registry: {repository: registry.example:5000/team, tag: "1.0.0", platforms: [linux/amd64, linux/arm64], provenance: true}
            controlPlane: {modules: [], build: {mode: jvm}, container: {image: control-plane}}
            functions: [{name: word-stats, sdk: python, container: {image: ws-python}}]
            """;
    private static final String MA_PY = "registry.example:5000/team/ws-python:1.0.0";

    @Test
    void multiArchPublishPushesTheAssembledBuildsAndRecordsIndexAndPlatformDigests() throws IOException {
        recipe(MULTI_ARCH_PUBLISH);

        run("publishRecipe", "-Precipe=recipe.yaml", docker());

        List<List<String>> calls = dockerCalls();
        List<String> assembled = buildxBuild(MA_CP, false);
        List<String> pushed = buildxBuild(MA_CP, true);
        assertThat(calls.lastIndexOf(buildxBuild(MA_PY, false))).isLessThan(calls.indexOf(pushed));
        List<String> withoutPush = new ArrayList<>(pushed);
        withoutPush.subList(withoutPush.indexOf("--push"), withoutPush.indexOf("--push") + 3).clear();
        assertThat(withoutPush).as("the push repeats the assembled build").isEqualTo(assembled);
        assertThat(pushed.get(pushed.indexOf("--push") + 1)).isEqualTo("--metadata-file");
        assertThat(calls).contains(List.of("buildx", "imagetools", "inspect",
                "registry.example:5000/team/control-plane@" + digestOf("index-" + MA_CP), "--raw"));
        assertThat(calls).noneMatch(call -> call.getFirst().equals("push"));

        JsonNode image = image(report(), MA_CP);
        assertThat(image.get("status").asText()).isEqualTo("published");
        assertThat(image.get("digest").asText()).isEqualTo(digestOf("index-" + MA_CP));
        assertThat(image.get("manifests").toString()).isEqualTo("{\"linux/amd64\":\"" + digestOf(MA_CP + "@linux/amd64")
                + "\",\"linux/arm64\":\"" + digestOf(MA_CP + "@linux/arm64") + "\"}");
        assertThat(image(report(), MA_PY).get("status").asText()).isEqualTo("published");
    }

    @Test
    void multiArchPublishOfOnePlatformWithoutProvenanceRecordsItsManifest() throws IOException {
        recipe(V2_HEADER + "registry: {repository: registry.example:5000/team, tag: \"1.0.0\", platforms: [linux/arm64]}\n"
                + "controlPlane: {modules: [], build: {mode: jvm}, container: {image: control-plane}}\n");

        run("publishRecipe", "-Precipe=recipe.yaml", docker());

        assertThat(buildxBuild(MA_CP, true)).contains("--provenance=false");
        JsonNode image = image(report(), MA_CP);
        assertThat(image.get("provenance").asBoolean()).isFalse();
        assertThat(image.get("manifests").toString()).isEqualTo("{\"linux/arm64\":\"" + digestOf("index-" + MA_CP) + "\"}");
    }

    @Test
    void multiArchPublishWithAMissingPlatformIsUnverified() throws IOException {
        recipe(MULTI_ARCH_PUBLISH);
        Files.writeString(projectDir.resolve("drop-linux-arm64"), "");

        assertThat(fails("publishRecipe", "-Precipe=recipe.yaml", docker())).contains(MA_CP
                + " was pushed, but its platforms [linux/amd64] do not match [linux/amd64, linux/arm64]");
        JsonNode image = image(report(), MA_CP);
        assertThat(image.get("status").asText()).isEqualTo("published-unverified");
        assertThat(image.get("digest").asText()).isEqualTo(digestOf("index-" + MA_CP));
        assertThat(image.has("manifests")).isFalse();
        assertThat(image(report(), MA_PY).get("status").asText()).isEqualTo("built");
    }

    @Test
    void multiArchPublishWithoutBuildMetadataIsUnverified() throws IOException {
        recipe(MULTI_ARCH_PUBLISH);
        Files.writeString(projectDir.resolve("no-digest"), "");

        assertThat(fails("publishRecipe", "-Precipe=recipe.yaml", docker()))
                .contains(MA_CP + " was pushed, but its digest could not be read from the build metadata");
        JsonNode image = image(report(), MA_CP);
        assertThat(image.get("status").asText()).isEqualTo("published-unverified");
        assertThat(image.get("digest").isNull()).isTrue();
        assertThat(dockerCalls()).noneMatch(call -> call.contains("imagetools"));
    }

    @Test
    void multiArchPublishWithAnUnreadableMetadataFileIsUnverified() throws IOException {
        recipe(MULTI_ARCH_PUBLISH);
        Files.writeString(projectDir.resolve("remove-metadata"), "");

        assertThat(fails("publishRecipe", "-Precipe=recipe.yaml", docker()))
                .contains(MA_CP + " was pushed, but its digest could not be read from the build metadata")
                .contains("already published before it: []");
        JsonNode image = image(report(), MA_CP);
        assertThat(image.get("status").asText()).isEqualTo("published-unverified");
        assertThat(image.get("digest").isNull()).isTrue();
    }

    @Test
    void multiArchFailedSecondPushKeepsTheFirstSuccess() throws IOException {
        recipe(MULTI_ARCH_PUBLISH);
        Files.writeString(projectDir.resolve("fail-push-2"), "");

        assertThat(fails("publishRecipe", "-Precipe=recipe.yaml", docker()))
                .contains("docker buildx build --push " + MA_PY + " failed")
                .contains("already published: [" + MA_CP + "@" + digestOf("index-" + MA_CP) + "]");
        assertThat(image(report(), MA_CP).get("status").asText()).isEqualTo("published");
        assertThat(image(report(), MA_PY).get("status").asText()).isEqualTo("failed");
    }

    private static final String FULL_RECIPE = HEADER + """
            registry: {repository: registry.example:5000/team, tag: "1.0.0"}
            controlPlane:
              modules: []
              build: {mode: jvm}
              jvm: {args: ['-Xmx128m', '-Dgreeting=hello world', '-Dquote="x"', 'C:\\tmp']}
              container: {image: control-plane}
              config: {nanofaas: {metrics: {profile: basic}}}
            functions:
              - {name: word-stats, sdk: java-lite, build: {mode: native}, container: {image: ws-lite}}
              - {name: word-stats, sdk: java, build: {mode: jvm}}
              - {name: word-stats, sdk: python, container: {image: ws-python}}
            """;

    @Test
    void assembleBuildsOnlySelectedArtifactsAndImagesWithoutPushing() throws IOException {
        recipe(FULL_RECIPE);

        BuildResult result = run("assembleRecipe", "-Precipe=recipe.yaml", "-PrecipeTag=2.0.0", docker());

        assertThat(result.task(":control-plane:bootJar").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(result.task(":functions:java:word-stats-lite:nativeCompile").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(result.task(":functions:java:word-stats:bootJar").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(result.task(":control-plane:nativeCompile")).isNull();
        assertThat(result.task(":functions:java:word-stats-lite:installDist")).isNull();
        assertThat(result.task(":functions:java:word-stats:nativeCompile")).isNull();

        Path out = projectDir.resolve("build/recipes/demo");
        assertThat(out.resolve("control-plane/app.jar")).isRegularFile();
        // Fixed control-plane flags first, so the recipe's options (later on the command line) win.
        assertThat(Files.readString(out.resolve("control-plane/jvm.options")))
                .startsWith(CONTROL_PLANE_FLAGS)
                .endsWith("\"-Xmx128m\"\n\"-Dgreeting=hello world\"\n\"-Dquote=\\\"x\\\"\"\n\"C:\\\\tmp\"\n")
                .doesNotContain("UseSerialGC");
        assertThat(Files.readString(out.resolve("control-plane/launch.args"))).isEqualTo("\"-jar\"\n\"app.jar\"\n");
        assertThat(Files.readString(out.resolve("control-plane/config/recipe.yaml"))).contains("profile: basic");
        assertThat(out.resolve("functions/java-lite/word-stats/application")).isExecutable();
        assertThat(out.resolve("functions/java-lite/word-stats/unrelated.txt")).doesNotExist();
        assertThat(out.resolve("functions/java/word-stats/app.jar")).isRegularFile();
        assertThat(Files.readString(out.resolve("functions/java/word-stats/jvm.options"))).isEmpty();
        assertThat(out.resolve("functions/python")).doesNotExist();

        Path root = projectDir.toRealPath();
        assertThat(dockerCalls().stream().filter(call -> call.getFirst().equals("build")).toList()).containsExactlyInAnyOrder(
                List.of("build", "-f", root.resolve("deploy/recipes/Dockerfile.jvm").toString(),
                        "-t", "registry.example:5000/team/control-plane:2.0.0", root.resolve("build/recipes/demo/control-plane").toString()),
                List.of("build", "-f", root.resolve("deploy/recipes/Dockerfile.native").toString(),
                        "-t", "registry.example:5000/team/ws-lite:2.0.0",
                        root.resolve("build/recipes/demo/functions/java-lite/word-stats").toString()),
                List.of("build", "-f", root.resolve("functions/python/word-stats/Dockerfile").toString(),
                        "-t", "registry.example:5000/team/ws-python:2.0.0", root.toString()));

        String report = Files.readString(out.resolve("distribution.json"));
        assertThat(report)
                .contains("\"schemaVersion\" : 2", "\"tag\" : \"2.0.0\"", "\"source\" : null", "\"modules\" : [ ]")
                .contains("\"sha256\" : \"" + sha256(projectDir.resolve("recipe.yaml")) + "\"")
                .contains("\"reference\" : \"registry.example:5000/team/ws-python:2.0.0\"", "\"status\" : \"built\"")
                .contains("\"artifact\" : \"functions/java-lite/word-stats/\"")
                .doesNotContain("profile", "digest");
    }

    @Test
    void controlPlaneKeepsDefaultTuningWithoutJvmArgs() throws IOException {
        recipe(HEADER + CP_JVM);

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        Path controlPlane = projectDir.resolve("build/recipes/demo/control-plane");
        assertThat(Files.readString(controlPlane.resolve("jvm.options"))).isEqualTo(CONTROL_PLANE_FLAGS + "\"-XX:+UseSerialGC\"\n");
        assertThat(controlPlane.resolve("config")).doesNotExist();
        assertThat(dockerCalls()).isEmpty();
    }

    @Test
    void liteJvmStagesClasspathAndMainClass() throws IOException {
        recipe(HEADER + CP_JVM + "functions: [{name: word-stats, sdk: java-lite, build: {mode: jvm}}]\n");

        BuildResult result = run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        Path function = projectDir.resolve("build/recipes/demo/functions/java-lite/word-stats");
        assertThat(result.task(":functions:java:word-stats-lite:installDist").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(function.resolve("lib/word-stats-lite.jar")).isRegularFile();
        assertThat(function.resolve("bin")).doesNotExist();
        assertThat(Files.readString(function.resolve("launch.args")))
                .isEqualTo("\"-cp\"\n\"lib/*\"\n\"demo.WordStatsLite\"\n");
    }

    @Test
    void builderFailureFailsAssemblyWithoutReport() throws IOException {
        recipe(FULL_RECIPE);
        Files.writeString(projectDir.resolve("fail-build"), "");

        assertThat(fails("assembleRecipe", "-Precipe=recipe.yaml", docker())).contains("fake docker build failed");
        assertThat(projectDir.resolve("build/recipes/demo/distribution.json")).doesNotExist();
    }

    @Test
    void reassemblyDropsRemovedFunctionsAndStaleReport() throws IOException {
        recipe(FULL_RECIPE);
        run("assembleRecipe", "-Precipe=recipe.yaml", docker());
        Path report = projectDir.resolve("build/recipes/demo/distribution.json");
        Files.writeString(report, Files.readString(report).replace("\"built\"", "\"published\", \"digest\" : \"sha256:old\""));

        recipe(HEADER + CP_JVM + "functions: [{name: word-stats, sdk: python, container: {image: ws-python}}]\n");
        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        assertThat(projectDir.resolve("build/recipes/demo/functions/java-lite")).doesNotExist();
        assertThat(projectDir.resolve("build/recipes/demo/control-plane/config")).doesNotExist();
        assertThat(Files.readString(report)).doesNotContain("sha256:old", "java-lite", "published");
    }

    @Test
    void untrackedSourcesMakeTheReportDirty() throws Exception {
        recipe(HEADER + CP_JVM);
        git("init", "-q");
        git("add", "-A");
        git("-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-q", "-m", "fixture");
        write("functions/python/untracked/Dockerfile", "FROM scratch\n");

        runner("assembleRecipe", "-Precipe=recipe.yaml", docker())
                .withEnvironment(Map.of("PATH", System.getenv("PATH"))).build();

        assertThat(report().get("source").get("revision").asText()).hasSize(40);
        assertThat(report().get("source").get("dirty").asBoolean()).isTrue();
    }


    @Test
    void anOutputInsideTheRepositoryDoesNotMakeTheReportDirty() throws Exception {
        recipe(HEADER + CP_JVM);
        write(".gitignore", "build/\n.gradle/\nmarkers/\n");   // Gradle's and the fixture's own outputs
        git("init", "-q");
        git("add", "-A");
        git("-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-q", "-m", "fixture");

        runner("assembleRecipe", "-Precipe=recipe.yaml", docker(), "-PrecipeOutput=recipe-out")
                .withEnvironment(Map.of("PATH", System.getenv("PATH"))).build();

        JsonNode report = new ObjectMapper().readTree(projectDir.resolve("recipe-out/distribution.json").toFile());
        assertThat(report.get("source").get("revision").asText()).hasSize(40);
        assertThat(report.get("source").get("dirty").asBoolean()).isFalse();
    }

    private void git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", projectDir.toString()));
        command.addAll(List.of(arguments));
        assertThat(new ProcessBuilder(command).inheritIO().start().waitFor()).isZero();
    }

    @Test
    void assembleRequiresRecipe() {
        assertThat(fails("assembleRecipe")).contains("assembleRecipe requires -Precipe=<file>");
    }

    private static final String CP_REF = "registry.example:5000/team/control-plane:2.0.0";
    private static final String LITE_REF = "registry.example:5000/team/ws-lite:2.0.0";
    private static final String PYTHON_REF = "registry.example:5000/team/ws-python:2.0.0";

    @Test
    void publishPushesAfterAllBuildsAndRecordsRegistryDigests() throws IOException {
        recipe(FULL_RECIPE);

        run("publishRecipe", "-Precipe=recipe.yaml", "-PrecipeTag=2.0.0", docker());

        List<List<String>> calls = dockerCalls();
        List<String> commands = calls.stream().map(List::getFirst).toList();
        assertThat(commands.lastIndexOf("build")).isLessThan(commands.indexOf("push"));
        assertThat(calls.stream().filter(call -> call.getFirst().equals("push")))
                .containsExactly(List.of("push", CP_REF), List.of("push", LITE_REF), List.of("push", PYTHON_REF));
        JsonNode report = report();
        assertThat(report.get("tag").asText()).isEqualTo("2.0.0");
        assertThat(image(report, CP_REF).get("status").asText()).isEqualTo("published");
        assertThat(image(report, CP_REF).get("digest").asText()).isEqualTo(digestOf(CP_REF));
        assertThat(image(report, PYTHON_REF).get("digest").asText()).isEqualTo(digestOf(PYTHON_REF));
    }

    @Test
    void publishChecksPrerequisitesBeforeBuilding() throws IOException {
        recipe(HEADER + "controlPlane: {modules: [], build: {mode: jvm}, container: {image: cp}}\n");
        assertThat(fails(":publishRecipe", "-Precipe=recipe.yaml", docker()))
                .contains("publishRecipe requires a registry section");

        recipe(HEADER + "registry: {repository: registry.example/team, tag: t}\n" + CP_JVM);
        assertThat(fails("publishRecipe", "-Precipe=recipe.yaml", docker())).contains("publishRecipe found no images");

        assertThat(projectDir.resolve("markers")).doesNotExist();
        assertThat(projectDir.resolve("docker.log")).doesNotExist();
    }

    @Test
    void failedSecondPushKeepsTheFirstSuccessInTheReport() throws IOException {
        recipe(FULL_RECIPE);
        Files.writeString(projectDir.resolve("fail-push-2"), "");

        String output = fails("publishRecipe", "-Precipe=recipe.yaml", "-PrecipeTag=2.0.0", docker());

        assertThat(output).contains("docker push " + LITE_REF + " failed")
                .contains("already published: [" + CP_REF + "@" + digestOf(CP_REF) + "]");
        JsonNode report = report();
        assertThat(image(report, CP_REF).get("status").asText()).isEqualTo("published");
        assertThat(image(report, CP_REF).get("digest").asText()).isEqualTo(digestOf(CP_REF));
        assertThat(image(report, LITE_REF).get("status").asText()).isEqualTo("failed");
        assertThat(image(report, PYTHON_REF).get("status").asText()).isEqualTo("built");
        assertThat(dockerCalls()).doesNotContain(List.of("push", PYTHON_REF));
    }

    @Test
    void missingPushDigestFallsBackToTheMatchingRepoDigest() throws IOException {
        recipe(PUBLISH_CP_ONLY);
        Files.writeString(projectDir.resolve("no-digest"), "");
        String other = "sha256:" + "c".repeat(64);
        String matching = "sha256:" + "d".repeat(64);
        Files.writeString(projectDir.resolve("repo-digests"), "[\"registry.example:5000/team/other@" + other
                + "\",\"registry.example:5000/team/control-plane@" + matching + "\"]\n");

        run("publishRecipe", "-Precipe=recipe.yaml", docker());

        assertThat(dockerCalls()).contains(List.of("image", "inspect", "--format", "{{json .RepoDigests}}",
                "registry.example:5000/team/control-plane:1.0.0"));
        assertThat(image(report(), "registry.example:5000/team/control-plane:1.0.0").get("digest").asText())
                .isEqualTo(matching);
    }

    @Test
    void undeterminableDigestIsReportedAsPublishedUnverified() throws IOException {
        recipe(PUBLISH_CP_ONLY);
        Files.writeString(projectDir.resolve("no-digest"), "");

        assertThat(fails("publishRecipe", "-Precipe=recipe.yaml", docker()))
                .contains("registry.example:5000/team/control-plane:1.0.0 was pushed, but its registry digest");
        JsonNode image = image(report(), "registry.example:5000/team/control-plane:1.0.0");
        assertThat(image.get("status").asText()).isEqualTo("published-unverified");
        assertThat(image.get("digest").isNull()).isTrue();
    }

    @Test
    void reassemblyAfterPublishForgetsPublication() throws IOException {
        recipe(PUBLISH_CP_ONLY);
        run("publishRecipe", "-Precipe=recipe.yaml", docker());

        run("assembleRecipe", "-Precipe=recipe.yaml", docker());

        assertThat(Files.readString(projectDir.resolve("build/recipes/demo/distribution.json")))
                .contains("\"status\" : \"built\"").doesNotContain("digest", "published");
    }

    @Test
    void publishRequiresRecipe() {
        assertThat(fails("publishRecipe")).contains("publishRecipe requires -Precipe=<file>");
    }

    private static final String PUBLISH_CP_ONLY = HEADER + """
            registry: {repository: registry.example:5000/team, tag: "1.0.0"}
            controlPlane: {modules: [], build: {mode: jvm}, container: {image: control-plane}}
            """;

    private JsonNode report() throws IOException {
        return new ObjectMapper().readTree(projectDir.resolve("build/recipes/demo/distribution.json").toFile());
    }

    private static JsonNode image(JsonNode report, String reference) {
        for (JsonNode component : report.get("components")) {
            if (component.path("image").path("reference").asText().equals(reference)) {
                return component.get("image");
            }
        }
        throw new AssertionError("no image " + reference + " in " + report);
    }

    private static String base64(String text) {
        return java.util.Base64.getEncoder().encodeToString(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String digestOf(String reference) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(reference.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String imageIdOf(String reference) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("id-" + reference).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private String docker() {
        return "-PrecipeDocker=" + projectDir.resolve("bin/docker");
    }

    private List<List<String>> dockerCalls() throws IOException {
        Path log = projectDir.resolve("docker.log");
        List<List<String>> calls = new ArrayList<>();
        if (!Files.exists(log)) {
            return calls;
        }
        List<String> current = new ArrayList<>();
        for (String line : Files.readAllLines(log)) {
            if (line.equals("--")) {
                calls.add(current);
                current = new ArrayList<>();
            } else {
                current.add(line);
            }
        }
        return calls;
    }

    private static String sha256(Path file) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static final String CONTROL_PLANE_FLAGS = """
            "-XX:MaxRAMPercentage=70"
            "-Xss256k"
            "-Dspring.main.banner-mode=off"
            "-Dspring.jmx.enabled=false"
            "-Dspring.devtools.restart.enabled=false"
            "-Dmanagement.endpoints.enabled-by-default=false"
            """;

    private static final String CP_JVM = "controlPlane: {modules: [], build: {mode: jvm}}\n";

    private void writeJavaFunction(String name, String sdk, String fakes) throws IOException {
        write("functions/java/" + name + "/build.gradle", """
                plugins { id 'java' }
                apply from: rootProject.file('marker.gradle')
                dependencies { implementation project('%s') }
                %s
                """.formatted(sdk, fakes));
    }

    private void writeModule(String id, String conflicts) throws IOException {
        write("platform/modules/" + id + "/build.gradle", "");
        write("platform/modules/" + id + "/module.properties", "schemaVersion=1\nid=" + id
                + "\ndefaultEnabled=false\nrequires.strong=\nrequires.weak=\nrequires.oneOf=\nconflicts=" + conflicts + "\n");
    }

    private void multirepoRecipe(String filename) throws IOException {
        try (var source = getClass().getResourceAsStream("/multirepo/" + filename)) {
            Files.copy(java.util.Objects.requireNonNull(source), projectDir.resolve("recipe.yaml"));
        }
    }

    private void recipe(String content) throws IOException {
        write("recipe.yaml", content);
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
