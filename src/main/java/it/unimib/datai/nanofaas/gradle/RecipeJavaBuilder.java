package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import org.gradle.api.GradleException;
import org.gradle.process.ExecOperations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Stages a single standalone function or service using its own Gradle composite build. */
final class RecipeJavaBuilder {
    private RecipeJavaBuilder() {
    }

    static void validate(RecipeTasks.Target target, Path project) {
        if (target.controlPlane() || !List.of("java", "java-lite").contains(target.sdk())
                || !List.of("jvm", "native").contains(target.mode()) || (target.containerBuilt() && !"native".equals(target.mode()))) {
            throw new GradleException(target.field() + ": unsupported standalone Java build ("
                    + target.sdk() + ", " + target.mode() + ")");
        }
        if (!Files.isRegularFile(project.resolve("gradlew")) || !Files.isExecutable(project.resolve("gradlew"))
                || !hasGradleFile(project, "settings") || !hasGradleFile(project, "build")) {
            throw new GradleException(target.field() + ": expected standalone Gradle wrapper, settings and build in " + project);
        }
    }

    private static boolean hasGradleFile(Path project, String name) {
        return Files.isRegularFile(project.resolve(name + ".gradle")) || Files.isRegularFile(project.resolve(name + ".gradle.kts"));
    }

    static List<String> nativeArguments(RecipeTasks.Target target) {
        List<String> command = new ArrayList<>();
        var options = target.nativeOptions();
        if (options != null) {
            command.add("-PnativeOptimization=" + options.optimization());
            command.add("-PnativeGc=" + options.gc());
            if (!options.monitoring().isEmpty()) command.add("-PnativeMonitoring=" + String.join(",", options.monitoring()));
            if (options.maxHeap() != null) command.add("-PnativeMaxHeap=" + options.maxHeap());
        }
        return command;
    }

    static void stage(ExecOperations exec, RecipeTasks.Target target, Path project, Path sdkBuildRoot,
                      Path sdkDirectory, String sdkVersion, Path output, Path scratch) {
        validate(target, project);
        if (target.containerBuilt()) throw new GradleException("Container builds cannot use the host producer");
        try (var verification = NativeSdkEvidence.gradleVerification(sdkBuildRoot, sdkDirectory, target.sdk(), sdkVersion)) {
            prepareOutput(output);
            Path root = project.toRealPath();
            Path work = Files.createTempDirectory(Files.createDirectories(scratch), "java-artifact-").toAbsolutePath();
            Path init = work.resolve("stage.gradle");
            try (var script = RecipeJavaBuilder.class.getResourceAsStream("/recipes/stage-java.gradle")) {
                Files.copy(Objects.requireNonNull(script), init);
            }
            Path result = work.resolve("artifact.json");
            List<String> command = new ArrayList<>(List.of(root.resolve("gradlew").toString(), "--no-configuration-cache",
                    "--console=plain", "--init-script", verification.init().toString(), "--init-script", init.toString(),
                    "-PnanofaasRecipeBuildMode=" + target.mode()));
            command.addAll(nativeArguments(target));
            command.add(NativeSdkEvidence.VERIFY_TASK);
            command.add(":nanofaasLocateJavaArtifact");
            int status = exec.exec(spec -> {
                spec.setWorkingDir(root);
                spec.environment(verification.environment());
                spec.environment("NANOFAAS_JAVA_RESULT", result.toString());
                spec.environment("NANOFAAS_JAVA_PRODUCER", RecipeTasks.taskName(target.sdk(), target.mode()));
                spec.commandLine(command);
                spec.setIgnoreExitValue(true);
            }).getExitValue();
            if (status != 0 || !Files.isRegularFile(result, LinkOption.NOFOLLOW_LINKS)) {
                throw new GradleException(target.field() + ": SDK verification or standalone Java build failed");
            }
            JsonNode evidence = new ObjectMapper().readTree(result.toFile());
            Path artifact = Path.of(evidence.required("artifact").asText()).toRealPath();
            if (!artifact.startsWith(root) || artifact.equals(root)) throw new GradleException("Artifact outside " + root);
            RecipeTasks.Target staged = target;
            if ("native".equals(target.mode())) {
                if (!Files.isExecutable(artifact)) throw new GradleException("Invalid native executable " + artifact);
                copy(artifact, output.resolve("application"));
                copySiblings(artifact.getParent(), "*.so", output);
            } else if ("java-lite".equals(target.sdk())) {
                Path lib = Files.createDirectory(output.resolve("lib"));
                if (copySiblings(artifact, "*.jar", lib) == 0) throw new GradleException("Empty Java Lite classpath " + artifact);
                String main = evidence.required("mainClass").asText("");
                if (main.isBlank()) throw new GradleException("Missing Java Lite application.mainClass");
                staged = withMainClass(target, main);
            } else {
                copy(artifact, output.resolve("app.jar"));
            }
            RecipeArtifacts.writeRuntimeFiles(output, staged, NullNode.getInstance());
        } catch (IOException e) {
            throw new GradleException(target.field() + ": cannot stage standalone Java artifact", e);
        }
    }

    private static RecipeTasks.Target withMainClass(RecipeTasks.Target target, String mainClass) {
        return new RecipeTasks.Target(target.field(), target.kind(), target.name(), target.sdk(), target.mode(), target.task(),
                target.dockerfile(), target.contextDir(), target.stagingDir(), target.image(), target.jvmArgs(), mainClass,
                target.nativeOptions());
    }

    private static void prepareOutput(Path output) throws IOException {
        Files.createDirectories(output);
        try (var contents = Files.list(output)) {
            if (Files.isSymbolicLink(output) || contents.findAny().isPresent()) {
                throw new GradleException("Expected an empty Java staging directory: " + output);
            }
        }
    }

    private static int copySiblings(Path source, String pattern, Path output) throws IOException {
        int count = 0;
        try (var entries = Files.newDirectoryStream(source, pattern)) {
            for (Path entry : entries) {
                copy(entry, output.resolve(entry.getFileName()));
                count++;
            }
        }
        return count;
    }

    private static void copy(Path source, Path destination) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) == 0) {
            throw new GradleException("Missing or empty Java artifact " + source);
        }
        Files.copy(source, destination);
        if (Files.mismatch(source, destination) != -1) throw new GradleException("Staged Java artifact differs from " + source);
    }
}
