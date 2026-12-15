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
                    out = Path(props['recipeOutput'])
                    out.mkdir(parents=True, exist_ok=True)
                    source = dict(origin='local', local=True, revision='1'*40, dirty=False)
                    report = dict(schemaVersion=2, recipe=dict(name='mixed',sha256=hashlib.sha256(data).hexdigest()),
                                  tag='local',source=source,modules=[],components=[])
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
}
