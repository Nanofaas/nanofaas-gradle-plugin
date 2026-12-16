package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import org.gradle.api.GradleException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;

import static it.unimib.datai.nanofaas.gradle.RecipeCatalog.*;

/** Validate the compatibility manifest without resolving any repository. */
record PlatformBom(String version, String pluginVersion, JsonNode sources, JsonNode profiles, JsonNode images) {
    private static final Set<String> ROLES = Set.of("java", "rust", "functions", "sdks");

    static PlatformBom read(Path file) {
        Path path = file.toAbsolutePath();
        JsonNode data = optionalYaml(path.getParent(), path.getFileName().toString());
        if (!data.path("schemaVersion").isIntegralNumber() || !data.path("schemaVersion").asText().equals("1"))
            throw new GradleException("Expected bom.yaml schemaVersion 1");
        String version = required(data,"version");
        String plugin = required(data,"pluginVersion");
        CatalogVersion.parse(version);
        CatalogVersion.parse(plugin);
        try (var stream = PlatformBom.class.getResourceAsStream("/recipes/plugin-version.txt")) {
            if (stream == null) throw new GradleException("Missing plugin version");
            equal("plugin version", plugin, new String(stream.readAllBytes(), StandardCharsets.UTF_8).strip());
        } catch (IOException e) {
            throw new GradleException("Cannot verify plugin version", e);
        }
        JsonNode sources = data.path("sources");
        JsonNode profiles = data.path("profiles");
        JsonNode images = data.path("images");
        if (!sources.isObject() || sources.isEmpty() || !profiles.isObject() || !images.isObject())
            throw new GradleException("Expected BOM sources, profiles and images maps");
        sources.properties().forEach(entry -> {
            String role = entry.getKey();
            JsonNode pin = entry.getValue();
            if (!ROLES.contains(role) || pin.size() != 3 || !required(pin,"rev").matches("[a-f0-9]{40}"))
                throw new GradleException("Expected git, full commit SHA and version for " + role);
            cleanGit(required(pin,"git"));
            CatalogVersion.parse(required(pin,"version"));
        });
        profiles.properties().forEach(entry -> {
            JsonNode pair = entry.getValue();
            if (entry.getKey().isBlank() || pair.size() != 2)
                throw new GradleException("Expected paired Java and Rust recipes");
            for (String role : Set.of("java","rust")) {
                String recipe = required(pair, role);
                if (!recipe.matches("recipes/[a-zA-Z0-9_-]+[.]ya?ml"))
                    throw new GradleException("Invalid profile recipe " + recipe);
            }
        });
        images.properties().forEach(entry -> {
            if (!entry.getKey().matches("sha256:[a-f0-9]{64}") || !entry.getValue().isTextual()
                    || !entry.getValue().asText().matches("[a-z0-9.-]+(:[0-9]+)?(/[a-z0-9._-]+)+"))
                throw new GradleException("Expected OCI digest mapped to a repository without a tag");
        });
        return new PlatformBom(version, plugin, sources, profiles, images);
    }

    static void verifyCheckout(String role, Path checkout, JsonNode pin) {
        equal(role + " revision", required(pin,"rev"), git(checkout,"rev-parse","HEAD"));
        equal(role + " origin", canonical(required(pin,"git")),
                canonical(git(checkout,"config","--local","--get","remote.origin.url")));
        if (!git(checkout,"status","--porcelain").isEmpty())
            throw new GradleException("Modified " + role + " checkout");
    }
}
