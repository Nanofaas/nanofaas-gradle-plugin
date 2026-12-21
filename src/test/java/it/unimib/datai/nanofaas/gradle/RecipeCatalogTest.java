package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class RecipeCatalogTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;
    Path catalog, sdk, family, runtime, recipe;
    String git, rev;
    ObjectNode component, sdkPin;

    @BeforeEach void fixture() throws Exception {
        catalog = temp.resolve("catalog");
        sdk = temp.resolve("sdk");
        family = catalog.resolve("functions/echo");
        runtime = family.resolve("python");
        recipe = catalog.resolve("recipe.yaml");
        Files.createDirectories(runtime);
        Files.copy(getClass().getResourceAsStream("/multirepo/catalog/catalog.yaml"), catalog.resolve("catalog.yaml"));
        write(family, "function.yaml", "schemaVersion: 1\nname: echo\ndescription: Echo input\nversion: 2.0.0\n");
        write(sdk, "catalog.yaml", "schemaVersion: 1\nversion: 1.2.3\nentries:\n  python: {path: sdks/python}\n");
        write(sdk, "sdks/python/sdk.yaml", "schemaVersion: 1\nid: python\nruntime: python\ntemplates: templates\n");
        write(sdk, "sdks/python/templates/example", "template");
        git = sdk.toUri().toString().replaceAll("/$", "");
        run(sdk, "init", "-q");
        run(sdk, "add", ".");
        run(sdk, "-c", "user.name=Tests", "-c", "user.email=t@example.org", "commit", "-qm", "SDK");
        rev = run(sdk, "rev-parse", "HEAD");
        sdkPin = JSON.createObjectNode().put("git", git).put("rev", rev).put("version", "1.2.3");
        component = JSON.createObjectNode().put("name","echo").put("sdk","python");
        component.set("sdkSource", sdkPin);
        write(runtime, "pyproject.toml", """
                [project]
                name = "echo"
                dependencies = ["nanofaas-sdk"]
                [tool.uv.sources]
                nanofaas-sdk = {git = "%s", rev = "%s", subdirectory = "sdks/python"}
                """.formatted(git, rev));
        lock(git, rev);
        write(runtime, "Dockerfile", "FROM scratch\n");
    }

    private void lock(String origin, String revision) throws Exception {
        write(runtime, "uv.lock", """
                [[package]]
                name = "nanofaas-sdk"
                version = "1.2.3"
                source = { git = "%s?rev=%s&subdirectory=sdks/python#%s" }
                """.formatted(origin, rev, revision));
    }

    @Test void catalogDistinguishesGitFailureFromDirtySourcesWithoutLeakingDiagnostics() throws Exception {
        var unknown = sdkPin.deepCopy().put("rev", "0".repeat(40));
        assertThatThrownBy(() -> RecipeCatalog.checkout(catalog, unknown, recipe))
                .hasMessageContaining("git checkout failed")
                .hasMessageNotContaining("fatal:")
                .hasNoCause();

        Path resolved = RecipeCatalog.checkout(catalog, sdkPin, recipe);
        write(resolved, "private-source", "untracked");
        assertThatThrownBy(() -> RecipeCatalog.checkout(catalog, sdkPin, recipe))
                .hasMessageContaining("untracked sources")
                .hasMessageNotContaining("private-source")
                .hasNoCause();
        write(resolved, "sdks/python/templates/example", "changed");
        assertThatThrownBy(() -> RecipeCatalog.checkout(catalog, sdkPin, recipe))
                .hasMessageContaining("tracked modifications")
                .hasNoCause();
    }

    @Test void dockerfileServiceCanSelectAPinnedSdkEntry() throws Exception {
        write(sdk, "sdks/python/Dockerfile", "FROM scratch\n");
        run(sdk, "add", ".");
        run(sdk, "-c", "user.name=Tests", "-c", "user.email=t@example.org", "commit", "-qm", "image");
        sdkPin.put("rev", run(sdk, "rev-parse", "HEAD"));
        write(catalog, "recipe.yaml", """
                schemaVersion: 3
                name: demo
                services:
                  - {name: worker, sdk: dockerfile, sdkEntry: python, container: {image: worker}}
                """);
        var service = new RecipeReader().read(recipe, null).data().at("/services/0");
        var pins = JSON.createObjectNode();
        pins.set("sdks", sdkPin);
        var resolved = RecipeCatalog.resolve(catalog, service, recipe, "service", pins);
        assertThat(resolved.source().get("revision")).isEqualTo(sdkPin.get("rev"));
        assertThat(resolved.source().get("subdir").asText()).isEqualTo("sdks/python");
        assertThat(resolved.implementation().directory().resolve("Dockerfile")).isRegularFile();
        assertThatThrownBy(() -> RecipeCatalog.resolve(catalog, service, recipe, "service", null))
                .hasMessageContaining("sdks");
    }

    @Test void resolvesOnlySelectedCatalogEntryAndNativeSdk() throws Exception {
        byte[] before = Files.readAllBytes(runtime.resolve("uv.lock"));
        var resolved = resolve(null);
        assertThat(resolved.implementation().directory()).isEqualTo(runtime.toRealPath());
        assertThat(resolved.sdkSource().path("origin").asText()).isEqualTo(git);
        assertThat(resolved.sdkSource().path("revision").asText()).isEqualTo(rev);
        assertThat(resolved.sdkSource().path("subdir").asText()).isEqualTo("sdks/python");
        assertThat(resolved.sdkDirectory().resolve("sdk.yaml")).isRegularFile();
        assertThat(resolved.source().path("version").asText()).isEqualTo("2.0.0");
        assertThat(Files.readAllBytes(runtime.resolve("uv.lock"))).isEqualTo(before);
        component.put("name","absent");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("absent");
    }

    @Test void standaloneAndCatalogReachSameImplementation() throws Exception {
        var inside = resolve(null);
        component.set("source",JSON.createObjectNode().put("path","functions/echo").put("version","2.0.0"));
        var outside = resolve(null);
        assertThat(outside.implementation()).isEqualTo(inside.implementation());
        assertThat(outside.source().path("local").asBoolean()).isTrue();
        component.withObject("/source").put("version","2.0.1");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("2.0.1").hasMessageContaining("2.0.0");
    }

    @Test void rejectsForkLockRevisionAndSecretWithoutChangingLock() throws Exception {
        lock("https://fork.invalid/sdk",rev);
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("echo").hasMessageContaining("fork.invalid");
        lock(git,"1".repeat(40));
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining(rev).hasMessageContaining("1".repeat(40));
        lock("https://user:secret@fork.invalid/sdk",rev);
        assertThatThrownBy(() -> resolve(null)).hasMessageNotContaining("secret");
        component.remove("sdkSource");
        lock(git,rev);
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("official");
    }

    @Test void checksBomAndIntersectionIncludingPrereleases() throws Exception {
        var bom = JSON.createObjectNode();
        bom.set("sdks",sdkPin.deepCopy().put("rev","1".repeat(40)));
        assertThatThrownBy(() -> resolve(bom)).hasMessageContaining("BOM");
        write(runtime, "deploy.yaml", "sdkRange: '[1.2.3,1.3.0)'\n");
        assertThat(resolve(null).sdkSource().path("version").asText()).isEqualTo("1.2.3");
        write(runtime, "deploy.yaml", "sdkRange: '[1.0.0,1.2.3)'\n");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("1.2.3");
        var pre = sdkPin.deepCopy().put("version","1.2.3-rc.10");
        assertThatCode(() -> RecipeCatalog.verifySdk(pre,pre,"[1.2.3-rc.2,1.2.3)")).doesNotThrowAnyException();
    }

    @Test void rejectsAmbiguousRootAndEscapingPaths() throws Exception {
        write(catalog, "function.yaml", Files.readString(family.resolve("function.yaml")));
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("ambiguous");
        Files.delete(catalog.resolve("function.yaml"));
        Files.createSymbolicLink(catalog.resolve("never-materialized"), sdk);
        component.put("name","absent");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("outside");
        assertThatThrownBy(() -> RecipeCatalog.checkout(catalog,sdkPin.deepCopy().put("subdir","../x"),recipe))
                .hasMessageContaining("subdir");
        assertThatThrownBy(() -> RecipeCatalog.checkout(catalog,sdkPin.deepCopy().put("rev","main"),recipe))
                .hasMessageContaining("rev");
    }

    @Test void listsKindsAndResolvesDockerfileServiceWithoutAnSdk() throws Exception {
        Path service = catalog.resolve("services/warm");
        write(service,"function.yaml","schemaVersion: 1\nname: warm\ndescription: Warm service\n");
        write(service,"dockerfile/Dockerfile","FROM scratch\n");
        var services = RecipeCatalog.list(catalog,"service");
        assertThat(services).extracting(RecipeTasks.Implementation::name).containsExactly("warm");
        var selected = RecipeCatalog.resolve(catalog,JSON.createObjectNode().put("name","warm").put("sdk","dockerfile"),
                recipe,"service",null);
        assertThat(selected.sdkSource()).isNull();
        assertThat(selected.implementation().modes()).isEqualTo(List.of("container"));
    }

    @Test void declaredJavaServiceDoesNotOfferAnUnpinnedDockerfile() throws Exception {
        Path service = catalog.resolve("services/warm");
        write(service,"function.yaml","schemaVersion: 1\nname: warm\ndescription: Warm service\n");
        write(service,"Dockerfile","FROM scratch\n");
        write(service,"build.gradle","plugins { id 'java' }\n");
        write(service,"deploy.yaml","sdkSource: " + sdkPin + "\n");
        assertThat(RecipeCatalog.list(catalog,"service")).extracting(RecipeTasks.Implementation::sdk)
                .containsExactly("java");
        var bypass = JSON.createObjectNode().put("name","warm").put("sdk","dockerfile");
        assertThatThrownBy(() -> RecipeCatalog.resolve(catalog,bypass,recipe,"service",null))
                .isInstanceOf(org.gradle.api.GradleException.class);
    }

    private Path javaLiteComposite() throws Exception {
        Path java = family.resolve("java-lite");
        write(java,"settings.gradle","rootProject.name = 'echo'\nincludeBuild(System.getenv('NANOFAAS_SDK'))\n");
        write(java,"build.gradle","""
                plugins { id 'java' }
                dependencies { implementation 'io.github.nanofaas:sdk-java-lite:1.2.3' }
                tasks.compileJava.doFirst { throw new GradleException('Compilation during validation') }
                """);
        for (String file : List.of("gradlew","gradle/wrapper/gradle-wrapper.jar","gradle/wrapper/gradle-wrapper.properties")) {
            Files.createDirectories(java.resolve(file).getParent());
            Files.copy(Path.of(file),java.resolve(file));
        }
        assertThat(java.resolve("gradlew").toFile().setExecutable(true)).isTrue();
        write(sdk,"settings.gradle","rootProject.name = 'sdk-build'\ninclude(':sdk-java-lite')\nproject(':sdk-java-lite').projectDir = file('sdks/java-lite')\n");
        write(sdk,"sdks/java-lite/build.gradle","plugins { id 'java-library' }\ngroup = 'io.github.nanofaas'\nversion = '1.2.3'\n");
        write(sdk, ".gitignore", ".gradle/\nbuild/\n");
        select("java-lite","java-lite","");
        return java;
    }

    @Test void routesStandaloneNativeImagesThroughBuildxWithThePinnedSdk() throws Exception {
        javaLiteComposite();
        write(catalog, "settings.gradle", "plugins { id 'io.github.nanofaas.build' }\n");
        write(catalog, "docker", """
                #!/bin/sh
                case "$1 $2" in
                  'buildx inspect') echo 'Platforms: linux/amd64, linux/arm64' ;;
                  'buildx build') echo "$*" >> calls ;;
                  *) exit 99 ;;
                esac
                """);
        Path docker = catalog.resolve("docker");
        assertThat(docker.toFile().setExecutable(true)).isTrue();
        component.set("sdkSource", sdkPin.deepCopy().put("id", "java-lite"));
        component.putObject("build").put("mode", "native").put("builder", "container");
        component.putObject("container").put("image", "echo");
        write(catalog, "recipe.yaml", """
                schemaVersion: 3
                name: demo
                registry: {repository: example.org, tag: v1, platforms: [linux/amd64, linux/arm64]}
                functions: [%s]
                """.formatted(component));
        org.gradle.testkit.runner.GradleRunner.create().withProjectDir(catalog.toFile()).withPluginClasspath()
                .withArguments("assembleRecipe", "-PnanofaasRole=functions", "-Precipe=recipe.yaml",
                        "-PrecipeDocker=" + docker).build();
        assertThat(Files.readAllLines(catalog.resolve("calls"))).singleElement().asString()
                .contains("--platform linux/amd64,linux/arm64", "--target recipe-native", "SDK_REVISION=" + rev,
                        "SDK_ROOT=/sdk", "SDK_PROJECT=sdks/java-lite").doesNotContain("--push");
        var result = JSON.readTree(catalog.resolve("build/recipes/demo/distribution.json").toFile()).at("/components/0");
        assertThat(result.path("artifact").isNull()).isTrue();
        assertThat(result.at("/native/builder").asText()).isEqualTo("container");
        assertThat(result.at("/sdkSource/revision").asText()).isEqualTo(rev);
        assertThat(result.at("/image/platforms").size()).isEqualTo(2);
    }

    @Test void verifiesRealGradleCompositeWithoutCompiling() throws Exception {
        Path java = javaLiteComposite();
        assertThat(resolve(null).implementation().directory()).isEqualTo(java.toRealPath());
        var local = RecipeCatalog.resolve(catalog,component,recipe,"function",null,sdk);
        assertThat(local.sdkBuildRoot()).isEqualTo(sdk.toRealPath());
        assertThat(local.sdkSource().path("local").asBoolean()).isTrue();
        assertThat(local.sdkSource().path("revision").asText()).isEqualTo(rev);
        write(java,"settings.gradle","rootProject.name = 'echo'\n");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("Gradle composite SDK");
    }

    @Test void declaredPythonPinAgreesWithLockEvenWithoutSubdirectory() throws Exception {
        write(runtime,"deploy.yaml","sdkSource: " + sdkPin + "\n");
        assertThat(resolve(null).sdkSource().path("subdir").asText()).isEqualTo("sdks/python");
        write(runtime,"deploy.yaml","sdkSource: " + sdkPin.deepCopy().put("version","1.2.4") + "\n");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("1.2.4");
    }

    @Test void localCloneRecordsAbsoluteOriginAsFileUri() throws Exception {
        run(catalog,"init","-q");
        run(catalog,"add",".");
        run(catalog,"-c","user.name=Tests","-c","user.email=t@example.org","commit","-qm","Functions");
        Path upstream = temp.resolve("local source");
        run(catalog,"remote","add","origin",upstream.toString());
        JsonNode source = resolve(null).source();
        assertThat(source.path("local").asBoolean()).isTrue();
        assertThat(source.path("origin").asText()).isEqualTo(upstream.toUri().toString());
    }

    @Test void fileOriginsStayLocalEvenAtPinnedRevision() throws Exception {
        JsonNode selected = resolve(null).sdkSource();
        assertThat(selected.path("origin").asText()).isEqualTo(git);
        assertThat(selected.path("revision").asText()).isEqualTo(rev);
        assertThat(selected.path("local").asBoolean()).isTrue();
    }

    @Test void remappedTransportKeepsDeclaredOriginButCannotPublishAsOfficial() throws Exception {
        Path checkout = resolve(null).sdkBuildRoot();
        run(checkout,"config","url.file:///local-mirror.insteadOf",git);
        var selected = resolve(null).sdkSource();
        assertThat(selected.path("origin").asText()).isEqualTo(git);
        assertThat(selected.path("local").asBoolean()).isTrue();
        run(checkout,"remote","set-url","origin","https://wrong.invalid/sdk");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("checkout origin");
    }

    private Path rustProject() throws Exception {
        write(sdk,"sdks/rust/Cargo.toml","[package]\nname = \"nanofaas-sdk\"\nversion = \"1.2.3\"\n");
        select("rust","rust","");
        Path rust = family.resolve("rust");
        write(rust,"Cargo.toml","[dependencies]\nnanofaas-sdk = {git = \"" + git + "\", rev = \"" + rev + "\"}\n");
        write(rust,"Cargo.lock","[[package]]\nname = \"nanofaas-sdk\"\nversion = \"1.2.3\"\nsource = \"git+" + git
                + "?rev=" + rev + "#" + rev + "\"\n");
        return rust;
    }

    private Path rustVariant() throws Exception {
        rustProject();
        write(catalog,"catalog.yaml","""
                schemaVersion: 1
                version: 2.0.0
                sdkRange: '[1.0.0,2.0.0)'
                entries:
                  echo: {path: functions/echo}
                  matrix: {path: functions/matrix}
                """);
        write(catalog,"functions/matrix/function.yaml","schemaVersion: 1\nname: matrix\ndescription: Matrix\n");
        component.put("name","matrix");
        Path variant = catalog.resolve("functions/matrix/rust");
        write(variant,"deploy.yaml","""
                buildFrom: echo
                env: {FUNCTION_HANDLER: one-shot-matrix}
                x-cli: {build: {context: ../../echo/rust, dockerfile: Dockerfile}}
                sdkSource: %s
                """.formatted(sdkPin));
        return variant.resolve("deploy.yaml");
    }

    @Test void sharedRustBuildHasOneContextAndUsesVariantHandlerOnBothImageBuilders() throws Exception {
        rustVariant();
        Path source = family.resolve("rust").toRealPath();
        assertThat(resolve(null).implementation().directory()).isEqualTo(source);
        assertThat(RecipeCatalog.list(catalog,"function")).filteredOn(i -> i.sdk().equals("rust"))
                .extracting(RecipeTasks.Implementation::name).containsExactly("echo","matrix");
        write(catalog,"settings.gradle","plugins { id 'io.github.nanofaas.build' }\n");
        write(catalog,"docker","""
                #!/bin/sh
                case "$1 $2" in
                  'buildx inspect') echo 'Platforms: linux/amd64' ;;
                  'image inspect') echo 'sha256:abc' ;;
                  *) echo "$*" >> calls ;;
                esac
                """);
        Path docker = catalog.resolve("docker");
        assertThat(docker.toFile().setExecutable(true)).isTrue();
        component.set("sdkSource",sdkPin.deepCopy().put("id","rust"));
        component.putObject("container").put("image","matrix");
        for (String platforms : List.of("",", platforms: [linux/amd64]")) {
            write(catalog,"recipe.yaml","schemaVersion: 3\nname: demo\nregistry: {repository: example.org, tag: v1"
                    + platforms + "}\nfunctions: [" + component + "]\n");
            org.gradle.testkit.runner.GradleRunner.create().withProjectDir(catalog.toFile()).withPluginClasspath()
                    .withArguments("assembleRecipe","-PnanofaasRole=functions","-Precipe=recipe.yaml","-PrecipeDocker=" + docker).build();
        }
        assertThat(JSON.readTree(catalog.resolve("build/recipes/demo/distribution.json").toFile())
                .at("/components/0/functionHandler").asText()).isEqualTo("one-shot-matrix");
        assertThat(Files.readAllLines(catalog.resolve("calls"))).hasSize(2).allSatisfy(command ->
                assertThat(command).contains("--build-arg FUNCTION_HANDLER=one-shot-matrix").endsWith(" " + source));
    }

    @Test void rejectsInvalidRustVariantBeforeBuilding() throws Exception {
        Path deploy = rustVariant();
        String valid = Files.readString(deploy);
        for (String invalid : List.of(valid.replace("one-shot-matrix","invalid handler"),
                valid.replace("FUNCTION_HANDLER","OTHER"), valid.replace("../../echo/rust","../.."),
                valid.replace("buildFrom: echo","buildFrom: matrix"), valid.replace("buildFrom: echo","buildFrom: ../echo"),
                valid.replace(rev,"a".repeat(40)))) {
            Files.writeString(deploy,invalid);
            assertThatThrownBy(() -> resolve(null)).as(invalid).isInstanceOf(org.gradle.api.GradleException.class);
        }
        Files.writeString(deploy,valid);
        write(family,"rust/deploy.yaml","buildFrom: matrix\n");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("buildFrom");
    }

    @Test void verifiesCargoLockAndDescriptorAgainstSelectedCrate() throws Exception {
        Path rust = rustProject();
        assertThat(resolve(null).sdkSource().path("subdir").asText()).isEqualTo("sdks/rust");
        Files.writeString(rust.resolve("Cargo.lock"),Files.readString(rust.resolve("Cargo.lock")).replace("1.2.3","1.2.4"));
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("1.2.4");
    }

    @Test void verifiesNpmPackIntegrityFromBothRepositories() throws Exception {
        byte[] contents = "prepared package".getBytes();
        String sri = "sha512-" + java.util.Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-512").digest(contents));
        write(sdk,"sdks/javascript/package.json","{\"name\":\"sdk\",\"version\":\"1.2.3\"}");
        select("javascript","javascript","npmIntegrity: " + sri + "\n");
        Path js = family.resolve("javascript");
        Files.write(js.resolve("sdk.tgz"),contents);
        write(js,"package.json","{\"dependencies\":{\"sdk\":\"file:sdk.tgz\"}}");
        write(js,"package-lock.json","""
                {"packages":{"":{"dependencies":{"sdk":"file:sdk.tgz"}},
                "node_modules/sdk":{"version":"1.2.3","resolved":"file:sdk.tgz","integrity":"%s"}}}
                """.formatted(sri));
        assertThat(resolve(null).sdkDirectory().resolve("package.json")).isRegularFile();
        write(js,"sdk.tgz","other package");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("integrity");
    }

    @Test void onlyAnEffectiveWatchdogStageCanSatisfyThePin() throws Exception {
        String digest = "sha256:" + "1".repeat(64);
        select("bash","exec","watchdogDigest: " + digest + "\n");
        Path bash = family.resolve("bash");
        write(bash,"Dockerfile","FROM watchdog@" + digest + "\nCOPY handler.sh /handler.sh\n");
        assertThat(resolve(null).sdkDirectory()).isDirectory();
        write(bash,"Dockerfile","FROM watchdog@" + digest + " AS unused\nFROM scratch\n");
        assertThatThrownBy(() -> resolve(null)).hasMessageContaining("watchdog");
    }

    @Test void incompleteActiveBomCannotSilentlyUseAnUnpinnedSdk() {
        var bom = JSON.createObjectNode();
        assertThatThrownBy(() -> resolve(bom)).hasMessageContaining("BOM");
    }

    @Test void verifiesGoModuleVersionAndRejectsNativeReplaceWithoutEditingTheLocks() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(new java.io.File("/usr/local/go/bin/go").canExecute()
                || java.util.Arrays.stream(System.getenv("PATH").split(java.io.File.pathSeparator))
                .anyMatch(dir -> Path.of(dir,"go").toFile().canExecute()), "Go toolchain required");
        String repository = "github.com/Nanofaas/nanofaas-sdks";
        String module = repository + "/sdks/go";
        write(sdk,"sdks/go/go.mod","module " + module + "\n\ngo 1.22\n");
        select("go","go","");
        run(sdk,"tag","sdks/go/v1.2.3",rev);
        run(sdk,"remote","add","origin","https://" + repository);
        var projectPin = sdkPin.deepCopy().put("git","https://" + repository);
        component.set("sdkSource",JSON.createObjectNode().put("path","../sdk").put("version","1.2.3"));
        Path go = family.resolve("go");
        write(go,"deploy.yaml","sdkSource: " + projectPin + "\n");
        String goMod = "module example.com/echo\n\ngo 1.22\n\nrequire " + module + " v1.2.3\n";
        write(go,"go.mod",goMod);
        // A private file proxy gives the real Go tool a cold, offline, immutable module.
        Path proxy = temp.resolve("proxy");
        String prefix = "github.com/!nanofaas/nanofaas-sdks/sdks/go/@v/v1.2.3";
        write(proxy, prefix + ".info", "{\"Version\":\"v1.2.3\",\"Time\":\"2026-01-01T00:00:00Z\"}");
        write(proxy, prefix + ".mod", Files.readString(sdk.resolve("sdks/go/go.mod")));
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(proxy.resolve(prefix + ".zip")))) {
            zip.putNextEntry(new java.util.zip.ZipEntry(module + "@v1.2.3/go.mod"));
            zip.write(Files.readAllBytes(sdk.resolve("sdks/go/go.mod")));
            zip.closeEntry();
        }
        var env = java.util.Map.of("GOWORK","off","GOPROXY",proxy.toUri().toString(),"GOSUMDB","off",
                "GOMODCACHE",temp.resolve("go-cache").toString());
        var download = new ProcessBuilder("go","mod","download","-json",module).directory(go.toFile());
        download.environment().putAll(env);
        var process = download.start();
        var result = JSON.readTree(process.getInputStream());
        assertThat(process.waitFor()).as("%s",result).isZero();
        String goSum = Files.readString(go.resolve("go.sum"));
        var metadata = JSON.createObjectNode().put("origin","https://" + repository).put("version","1.2.3")
                .put("revision",rev).put("subdir","sdks/go");
        NativeSdkEvidence.verifyGo(go, sdk.resolve("sdks/go"), metadata, env);
        assertThat(Files.readString(go.resolve("go.sum"))).isEqualTo(goSum);
        write(go,"go.mod", goMod + "\nreplace " + module + " => ../other\n");
        assertThatThrownBy(() -> NativeSdkEvidence.verifyGo(go, sdk.resolve("sdks/go"), metadata, env))
                .hasMessageContaining("replacement");
    }

    @Test void aPinnedFunctionCatalogAndSdkMustMatchTheActiveBom() throws Exception {
        write(catalog,".gitignore",".gradle/\n");
        run(catalog,"init","-q");
        run(catalog,"add",".");
        run(catalog,"-c","user.name=Tests","-c","user.email=t@example.org","commit","-qm","Functions");
        var functions = JSON.createObjectNode().put("git",catalog.toUri().toString()).put("rev",run(catalog,"rev-parse","HEAD"))
                .put("version","2.0.0");
        var bom = JSON.createObjectNode();
        bom.set("functions",functions);
        bom.set("sdks",sdkPin);
        component.remove("sdkSource");
        assertThat(resolve(bom).source().path("revision").asText()).isEqualTo(functions.path("rev").textValue());
        component.set("sdkSource",sdkPin.deepCopy().put("rev","a".repeat(40)));
        assertThatThrownBy(() -> resolve(bom)).hasMessageContaining("BOM").hasMessageContaining("a".repeat(40));
    }

    private void select(String language,String runtime,String extras) throws Exception {
        write(sdk,"catalog.yaml","schemaVersion: 1\nversion: 1.2.3\nentries:\n  " + language + ": {path: sdks/" + language + "}\n");
        write(sdk,"sdks/" + language + "/sdk.yaml","schemaVersion: 1\nid: " + language + "\nruntime: " + runtime
                + "\ntemplates: templates\n" + extras);
        write(sdk,"sdks/" + language + "/templates/example","template");
        run(sdk,"add",".");
        run(sdk,"-c","user.name=Tests","-c","user.email=t@example.org","commit","-qm","Add runtime");
        rev = run(sdk,"rev-parse","HEAD");
        sdkPin.put("rev",rev);
        component.put("sdk",language);
        write(family.resolve(language),"deploy.yaml","sdkSource: " + sdkPin + "\n");
        write(family.resolve(language),"Dockerfile","FROM scratch\n");
    }

    private RecipeCatalog.Resolved resolve(JsonNode bom) {
        return RecipeCatalog.resolve(catalog,component,recipe,"function",bom);
    }
    static void write(Path dir, String file, String text) throws Exception {
        Path path = dir.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path,text);
    }
    static String run(Path dir, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git","-C",dir.toString()));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as(output).isZero();
        return output.strip();
    }
}
