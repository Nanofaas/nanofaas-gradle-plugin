package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecipeJavaContainerTest {
    @TempDir Path temp;
    private Path project;
    private Path sdk;
    private RecipeCatalog.Resolved entry;
    private String revision;

    @BeforeEach
    void init() throws IOException {
        project = Files.createDirectory(temp.resolve("function"));
        Files.writeString(project.resolve("build.gradle"), "// build");
        Files.writeString(project.resolve("settings.gradle"), "// settings");
        Files.writeString(project.resolve("gradlew"), "#!/bin/sh\nexit 97\n");
        Files.writeString(Files.createDirectories(project.resolve("src")).resolve("input"), "code");
        Files.writeString(Files.createDirectories(project.resolve("build")).resolve("application"), "stale");
        Files.writeString(project.resolve(".env"), "private");
        sdk = Files.createDirectory(temp.resolve("sdk source"));
        RecipeCatalog.git(sdk, "init", "-q");
        Path library = Files.createDirectories(sdk.resolve("sdks/java"));
        Files.writeString(library.resolve("build.gradle"), "// SDK");
        RecipeCatalog.git(sdk, "add", ".");
        commit();
        revision = RecipeCatalog.git(sdk, "rev-parse", "HEAD");
        var metadata = new ObjectMapper().createObjectNode().put("revision", revision)
                .put("origin", "https://example.org/sdk").put("version", "1.2.3").put("dirty", false);
        var implementation = new RecipeTasks.Implementation("echo", "java", project, null, List.of("native"));
        entry = new RecipeCatalog.Resolved(implementation, library, sdk, null, metadata, null);
    }

    private void commit() {
        RecipeCatalog.git(sdk, "-c", "user.name=Test", "-c", "user.email=test@example.org",
                "commit", "-qam", "SDK fixture");
    }

    private RecipeTasks.Target target() {
        var options = new RecipeBuildProperties.NativeOptions("3", "G1", List.of("jfr"), "container", "oracle", "64m");
        return new RecipeTasks.Target("services[0]", "service", "echo", "java", "native", null, null, null,
                "services/java/echo/", "demo:local", null, null, options);
    }

    @Test
    void isolatesBuildInputsAndReconstructsThePinnedCheckout() throws IOException {
        RecipeCatalog.git(sdk, "config", "example.secret", "local-only");
        Path context = RecipeJavaContainer.prepare(target(), entry, temp);
        assertThat(context.resolve("component/src/input")).hasContent("code");
        assertThat(context.resolve("component/build")).doesNotExist();
        assertThat(context.resolve("component/.env")).doesNotExist();
        assertThat(context.resolve("config")).doesNotExist();
        assertThat(context.resolve("Dockerfile")).content()
                .contains("-PnativeOptimization=3", "-PnativeGc=G1", "-PnativeMonitoring=jfr", "-PnativeMaxHeap=64m",
                        "nanofaasVerifySdkSelection", ":nanofaasExportNative", "AS native-executable", "AS recipe-native")
                .doesNotContain("@GRADLE_COMMAND@", temp.toString());
        assertThat(context.resolve("verify.gradle")).content().contains("SDK project directory mismatch");
        assertThat(RecipeJavaContainer.arguments(target(), entry, context, RecipeBuildx.NATIVE_TARGET))
                .containsSubsequence("--target", "recipe-native")
                .contains("GRAALVM_DISTRIBUTION=oracle", "SDK_REVISION=" + revision,
                        "SDK_PROJECT=sdks/java", "SDK_ID=java", "SDK_VERSION=1.2.3")
                .endsWith(context.toString());
        Path restored = Files.createDirectory(temp.resolve("restored"));
        RecipeCatalog.git(restored, "init", "-q");
        Files.move(restored.resolve(".git/objects"), temp.resolve("emptyObjects"));
        Files.move(context.resolve("objects"), restored.resolve(".git/objects"));
        Files.move(context.resolve("shallow"), restored.resolve(".git/shallow"));
        RecipeCatalog.git(restored, "checkout", "--detach", revision);
        assertThat(RecipeCatalog.git(restored, "rev-parse", "HEAD")).isEqualTo(revision);
        assertThat(restored.resolve("sdks/java/build.gradle")).hasContent("// SDK");
        assertThat(restored.resolve(".git/config")).content().doesNotContain("local-only");
    }

    @Test
    void keepsTheCatalogRootRelativeToTheGitCheckout() {
        var nested = new RecipeCatalog.Resolved(entry.implementation(), entry.sdkDirectory(),
                sdk.resolve("sdks"), null, entry.sdkSource(), null);
        Path context = RecipeJavaContainer.prepare(target(), nested, temp);
        assertThat(RecipeJavaContainer.arguments(target(), nested, context, RecipeBuildx.NATIVE_TARGET))
                .contains("SDK_ROOT=/sdk/sdks", "SDK_PROJECT=java");
    }

    @Test
    void refusesDirtyAndChangedSdkAfterResolution() throws IOException {
        Files.writeString(sdk.resolve("sdks/java/build.gradle"), "changed");
        assertThatThrownBy(() -> RecipeJavaContainer.prepare(target(), entry, temp))
                .hasMessageContaining("SDK checkout changed");
        commit();
        assertThatThrownBy(() -> RecipeJavaContainer.prepare(target(), entry, temp))
                .hasMessageContaining("SDK checkout changed");
    }

    @Test
    void refusesSymlinksAndStaleExecutables() throws IOException {
        Files.createSymbolicLink(project.resolve("src/linked"), project.resolve(".env"));
        assertThatThrownBy(() -> RecipeJavaContainer.prepare(target(), entry, temp)).hasMessageContaining("linked");
        var exec = ProjectBuilder.builder().build().getObjects().newInstance(RecipeArtifacts.Services.class).getExec();
        assertThatThrownBy(() -> RecipeJavaContainer.export(exec, "false", target(), entry, temp, project.resolve("build")))
                .hasMessageContaining("overwrite");
        assertThatThrownBy(() -> RecipeJavaContainer.export(exec, "true", target(), entry, temp, temp.resolve("none")))
                .hasMessageContaining("Missing native container executable");
    }
}
