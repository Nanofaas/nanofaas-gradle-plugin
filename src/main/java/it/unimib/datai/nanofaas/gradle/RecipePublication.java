package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Only the component builders can push their Buildx outputs. Never consult a local image tag. */
final class RecipePublication {
    private static final ObjectMapper JSON = new ObjectMapper();

    private RecipePublication() { }

    interface Push {
        void run() throws IOException;
    }

    record Step(JsonNode assembled, Path report, Push push) { }

    static void publish(Path report, ObjectNode combined, List<String> platforms, List<Step> steps) throws IOException {
        for (Step step : steps) {
            for (JsonNode component : step.assembled().path("components")) {
                JsonNode image = component.path("image");
                if (!image.isNull() && (image.has("id") || image.has("digest") || image.has("manifests")
                        || !JSON.valueToTree(platforms).equals(image.path("platforms")))) {
                    throw new GradleException("Expected cache-only Buildx output for " + image.path("reference"));
                }
            }
        }
        combined.put("publication", "incomplete");
        RecipeArtifacts.writeReport(report, combined);
        int start = 0;
        for (Step step : steps) {
            if (step.assembled().path("components").findValues("image").stream().anyMatch(JsonNode::isObject)) {
                try {
                    step.push().run();
                } catch (IOException | RuntimeException failure) {
                    // A component builder records successful pushes even if a later image fails.
                    try {
                        collect(step, combined, start);
                        RecipeArtifacts.writeReport(report, combined);
                    } catch (IOException | RuntimeException missing) {
                        failure.addSuppressed(missing);
                    }
                    throw failure;
                }
                boolean complete = collect(step, combined, start);
                RecipeArtifacts.writeReport(report, combined);
                if (!complete) throw new GradleException("Incomplete publication in " + step.report());
            }
            start += step.assembled().path("components").size();
        }
        combined.put("publication", "complete");
        RecipeArtifacts.writeReport(report, combined);
    }

    private static boolean collect(Step step, ObjectNode combined, int start) throws IOException {
        Path path = step.report();
        if (Files.isSymbolicLink(path) || Files.isSymbolicLink(path.getParent())) {
            throw new GradleException("Unsafe builder report " + path);
        }
        JsonNode published = JSON.readTree(path.toFile());
        if (!RecipeOutput.validReport(published)) throw new GradleException("Invalid Buildx report " + path);
        // Only registry evidence may differ from the verified assembly.
        JsonNode normalized = published.deepCopy();
        boolean complete = true;
        for (JsonNode component : normalized.path("components")) {
            if (component.path("image") instanceof ObjectNode image) {
                complete &= "published".equals(image.path("status").asText());
                image.put("status", "built").remove(List.of("digest", "manifests"));
            }
        }
        if (!normalized.equals(step.assembled())) throw new GradleException("Buildx inputs changed in " + path);
        int index = start;
        for (JsonNode node : published.path("components")) {
            ((ObjectNode) combined.path("components").get(index++)).set("image", node.get("image"));
        }
        return complete;
    }
}
