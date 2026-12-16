package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class RecipePlatformTest {
    @TempDir Path root;

    private static final String MIXED = """
            schemaVersion: 3
            name: mixed
            controlPlane: {modules: [], build: {mode: jvm}}
            cli: {build: {mode: jvm}}
            functions:
              - {name: echo, sdk: python, container: {image: python}}
              - {name: echo, sdk: rust, container: {image: rust}}
            services: [{name: worker, sdk: dockerfile, container: {image: worker}}]
            """;

    @BeforeEach
    void prepare() throws IOException {
        Files.writeString(root.resolve("settings.gradle"), "plugins { id 'io.github.nanofaas.build' }\n");
        Files.writeString(root.resolve("gradle.properties"), "nanofaasRole=platform\n");
        Files.writeString(root.resolve("recipe.yaml"), MIXED);
        for (String builder : new String[]{"java", "functions"}) {
            Path wrapper = Files.createDirectory(root.resolve(builder)).resolve("gradlew");
            Files.writeString(wrapper, """
                    #!/usr/bin/env python3
                    import hashlib, json, pathlib, sys
                    from pathlib import Path
                    props = dict(s[2:].split('=',1) for s in sys.argv[1:] if s.startswith('-P'))
                    action = sys.argv[1]
                    data = Path(props['recipe']).read_bytes()
                    spec = json.loads(data)
                    assert ('controlPlane' in spec) == (Path.cwd().name == 'java')
                    assert ('functions' in spec) == (Path.cwd().name == 'functions')
                    if action == 'validateRecipe': sys.exit(0)
                    assert action in ('assembleRecipe','assembleRecipeCli')
                    Path('called').touch()
                    out = Path(props['recipeCliOutput' if action == 'assembleRecipeCli' else 'recipeOutput'])
                    out.mkdir(parents=True, exist_ok=True)
                    source = dict(origin='local', local=True, revision='1'*40, dirty=False)
                    report = dict(schemaVersion=2, recipe=dict(name='mixed',sha256=hashlib.sha256(data).hexdigest()),
                                  tag='local',source=source,modules=[],components=[])
                    for module in spec.get('controlPlane', {}).get('modules', []):
                        origin = str((Path(props['recipe']).parent/module['path']).resolve())
                        report['modules'].append(module['id']+'@'+origin)
                        report.setdefault('moduleSources', []).append(dict(id=module['id'],origin='other' if Path('wrong').exists() else origin,
                                                                          version=module['version'], revision='a'*64))
                    def record(kind,name,sdk,mode,artifact=None,image=None):
                        files = []
                        if artifact:
                            path = artifact + 'app.jar' if artifact.endswith('/') else artifact
                            file = out/path
                            file.parent.mkdir(parents=True,exist_ok=True)
                            file.write_bytes(b'jar')
                            files.append(dict(path=path,sha256=hashlib.sha256(b'jar').hexdigest()))
                            if Path('tamper').exists(): file.write_bytes(b'wrong')
                        item = dict(kind=kind,name=name,sdk=sdk,mode=mode,artifact=artifact,image=image,files=files,source=source)
                        if kind == 'function': item['sdkSource'] = dict(source,version='1.0.0')
                        report['components'].append(item)
                    if 'controlPlane' in spec:
                        if action != 'assembleRecipeCli': record('control-plane','control-plane','java','jvm','control-plane/')
                        record('cli','nanofaas-cli','java','jvm','cli/server.zip')
                    for key in ('functions','services'):
                        for item in spec.get(key,[]):
                            ref = 'nanofaas/mixed/' + item['container']['image'] + ':local'
                            record(key[:-1],item['name'],item['sdk'],'container',image=dict(reference=ref,status='built',id='sha256:'+'4'*64))
                    if Path('extra-module').exists(): report['modules'].append('unexpected')
                    if Path('omit').exists(): report['components'].pop()
                    (out/'distribution.json').write_text(json.dumps(report))
                    """);
            assertThat(wrapper.toFile().setExecutable(true)).isTrue();
        }
    }

    private GradleRunner run(String action) {
        return GradleRunner.create().withProjectDir(root.toFile()).withPluginClasspath().withArguments(action,
                "-Precipe=recipe.yaml", "-PnanofaasJavaDir=java", "-PnanofaasFunctionsDir=functions");
    }

    @Test
    void aggregatesOnlyVerifiedSelectionsAndPreservesOriginalRecipeDigest() throws IOException {
        run("validateRecipe").build();
        assertThat(root.resolve("functions/called")).doesNotExist();
        run("assembleRecipe").build();
        Path output = root.resolve("build/recipes/mixed");
        var report = new ObjectMapper().readTree(output.resolve("distribution.json").toFile());
        assertThat(report.at("/recipe/sha256").asText()).isEqualTo(RecipeRust.sha256(root.resolve("recipe.yaml")));
        assertThat(report.path("components").findValuesAsText("kind"))
                .containsExactly("control-plane","cli","function","function","service");
        assertThat(output.resolve("cli/server.zip")).hasContent("jar");
        assertThat(report.at("/components/2/files").isEmpty()).isTrue();
        assertThat(report.at("/components/2/source/local").asBoolean()).isTrue();
        Files.createFile(root.resolve("functions/omit"));
        run("assembleRecipe").buildAndFail();
        assertThat(output.resolve("distribution.json")).doesNotExist();
    }

    @Test
    void cliDoesNotOpenFunctionsCheckout() throws IOException {
        Files.move(root.resolve("functions"), root.resolve("missing"));
        run("assembleRecipeCli").build();
        assertThat(root.resolve("build/recipe-cli/mixed/cli/server.zip")).hasContent("jar");
        assertThat(root.resolve("build/recipe-cli/mixed/control-plane")).doesNotExist();
    }

    @Test
    void rejectsTamperedBytesAndLocalPublication() throws IOException {
        Files.createFile(root.resolve("java/tamper"));
        run("assembleRecipe").buildAndFail();
        assertThat(root.resolve("build/recipes/mixed/distribution.json")).doesNotExist();
        assertThat(run("publishRecipe").buildAndFail().getOutput()).contains("local");
        assertThat(root.resolve("functions/called")).doesNotExist();
    }

    @Test
    void detectsImageCollisionBeforeClaimingOutput() throws IOException {
        Files.writeString(root.resolve("recipe.yaml"), MIXED.replace("image: worker", "image: rust"));
        Path output = Files.createDirectories(root.resolve("build/recipes/mixed"));
        Files.writeString(output.resolve(RecipeOutput.MARKER), RecipeOutput.MARKER_CONTENT);
        Files.writeString(output.resolve("keep"), "original");
        assertThat(run("assembleRecipe").buildAndFail().getOutput()).contains("rust");
        assertThat(output.resolve("keep")).hasContent("original");
    }
    @Test
    void acceptsQualifiedModuleOnlyWithMatchingEvidence() throws IOException {
        Files.createDirectory(root.resolve("custom"));
        Files.writeString(root.resolve("recipe.yaml"), MIXED.replace("modules: []",
                "modules: [{id: custom, path: custom, version: 1.0.0}]"));
        run("assembleRecipeCli").build();
        var report = new ObjectMapper().readTree(root.resolve("build/recipe-cli/mixed/distribution.json").toFile());
        assertThat(report.at("/modules/0").asText()).isEqualTo("custom@" + root.resolve("custom").toRealPath());
        Files.createFile(root.resolve("java/wrong"));
        assertThat(run("assembleRecipeCli").buildAndFail().getOutput()).contains("mismatched");
    }

    @Test
    void rejectsUnrequestedModulesAndDiscardsStagingFiles() throws IOException {
        Files.createFile(root.resolve("java/extra-module"));
        assertThat(run("assembleRecipeCli").buildAndFail().getOutput()).contains("module selection");
        assertThat(root.resolve("build/tmp/assembleRecipeCli")).isEmptyDirectory();
    }

    @Test
    void overlappingOutputsNeverClearAnExistingBuild() throws IOException {
        Path out = Files.createDirectory(root.resolve("out"));
        Files.writeString(out.resolve(RecipeOutput.MARKER), RecipeOutput.MARKER_CONTENT);
        Files.writeString(out.resolve("keep"), "original");
        Files.createSymbolicLink(root.resolve("alias"), out);
        for (String cli : new String[]{"out", "alias/nested"}) {
            var result = GradleRunner.create().withProjectDir(root.toFile()).withPluginClasspath().withArguments(
                    "assembleRecipe", "assembleRecipeCli", "-Precipe=recipe.yaml", "-PnanofaasJavaDir=java",
                    "-PnanofaasFunctionsDir=functions", "-PrecipeOutput=out", "-PrecipeCliOutput=" + cli).buildAndFail();
            assertThat(result.getOutput()).contains("overlap");
            assertThat(out.resolve("keep")).hasContent("original");
            assertThat(root.resolve("java/called")).doesNotExist();
        }
    }

    private String git(Path dir, String... args) throws Exception {
        var cmd = new java.util.ArrayList<>(java.util.List.of("git", "-c", "user.name=Test", "-c", "user.email=test@example.com"));
        cmd.addAll(java.util.List.of(args));
        var process = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        return output.trim();
    }

    private GradleRunner pinned(String role, String version) throws Exception {
        return pinned(role, version, "");
    }

    private GradleRunner pinned(String role, String version, String extra) throws Exception {
        Path repo = Files.createDirectories(root.resolve(role));
        Files.writeString(repo.resolve("Cargo.toml"), "[workspace.package]\nversion = \"1.0.0\"\n");
        Files.writeString(repo.resolve("gradle.properties"), "nanofaasCoreVersion=1.0.0\n");
        Path wrapper = repo.resolve("gradlew");
        Files.writeString(wrapper, "#!/bin/sh\nset -eu\nout=${CARGO_TARGET_DIR:-target}\nmkdir -p \"$out\"\ntouch \"$out/xtask\"\n"
                + "python3 -c 'import selected_host_paths'\n" + extra);
        Files.writeString(repo.resolve("selected_host_paths.py"), "# imported by xtask\n");
        assertThat(wrapper.toFile().setExecutable(true)).isTrue();
        git(repo, "init", "-q");
        git(repo, "add", ".");
        git(repo, "commit", "-qm", "Fixture");
        Files.writeString(root.resolve("bom.yaml"), "schemaVersion: 1\nversion: 0.1.0\npluginVersion: "
                + System.getProperty("nanofaas.test.pluginVersion") + "\nprofiles: {}\nimages: {}\nsources:\n  " + role + ": {git: '"
                + repo.toRealPath().toUri() + "', rev: '" + git(repo, "rev-parse", "HEAD") + "', version: '" + version + "'}\n");
        Files.writeString(root.resolve("recipe.yaml"), "schemaVersion: 3\nname: mixed\ncontrolPlane: {modules: [], build: {mode: "
                + ("rust".equals(role) ? "rust" : "jvm") + "}}\n");
        return GradleRunner.create().withProjectDir(root.toFile()).withPluginClasspath()
                .withArguments("validateRecipe", "-Precipe=recipe.yaml");
    }

    @Test
    void pinnedCheckoutChangesAreRejected() throws Exception {
        var runner = pinned("java", "1.0.0", "echo changed >> gradle.properties\n");
        assertThat(runner.buildAndFail().getOutput()).contains("Modified java checkout");
    }

    @Test
    void pinnedRustRemainsReusableAfterCargo() throws Exception {
        var runner = pinned("rust", "1.0.0");
        runner.build();
        runner.build();
    }

    @Test
    void pinnedRustMustMatchWorkspaceVersion() throws Exception {
        assertThat(pinned("rust", "2.0.0").buildAndFail().getOutput()).contains("version", "2.0.0", "1.0.0");
    }

    @Test
    void pinnedJavaMustMatchCoreVersion() throws Exception {
        assertThat(pinned("java", "2.0.0").buildAndFail().getOutput()).contains("version", "2.0.0", "1.0.0");
    }
}
