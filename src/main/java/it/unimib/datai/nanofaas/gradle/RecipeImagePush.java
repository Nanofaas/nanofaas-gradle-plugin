package it.unimib.datai.nanofaas.gradle;

import org.gradle.api.GradleException;
import org.gradle.process.ExecOperations;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A successful push can still lack registry evidence. Only failures before confirmation throw. */
record RecipeImagePush(String digest, Map<String, String> manifests, String problem, GradleException cause) {
    private static final Pattern PUSH_DIGEST = Pattern.compile("(?m)^(\\S+): digest: (sha256:[0-9a-f]{64}) size: \\d+$");

    static RecipeImagePush classic(ExecOperations exec, String docker, String reference) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int exit = exec.exec(spec -> {
            spec.commandLine(docker, "push", reference);
            spec.setStandardOutput(output);
            spec.setIgnoreExitValue(true);
        }).getExitValue();
        String text = output.toString(StandardCharsets.UTF_8);
        System.out.print(text);
        if (exit != 0) {
            throw new GradleException("docker push " + reference + " failed (exit " + exit + ")");
        }
        String digest = pushedDigest(text, reference);
        return new RecipeImagePush(digest, null, digest == null ? "its registry digest could not be determined" : null, null);
    }

    static RecipeImagePush buildx(ExecOperations exec, String docker, String reference, List<String> platforms,
                                  Function<Path, List<String>> command) {
        String digest = pushWithMetadata(exec, reference, command);
        if (digest == null) {
            return new RecipeImagePush(null, null, "its digest could not be read from the build metadata", null);
        }
        String raw;
        try {
            raw = inspectRaw(exec, docker, reference, digest);
        } catch (GradleException failure) {
            return new RecipeImagePush(digest, null, "its pushed index could not be read", failure);
        }
        Map<String, String> manifests = RecipeBuildx.manifests(raw, digest, platforms);
        if (!RecipeBuildx.covers(manifests, platforms)) {
            String problem = manifests == null ? "its pushed index could not be read"
                    : "its platforms " + manifests.keySet() + " do not match " + platforms;
            return new RecipeImagePush(digest, null, problem, null);
        }
        return new RecipeImagePush(digest, manifests, null, null);
    }

    private static String pushWithMetadata(ExecOperations exec, String reference, Function<Path, List<String>> command) {
        Path metadata;
        try {
            metadata = Files.createTempFile("recipe-buildx-", ".json");
        } catch (IOException exception) {
            throw new GradleException("Cannot create a temporary buildx metadata file (" + exception + ")", exception);
        }
        try {
            int exit = exec.exec(spec -> {
                spec.commandLine(command.apply(metadata));
                spec.setIgnoreExitValue(true);
            }).getExitValue();
            if (exit != 0) {
                throw new GradleException("docker buildx build --push " + reference + " failed (exit " + exit + ")");
            }
            return RecipeBuildx.pushedDigest(Files.readString(metadata));
        } catch (IOException unreadable) {
            return null;
        } finally {
            try {
                Files.deleteIfExists(metadata);
            } catch (IOException ignored) {
                // Cleanup must not mask a push result.
            }
        }
    }

    /** imagetools inspect --raw of a pushed digest; empty when the registry cannot be read. */
    private static String inspectRaw(ExecOperations exec, String docker, String reference, String digest) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int exit = exec.exec(spec -> {
            spec.commandLine(RecipeBuildx.imagetools(docker, reference, digest));
            spec.setStandardOutput(output);
            spec.setIgnoreExitValue(true);
        }).getExitValue();
        return exit == 0 ? output.toString(StandardCharsets.UTF_8) : "";
    }

    /** The manifest digest docker push prints for this tag ("<tag>: digest: sha256:... size: N"), never an image ID. */
    static String pushedDigest(String pushOutput, String reference) {
        String tag = reference.substring(reference.lastIndexOf(':') + 1);
        Matcher matcher = PUSH_DIGEST.matcher(pushOutput);
        while (matcher.find()) {
            if (matcher.group(1).equals(tag)) {
                return matcher.group(2);
            }
        }
        return null;
    }
}
