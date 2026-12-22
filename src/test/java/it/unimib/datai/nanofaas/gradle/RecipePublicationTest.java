package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecipePublicationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INDEX = "sha256:" + "1".repeat(64);
    private static final List<String> PLATFORMS = List.of("linux/amd64", "linux/arm64");
    @TempDir Path root;
    private final List<String> pushes = new ArrayList<>();

    private ObjectNode report(String name) {
        ObjectNode result = JSON.createObjectNode().put("schemaVersion", 2).put("tag", "test").putNull("source");
        result.putObject("recipe").put("name", "sample").put("sha256", "a".repeat(64));
        result.putArray("modules");
        var component = result.putArray("components").addObject().put("name", name).put("kind", "function")
                .put("sdk", "python").put("mode", "container").putNull("artifact");
        component.putObject("image").put("reference", "example/" + name + ":test").put("status", "built")
                .putArray("platforms").add("linux/amd64").add("linux/arm64");
        return result;
    }

    private RecipePublication.Step step(ObjectNode before, String outcome) {
        String name = before.at("/components/0/name").asText();
        Path file = root.resolve(name + ".json");
        return new RecipePublication.Step(before, file, () -> {
            pushes.add(name);
            ObjectNode after = before.deepCopy();
            ObjectNode image = (ObjectNode) after.at("/components/0/image");
            image.put("status", outcome);
            if ("published".equals(outcome)) {
                image.put("digest", INDEX).putObject("manifests")
                        .put("linux/amd64", "sha256:" + "2".repeat(64))
                        .put("linux/arm64", "sha256:" + "3".repeat(64));
            }
            if ("invalid".equals(outcome)) image.put("status", "published");
            JSON.writeValue(file.toFile(), after);
            if ("failed".equals(outcome)) throw new GradleException("push failed");
        });
    }

    private ObjectNode publish(String outcome, ObjectNode second) throws IOException {
        var first = report("first");
        var combined = first.deepCopy();
        combined.withArray("components").add(second.at("/components/0").deepCopy());
        combined.withObject("/recipe").put("sha256", "b".repeat(64));
        RecipePublication.publish(root.resolve("distribution.json"), combined, PLATFORMS,
                List.of(step(first, "published"), step(second, outcome)));
        return combined;
    }

    @Test
    void keepsOriginalHashAndOnlyUsesConfirmedIndexAndManifestDigests() throws IOException {
        var report = publish("published", report("second"));
        assertThat(pushes).containsExactly("first", "second");
        assertThat(report.path("publication").asText()).isEqualTo("complete");
        assertThat(report.at("/recipe/sha256").asText()).isEqualTo("b".repeat(64));
        for (var item : report.path("components")) {
            assertThat(item.at("/image/digest").asText()).isEqualTo(INDEX);
            assertThat(item.at("/image/manifests").size()).isEqualTo(2);
        }
    }

    @Test
    void rejectsStaleLocalImageOrWrongPlatformsBeforeFirstPush() {
        var second = report("second");
        var image = (ObjectNode) second.at("/components/0/image");
        image.put("id", INDEX);
        assertThatThrownBy(() -> publish("published", second)).isInstanceOf(GradleException.class);
        image.remove("id");
        image.putArray("platforms").add("linux/amd64");
        assertThatThrownBy(() -> publish("published", second)).isInstanceOf(GradleException.class);
        assertThat(pushes).isEmpty();
    }

    @Test
    void keepsFirstReceiptOnPartialFailureOrMissingEvidence() throws IOException {
        for (String outcome : List.of("failed", "published-unverified", "invalid")) {
            assertThatThrownBy(() -> publish(outcome, report("second"))).isInstanceOf(GradleException.class);
            var result = JSON.readTree(root.resolve("distribution.json").toFile());
            assertThat(result.path("publication").asText()).isEqualTo("incomplete");
            assertThat(result.at("/components/0/image/digest").asText()).isEqualTo(INDEX);
            assertThat(result.at("/components/1/image/status").asText())
                    .isEqualTo("invalid".equals(outcome) ? "built" : outcome);
        }
    }

    @Test
    void failingToStartBuildxCleansUpTemporaryMetadata() throws IOException {
        var exec = ProjectBuilder.builder().build().getObjects().newInstance(RecipeArtifacts.Services.class).getExec();
        Path file = root.resolve("report.json");
        JSON.writeValue(file.toFile(), report("cp"));
        List<Path> metadata = new ArrayList<>();
        assertThatThrownBy(() -> RecipeArtifacts.publishBuildx(exec, "docker", file,
                Map.of("example/cp:test", path -> {
                    metadata.add(path);
                    return List.of(root.resolve("missing-buildx").toString());
                }))).isInstanceOf(GradleException.class);
        assertThat(metadata).singleElement().satisfies(path -> assertThat(path).doesNotExist());
        assertThat(JSON.readTree(file.toFile()).at("/components/0/image/status").asText()).isEqualTo("failed");
    }

    @Test
    void failingToStartInspectorPreservesThePushedDigest() throws IOException {
        var exec = ProjectBuilder.builder().build().getObjects().newInstance(RecipeArtifacts.Services.class).getExec();
        Path file = root.resolve("report.json");
        JSON.writeValue(file.toFile(), report("cp"));
        Path evidence = root.resolve("metadata.json");
        JSON.writeValue(evidence.toFile(), Map.of("containerimage.digest", INDEX));
        assertThatThrownBy(() -> RecipeArtifacts.publishBuildx(exec, root.resolve("missing-docker").toString(), file,
                Map.of("example/cp:test", path -> List.of("cp", evidence.toString(), path.toString()))))
                .isInstanceOf(GradleException.class).hasMessageContaining("published-unverified").hasCauseInstanceOf(GradleException.class);
        var image = JSON.readTree(file.toFile()).at("/components/0/image");
        assertThat(image.path("status").asText()).isEqualTo("published-unverified");
        assertThat(image.path("digest").asText()).isEqualTo(INDEX);
    }
}
