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
                    Path('arguments').write_text('\\n'.join(sys.argv[1:]))
                    action = sys.argv[1]
                    data = Path(props['recipe']).read_bytes()
                    spec = json.loads(data)
                    assert ('controlPlane' in spec) == (Path.cwd().name == 'java')
                    assert ('functions' in spec) == (Path.cwd().name == 'functions')
                    if 'registry' in spec:
                        Path(action + '.json').write_bytes(data)
                    if action == 'validateRecipe': sys.exit(0)
                    assert action in ('assembleRecipe','assembleRecipeCli')
                    Path('called').touch()
                    out = Path(props['recipeCliOutput' if action == 'assembleRecipeCli' else 'recipeOutput'])
                    out.mkdir(parents=True, exist_ok=True)
                    source = dict(origin='local', local=True, revision='1'*40, dirty=False)
                    report = dict(schemaVersion=2, recipe=dict(name='mixed',sha256=hashlib.sha256(data).hexdigest()),
                                  tag=props.get('recipeTag',spec.get('registry',{}).get('tag','local')),source=source,modules=[],components=[])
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
                            repo = spec.get('registry', {}).get('repository','nanofaas/mixed')
                            ref = repo + '/' + item['container']['image'] + ':' + report['tag']
                            record(key[:-1],item['name'],item['sdk'],'container',image=dict(reference=ref,status='built',id='sha256:'+'4'*64))
                            if 'sdkEntry' in item:
                                report['components'][-1]['source'] = json.loads(Path('sdk.json').read_text())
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
    void delegatedBuildsDoNotReuseAnotherBuildsGitEnvironment() throws IOException {
        run("validateRecipe").build();
        for (String builder : new String[]{"java", "functions"}) {
            assertThat(Files.readAllLines(root.resolve(builder + "/arguments")))
                    .containsOnlyOnce("--no-daemon");
        }
    }

    @Test
    void delegatesOnlyTheSelectedJavaContainerdRepository() throws IOException {
        Files.writeString(root.resolve("recipe.yaml"), MIXED.replace("modules: []",
                "modules: [containerd-deployment-provider]"));
        Path repository = Files.createDirectory(root.resolve("staged m2"));
        var runner = run("validateRecipe");
        var arguments = new java.util.ArrayList<>(runner.getArguments());
        arguments.addAll(java.util.List.of("-PcontainerdMavenLocal=true", "-Dmaven.repo.local=staged m2",
                "-Dunrelated=secret"));
        runner.withArguments(arguments).build();
        assertThat(Files.readAllLines(root.resolve("java/arguments")))
                .contains("-PcontainerdMavenLocal=true", "-Dmaven.repo.local=" + repository.toRealPath())
                .doesNotContain("-Dunrelated=secret");
        assertThat(Files.readString(root.resolve("functions/arguments")))
                .doesNotContain("containerdMavenLocal", "maven.repo.local", "unrelated");
        Files.writeString(root.resolve("recipe.yaml"), MIXED);
        runner.build();
        assertThat(Files.readString(root.resolve("java/arguments")))
                .doesNotContain("containerdMavenLocal", "maven.repo.local");
    }

    private GradleRunner release(String action, String registry, String arch) {
        return GradleRunner.create().withProjectDir(root.toFile()).withPluginClasspath().withArguments(action,
                "-Precipe=recipe.yaml", "-PnanofaasJavaDir=java", "-PnanofaasFunctionsDir=functions",
                "-PrecipeRegistry=" + registry, "-PrecipeArchitecture=" + arch, "-PrecipeTag=published",
                "-PrecipeDocker=" + root.resolve("docker"));
    }

    @Test
    void sdkServiceRequiresTheSelectedDirectoryAtThePinnedCommit() throws Exception {
        Path sdk = Files.createDirectory(root.resolve("sdk"));
        RecipeCatalogTest.write(sdk, "catalog.yaml",
                "schemaVersion: 1\nversion: 1.0.0\nentries: {bash: {path: runtimes/watchdog}}\n");
        RecipeCatalogTest.write(sdk, "runtimes/watchdog/sdk.yaml", "schemaVersion: 1\nid: bash\n");
        RecipeCatalogTest.write(sdk, "runtimes/watchdog/Dockerfile", "FROM scratch\n");
        RecipeCatalogTest.run(sdk, "init", "-q");
        RecipeCatalogTest.run(sdk, "add", ".");
        RecipeCatalogTest.run(sdk, "-c", "user.name=Tests", "-c", "user.email=t@example.org", "commit", "-qm", "SDK");
        String git = sdk.toUri().toString().replaceAll("/$", "");
        String rev = RecipeCatalogTest.run(sdk, "rev-parse", "HEAD");
        Files.writeString(root.resolve("bom.yaml"), """
                schemaVersion: 1
                version: 0.1.0
                pluginVersion: %s
                sources:
                  sdks: {git: '%s', rev: '%s', version: 1.0.0}
                profiles: {}
                images: {}
                """.formatted(System.getProperty("nanofaas.test.pluginVersion"), git, rev));
        Files.writeString(root.resolve("recipe.yaml"), """
                schemaVersion: 3
                name: mixed
                functions: []
                services: [{name: worker, sdk: dockerfile, sdkEntry: bash, container: {image: worker}}]
                """);
        var source = new ObjectMapper().createObjectNode().put("origin", git).put("revision", rev)
                .put("version", "1.0.0").put("dirty", false).put("local", true);
        Path evidence = root.resolve("functions/sdk.json");
        Files.writeString(evidence, source.put("subdir", "sdks/python").toString());
        assertThat(run("assembleRecipe").buildAndFail().getOutput()).contains("SDK service directory");
        Files.writeString(evidence, source.put("subdir", "runtimes/watchdog").toString());
        run("assembleRecipe").build();
    }

    @Test
    void releaseParametersPreserveInputAndVerifyTheLocalImages() throws IOException {
        Path recipe = root.resolve("recipe.yaml");
        Files.writeString(recipe, MIXED + "registry: {repository: original, tag: initial}\n");
        String hash = RecipeRust.sha256(recipe);
        String arch = RecipeBuildx.hostPlatform(System.getProperty("os.arch")).split("/")[1];
        Path docker = root.resolve("docker");
        Files.writeString(docker, "#!/bin/sh\necho 'linux|" + arch + "|sha256:" + "4".repeat(64) + "'\n");
        assertThat(docker.toFile().setExecutable(true)).isTrue();
        release("validateRecipe", "registry.test/team", arch).build();
        release("assembleRecipe", "registry.test/team", arch).build();
        var input = root.resolve("functions/validateRecipe.json");
        assertThat(Files.readString(input)).isEqualTo(Files.readString(root.resolve("functions/assembleRecipe.json")));
        assertThat(new ObjectMapper().readTree(input.toFile()).at("/registry/repository").asText()).isEqualTo("registry.test/team");
        Path qualified = root.resolve("build/recipes-by-architecture/" + arch + "/mixed/distribution.json");
        run("assembleRecipe").build();
        var report = new ObjectMapper().readTree(qualified.toFile());
        assertThat(report.at("/recipe/sha256").asText()).isEqualTo(hash);
        assertThat(RecipeRust.sha256(recipe)).isEqualTo(hash);
        assertThat(report.path("architecture").asText()).isEqualTo(arch);
        assertThat(report.at("/components/2/image/reference").asText()).isEqualTo("registry.test/team/python:published");
        release("assembleRecipe", "registry.test/team", arch).build();
        assertThat(root.resolve("build/recipes/mixed/distribution.json")).isRegularFile();
        Files.writeString(docker, "#!/bin/sh\necho 'linux|" + arch + "|sha256:" + "5".repeat(64) + "'\n");
        assertThat(release("assembleRecipe", "registry.test/team", arch).buildAndFail().getOutput())
                .contains("image identity");
    }

    @Test
    void unchangedPlatformRecipeKeepsItsReportShape() throws IOException {
        Files.writeString(root.resolve("recipe.yaml"), MIXED + "registry: {repository: original, tag: local}\n");
        run("assembleRecipe").build();
        var report = new ObjectMapper().readTree(root.resolve("build/recipes/mixed/distribution.json").toFile());
        assertThat(report.has("registry")).isFalse();
        assertThat(report.has("architecture")).isFalse();
        assertThat(report.at("/components/2/image/reference").asText()).isEqualTo("original/python:local");
    }

    @Test
    void rejectsInvalidOverridesBeforeDelegation() throws IOException {
        Files.writeString(root.resolve("recipe.yaml"), MIXED
                + "registry: {repository: original, tag: initial, platforms: [linux/arm64]}\n");
        assertThat(release("validateRecipe", "example.org", "amd64").buildAndFail().getOutput())
                .contains("registry.platforms");
        assertThat(release("validateRecipe", "https://example.org", "arm64").buildAndFail().getOutput())
                .contains("recipeRegistry");
        assertThat(release("validateRecipe", "example.org", "../amd64").buildAndFail().getOutput())
                .contains("recipeArchitecture");
        assertThat(root.resolve("functions/validateRecipe.json")).doesNotExist();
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
    void missingControlPlaneDockerfilePreservesAggregateOutput() throws IOException {
        run("assembleRecipe").build();
        Path keep = Files.writeString(root.resolve("build/recipes/mixed/keep"), "original");
        Files.writeString(root.resolve("recipe.yaml"), MIXED.replace("modules: []", "modules: [], container: {image: cp}"));
        assertThat(run("assembleRecipe").buildAndFail().getOutput()).contains("java/packaging/Dockerfile.jvm");
        assertThat(keep).hasContent("original");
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

    private String pinnedBuilder(String role) throws Exception {
        Path repo = root.resolve(role);
        Files.writeString(repo.resolve("gradle.properties"), "nanofaasCoreVersion=1.0.0\n");
        Files.writeString(repo.resolve("gradlew"), """
                #!/usr/bin/env python3
                import hashlib, json, subprocess, sys
                from pathlib import Path
                args = dict(a[2:].split('=', 1) for a in sys.argv if a.startswith('-P'))
                root = Path.cwd()
                role = args['nanofaasRole']
                if role == 'functions':
                    assert 'nanofaasPluginDir' not in args
                    assert args.get('nanofaasPluginVersion') == '%s', args
                with (root.parents[3]/'calls').open('a') as log:
                    print(role, sys.argv[1], file=log)
                if sys.argv[1] == 'validateRecipe': sys.exit(0)
                data = Path(args['recipe']).read_bytes()
                recipe = json.loads(data)
                out = Path(args['recipeOutput'])
                out.mkdir(exist_ok=True)
                def git(*args):
                    return subprocess.check_output(['git', *args], text=True).strip()
                source = dict(origin=git('config','remote.origin.url'), revision=git('rev-parse','HEAD'),
                              version='1.0.0', local=False, dirty=False)
                image = dict(reference='example/'+role+':test', status='built', platforms=recipe['registry']['platforms'])
                if sys.argv[1] == 'publishRecipe':
                    image.update(status='published', digest='sha256:'+'1'*64,
                                 manifests={p:'sha256:'+str(i+2)*64 for i,p in enumerate(image['platforms'])})
                component = dict(kind='service', name='worker', sdk='dockerfile', mode='container',
                                 source=source, image=image, artifact=None, files=[])
                if role == 'java':
                    jar = out/'control-plane/app.jar'
                    jar.parent.mkdir(exist_ok=True)
                    jar.write_bytes(b'jar')
                    component.update(kind='control-plane', name='control-plane',sdk='java',mode='jvm',
                                     artifact='control-plane/',files=[dict(path='control-plane/app.jar',
                                     sha256=hashlib.sha256(jar.read_bytes()).hexdigest())])
                report = dict(schemaVersion=2,recipe=dict(name='mixed',sha256=hashlib.sha256(data).hexdigest()),
                              tag='test',source=source,modules=[],components=[component])
                (out/'distribution.json').write_text(json.dumps(report))
                """.formatted(System.getProperty("nanofaas.test.pluginVersion")));
        String url = "https://example.invalid/" + role;
        git(repo, "init", "-q");
        git(repo, "remote", "add", "origin", url);
        git(repo, "add", ".");
        git(repo, "commit", "-qm", "Pinned builder");
        String rev = git(repo, "rev-parse", "HEAD");
        String key = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest((url + "\n" + rev).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Files.move(repo, Files.createDirectories(root.resolve(".gradle/module-sources/git")).resolve(key));
        return "  " + role + ": {git: '" + url + "', rev: '" + rev + "', version: 1.0.0}\n";
    }

    @Test
    void coordinatesCacheOnlyBuildersWithoutLocalDocker() throws Exception {
        RecipeCatalogTest.write(root.resolve("java"), "packaging/Dockerfile.jvm", "FROM scratch\n");
        Files.writeString(root.resolve("bom.yaml"), "schemaVersion: 1\nversion: 0.1.0\npluginVersion: "
                + System.getProperty("nanofaas.test.pluginVersion") + "\nprofiles: {}\nimages: {}\nsources:\n"
                + pinnedBuilder("java") + pinnedBuilder("functions"));
        Files.writeString(root.resolve("recipe.yaml"), """
                schemaVersion: 3
                name: mixed
                registry: {repository: example, tag: test, platforms: [linux/amd64, linux/arm64]}
                controlPlane: {modules: [], build: {mode: jvm}, container: {image: java}}
                services: [{name: worker, sdk: dockerfile, container: {image: functions}}]
                """);
        Files.writeString(root.resolve(".gitignore"), ".gradle/\nbuild/\ncalls\n");
        git(root, "init", "-q");
        git(root, "add", ".");
        git(root, "commit", "-qm", "Platform");
        var runner = GradleRunner.create().withProjectDir(root.toFile()).withPluginClasspath();
        for (String action : new String[]{"validateRecipe", "assembleRecipe", "publishRecipe"}) {
            runner.withArguments(action, "-Precipe=recipe.yaml", "-PrecipeDocker=/missing/docker").build();
        }
        assertThat(Files.readAllLines(root.resolve("calls"))).containsExactly(
                "java validateRecipe", "functions validateRecipe", "java assembleRecipe", "functions assembleRecipe",
                "java assembleRecipe", "functions assembleRecipe", "java publishRecipe", "functions publishRecipe");
        var report = new ObjectMapper().readTree(root.resolve("build/recipes/mixed/distribution.json").toFile());
        assertThat(report.path("publication").asText()).isEqualTo("complete");
        assertThat(report.at("/recipe/sha256").asText()).isEqualTo(RecipeRust.sha256(root.resolve("recipe.yaml")));
        Files.writeString(root.resolve("unexpected"), "dirty");
        assertThat(runner.buildAndFail().getOutput()).contains("clean platform checkout");
        assertThat(Files.readAllLines(root.resolve("calls"))).endsWith("java assembleRecipe", "functions assembleRecipe");
    }
}
