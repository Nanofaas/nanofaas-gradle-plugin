package it.unimib.datai.nanofaas.gradle;

import org.gradle.testfixtures.ProjectBuilder;
import org.gradle.process.ExecOperations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecipeJavaBuilderTest {
    @TempDir Path temp;
    private Path project;
    private Path sdk;
    private Path output;
    private Path scratch;
    private ExecOperations exec;

    @BeforeEach
    void standaloneComposite() throws IOException {
        project = Files.createDirectory(temp.resolve("function"));
        sdk = Files.createDirectory(temp.resolve("sdk"));
        output = temp.resolve("output");
        scratch = temp.resolve("scratch");
        exec = ProjectBuilder.builder().build().getObjects().newInstance(RecipeArtifacts.Services.class).getExec();
        Files.copy(Path.of("gradlew"), project.resolve("gradlew"));
        project.resolve("gradlew").toFile().setExecutable(true);
        Path wrapper = Files.createDirectories(project.resolve("gradle/wrapper"));
        for (String file : List.of("gradle-wrapper.jar", "gradle-wrapper.properties")) {
            Files.copy(Path.of("gradle/wrapper", file), wrapper.resolve(file));
        }
        Files.writeString(sdk.resolve("settings.gradle"), "rootProject.name='sdk-catalog'; include 'sdk-java', 'sdk-java-lite'");
        Files.createDirectory(sdk.resolve("sdk-java"));
        Files.createDirectory(sdk.resolve("sdk-java-lite"));
        Files.writeString(sdk.resolve("build.gradle"), "subprojects { apply plugin: 'java-library'; group='io.github.nanofaas'; version='1.0.0' }");
        Files.writeString(project.resolve("settings.gradle"), """
                rootProject.name = 'function'
                includeBuild(providers.environmentVariable('NANOFAAS_SDK').get())
                """);
        Files.writeString(project.resolve("build.gradle"), """
                plugins { id 'application' }
                dependencies { implementation "io.github.nanofaas:sdk-${file('selector').text}:1.0.0" }
                application { mainClass = 'demo.Main' }
                tasks.register('bootJar', Jar) {
                    archiveFileName = 'custom-name.jar'
                    from('payload.txt')
                    doLast { file('compiled').text = 'bootJar' }
                }
                tasks.register('nativeCompile') {
                    ext.outputFile = layout.buildDirectory.file('native/custom-bin')
                    outputs.file(outputFile)
                    doLast {
                        def f = outputFile.get().asFile
                        f.parentFile.mkdirs()
                        f.text = [nativeOptimization, nativeGc, nativeMonitoring, nativeMaxHeap].join(' ')
                        f.setExecutable(true)
                        new File(f.parentFile, 'libnative.so').text = 'shared'
                    }
                }
                """);
        Files.writeString(project.resolve("selector"), "java");
        Files.writeString(project.resolve("payload.txt"), "payload");
        Files.writeString(project.resolve("gradle.lockfile"), "# existing lock\n");
    }

    private void stage(RecipeTasks.Target target) {
        RecipeJavaBuilder.stage(exec, target, project, sdk, sdk.resolve("sdk-" + target.sdk()),
                "1.0.0", output, scratch);
    }

    private RecipeTasks.Target target(String sdk, String mode) {
        var nativeOptions = mode.equals("native")
                ? new RecipeBuildProperties.NativeOptions("2", "G1", List.of("jfr"), "host", null, "64m") : null;
        return new RecipeTasks.Target("functions[0]", "function", "demo", sdk, mode, null, null, null,
                "functions/" + sdk + "/demo/", null, List.of("-Xmx32m"), null, nativeOptions);
    }

    private RecipeTasks.Target container(String sdk) {
        var options = new RecipeBuildProperties.NativeOptions("3", "G1", List.of("jfr"), "container", "oracle", "64m");
        return new RecipeTasks.Target("functions[0]", "function", "demo", sdk, "native", null, null, null,
                "functions/" + sdk + "/demo/", null, null, null, options);
    }

    @Test
    void acceptsNativeContainersWithoutInvokingTheHostProducer() {
        for (String id : List.of("java", "java-lite")) {
            RecipeJavaBuilder.validate(container(id), project);
        }
        assertThat(project.resolve("build/native")).doesNotExist();
    }

    @Test
    void stagesTheDeclaredJarAndLeavesTheLockfileIntact() throws IOException {
        var target = target("java", "jvm");
        RecipeJavaBuilder.validate(target, project);
        assertThat(project.resolve("compiled")).doesNotExist();
        stage(target);
        assertThat(output.resolve("app.jar")).hasSameBinaryContentAs(project.resolve("build/libs/custom-name.jar"));
        assertThat(output.resolve("jvm.options")).hasContent("\"-Xmx32m\"");
        assertThat(project.resolve("gradle.lockfile")).hasContent("# existing lock");
    }

    @Test
    void stagesTheLiteClasspathAndItsModeledMainClass() throws IOException {
        Files.writeString(project.resolve("selector"), "java-lite");
        stage(target("java-lite", "jvm"));
        assertThat(output.resolve("lib/function.jar")).isRegularFile();
        assertThat(output.resolve("launch.args")).hasContent("\"-cp\"\n\"lib/*\"\n\"demo.Main\"");
    }

    @Test
    void stagesTheNativeBinaryWithRecipeFlagsAndItsLibraries() {
        stage(target("java", "native"));
        assertThat(output.resolve("application")).isExecutable().hasContent("2 G1 jfr 64m");
        assertThat(output.resolve("libnative.so")).hasContent("shared");
    }

    @Test
    void refusesAnOccupiedDestinationBeforeTheProducerRuns() throws IOException {
        Files.createDirectory(output);
        Files.writeString(output.resolve("foreign"), "keep");
        assertThatThrownBy(() -> stage(target("java", "jvm"))).hasMessageContaining("empty");
        assertThat(output.resolve("foreign")).hasContent("keep");
        assertThat(project.resolve("compiled")).doesNotExist();
    }

    @Test
    void rejectsUnsupportedModesBeforeRunningGradle() {
        assertThatThrownBy(() -> RecipeJavaBuilder.validate(target("python", "jvm"), project))
                .hasMessageContaining("unsupported");
        assertThatThrownBy(() -> RecipeJavaBuilder.validate(target("java-lite", "container"), project))
                .hasMessageContaining("unsupported");
    }

    @Test
    void includingButNotConsumingTheExpectedSdkFailsBeforeTheBuild() throws IOException {
        Path other = Files.createDirectory(temp.resolve("other"));
        Files.writeString(other.resolve("settings.gradle"), "rootProject.name='other'");
        Files.writeString(other.resolve("build.gradle"), "plugins { id 'java-library' }; group='wrong'; version='1.0'");
        Files.writeString(project.resolve("settings.gradle"), """
                rootProject.name = 'function'
                includeBuild(providers.environmentVariable('NANOFAAS_SDK').get())
                includeBuild('../other')
                """);
        Path build = project.resolve("build.gradle");
        Files.writeString(build, Files.readString(build).replace("io.github.nanofaas:sdk-${file('selector').text}:1.0.0", "wrong:other:1.0"));
        assertThatThrownBy(() -> stage(target("java", "jvm")))
                .hasMessageContaining("SDK");
        assertThat(project.resolve("compiled")).doesNotExist();
        assertThat(output.resolve("app.jar")).doesNotExist();
    }
}
