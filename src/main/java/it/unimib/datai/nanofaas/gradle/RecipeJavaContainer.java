package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.gradle.api.GradleException;
import org.gradle.process.ExecOperations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Isolate a standalone component and its verified SDK for the target Linux architecture. */
final class RecipeJavaContainer {
    private RecipeJavaContainer() { }

    static void validateSdk(RecipeCatalog.Resolved entry) {
        var sdk = entry.sdkSource();
        if (sdk == null || !sdk.path("revision").asText().matches("[0-9a-f]{40}")
                || sdk.path("dirty").asBoolean(true) || !sdk.hasNonNull("origin")) {
            throw new GradleException("A native container requires a clean Git SDK at the selected revision");
        }
        Path root = entry.sdkBuildRoot();
        if (!RecipeCatalog.git(root, "rev-parse", "HEAD").equals(sdk.get("revision").asText())
                || !RecipeCatalog.git(root, "status", "--porcelain").isEmpty()) {
            throw new GradleException("SDK checkout changed before container build");
        }
    }

    static Path prepare(RecipeTasks.Target target, RecipeCatalog.Resolved entry, Path scratch) {
        validateSdk(entry);
        Path project = entry.implementation().directory();
        Path sdk = entry.sdkBuildRoot();
        String version = entry.sdkSource().get("version").asText();
        String revision = entry.sdkSource().get("revision").asText();
        try (var verification = NativeSdkEvidence.gradleVerification(sdk, entry.sdkDirectory(), target.sdk(), version)) {
            Path work = Files.createTempDirectory(Files.createDirectories(scratch), "native-").toAbsolutePath();
            Path context = Files.createDirectory(work.resolve("context"));
            Path component = Files.createDirectory(context.resolve("component"));
            for (String name : List.of("gradlew", "gradle", "gradle.properties", "gradle.lockfile", "deploy.yaml",
                    "settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts", "src", "buildSrc")) {
                Path input = project.resolve(name);
                if (Files.exists(input, LinkOption.NOFOLLOW_LINKS)) copyInput(input, component.resolve(name));
            }

            // Fetch only the selected commit. Never send the operator's Git config, hooks or credentials.
            Path checkout = Path.of(RecipeCatalog.git(sdk, "rev-parse", "--show-toplevel"));
            Path database = Files.createDirectory(work.resolve("database"));
            RecipeCatalog.git(database, "init", "--bare", "--quiet");
            RecipeCatalog.git(database, "fetch", "--quiet", "--no-tags", "--depth=1", "--no-recurse-submodules",
                    checkout.toUri().toString(), revision);
            Files.move(database.resolve("objects"), context.resolve("objects"));
            Files.move(database.resolve("shallow"), context.resolve("shallow"));
            Files.copy(verification.init(), context.resolve("verify.gradle"));
            for (String file : List.of("install-graalvm.sh", "stage-native.gradle", "Dockerfile")) {
                try (var stream = RecipeJavaContainer.class.getResourceAsStream("/recipes/native/" + file)) {
                    Files.copy(Objects.requireNonNull(stream), context.resolve(file));
                }
            }
            List<String> command = new ArrayList<>(List.of("./gradlew", "--no-daemon", "--no-configuration-cache",
                    "--console=plain", "--init-script", "/verify.gradle", "--init-script", "/stage-native.gradle",
                    "-PnanofaasRecipeBuildMode=native"));
            command.addAll(RecipeJavaBuilder.nativeArguments(target));
            command.add(NativeSdkEvidence.VERIFY_TASK);
            command.add(":nanofaasExportNative");
            Path dockerfile = context.resolve("Dockerfile");
            Files.writeString(dockerfile, Files.readString(dockerfile).replace("@GRADLE_COMMAND@",
                    new ObjectMapper().writeValueAsString(command)));
            return context;
        } catch (IOException e) {
            throw new GradleException(target.field() + ": cannot prepare native build context", e);
        }
    }

    private static void copyInput(Path source, Path destination) throws IOException {
        if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            Files.copy(source, destination);
        } else if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(destination);
            try (var children = Files.newDirectoryStream(source)) {
                for (Path child : children) {
                    if (child.getFileName().toString().equals(".git")) continue;
                    copyInput(child, destination.resolve(child.getFileName()));
                }
            }
        } else {
            throw new GradleException("Refusing linked or special build input: " + source);
        }
    }

    static List<String> arguments(RecipeTasks.Target target, RecipeCatalog.Resolved entry, Path context, String stage) {
        var sdk = entry.sdkSource();
        String prefix = RecipeCatalog.git(entry.sdkBuildRoot(), "rev-parse", "--show-prefix");
        String root = prefix.isEmpty() ? "/sdk" : "/sdk/" + prefix.replaceFirst("/$", "");
        return List.of("-f", context.resolve("Dockerfile").toString(), "--target", stage,
                "--build-arg", "GRAALVM_DISTRIBUTION=" + target.nativeOptions().distribution(),
                "--build-arg", "SDK_REVISION=" + sdk.get("revision").asText(),
                "--build-arg", "SDK_ORIGIN=" + sdk.get("origin").asText(),
                "--build-arg", "SDK_ROOT=" + root,
                "--build-arg", "SDK_PROJECT=" + entry.sdkBuildRoot().relativize(entry.sdkDirectory()),
                "--build-arg", "SDK_ID=" + target.sdk(),
                "--build-arg", "SDK_VERSION=" + sdk.get("version").asText(), context.toString());
    }

    static void export(ExecOperations exec, String docker, RecipeTasks.Target target,
                       RecipeCatalog.Resolved entry, Path context, Path output) {
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
            throw new GradleException("Refusing to overwrite native container output: " + output);
        }
        List<String> command = new ArrayList<>(List.of(docker, "build", "--output",
                "type=local," + RecipeContainerBuild.csvField("dest=" + output)));
        command.addAll(arguments(target, entry, context, RecipeContainerBuild.TARGET));
        exec.exec(spec -> {
            spec.environment("DOCKER_BUILDKIT", "1");
            spec.commandLine(command);
        });
        Path executable = output.resolve("application");
        if (!Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(executable)) {
            throw new GradleException("Missing native container executable for " + target.field());
        }
    }
}
