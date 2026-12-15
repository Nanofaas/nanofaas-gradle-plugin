package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Evidence is computed from the staged bytes, never copied from a builder's assertion. */
final class RecipeEvidence {
    private RecipeEvidence() { }

    static void rust(ObjectNode component, JsonNode manifest) {
        ObjectNode details = component.putObject("rust")
                .put("manifest", component.path("artifact").asText() + RecipeRust.MANIFEST);
        for (String key : List.of("sourceCommit", "profile", "target", "binarySha256", "lockfileSha256")) {
            details.set(key, manifest.get(key));
        }
    }

    static void finish(ObjectNode report, Path output, JsonNode source, JsonNode rustSource, int expected) {
        if (report.path("components").size() != expected) {
            throw new GradleException("Incomplete recipe assembly");
        }
        Set<String> destinations = new HashSet<>();
        for (JsonNode node : report.path("components")) {
            ObjectNode component = (ObjectNode) node;
            if (component.has("rust")) {
                ObjectNode actual = rustSource.deepCopy();
                String revision = component.at("/rust/sourceCommit").asText();
                if (actual.hasNonNull("revision") && !revision.equals(actual.get("revision").asText())) {
                    throw new GradleException("Rust source revision does not match the compiled binary");
                }
                component.set("source", actual.put("revision", revision));
            } else if (!component.has("source")) {
                component.set("source", source);
            }
            ArrayNode files = component.putArray("files");
            if (component.path("artifact").isNull()) continue;
            String artifact = component.path("artifact").asText();
            Path path = output.resolve(artifact).normalize();
            if (!path.startsWith(output) || path.equals(output) || !destinations.add(path.toString())) {
                throw new GradleException("Invalid or duplicate artifact destination " + artifact);
            }
            try (var tree = Files.walk(path)) {
                Path root = output.toRealPath();
                for (Path file : tree.sorted().toList()) {
                    if (Files.isSymbolicLink(file) || !file.toRealPath().startsWith(root)) {
                        throw new GradleException("Unsafe staged path " + file);
                    }
                    if (Files.isDirectory(file)) continue;
                    if (!Files.isRegularFile(file)) throw new GradleException("Invalid artifact " + file);
                    files.addObject().put("path", output.relativize(file).toString().replace('\\', '/'))
                            .put("sha256", RecipeRust.sha256(file));
                }
            } catch (IOException e) {
                throw new GradleException("Cannot verify staged artifact " + artifact, e);
            }
            if (files.isEmpty()) throw new GradleException("Empty artifact " + artifact);
        }
    }
}
