package it.unimib.datai.nanofaas.gradle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.gradle.api.GradleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;

class PlatformBomTest {
    @TempDir Path root;
    private static final String SHA = "a".repeat(40);
    private static final String PLUGIN_VERSION = System.getProperty("nanofaas.test.pluginVersion");
    private static final String BOM = """
            schemaVersion: 1
            version: 0.1.0
            pluginVersion: %s
            sources:
              java: {git: 'https://example.org/java', rev: '%s', version: 1.0.0}
            profiles:
              core: {java: recipes/core-java.yaml, rust: recipes/core-rust.yaml}
            images: {}
            """.formatted(PLUGIN_VERSION, SHA);

    private PlatformBom read(String yaml) throws IOException {
        return PlatformBom.read(Files.writeString(root.resolve("bom.yaml"), yaml));
    }

    @Test void readsOnlyDeclaredPinsWithoutFetchingThem() throws Exception {
        assertThat(read(BOM).sources().at("/java/rev").asText()).isEqualTo(SHA);
    }

    @Test void rejectsFloatingRevisionsAndInvalidVersions() {
        for (String value : new String[]{"main", "abc1234", SHA + "0", "z".repeat(40)}) {
            assertThatThrownBy(() -> read(BOM.replace(SHA, value))).isInstanceOf(GradleException.class);
        }
        assertThatThrownBy(() -> read(BOM.replace("pluginVersion: " + PLUGIN_VERSION, "pluginVersion: 99.0.0"))).hasMessageContaining("plugin version");
        assertThatThrownBy(() -> read(BOM.replace("1.0.0", "latest"))).isInstanceOf(GradleException.class);
        assertThatThrownBy(() -> read(BOM.replace("git:", "path:"))).isInstanceOf(GradleException.class);
        assertThatThrownBy(() -> read(BOM.replace("schemaVersion: 1", "schemaVersion: '1'")))
                .isInstanceOf(GradleException.class);
    }

    @Test void rejectsIncompleteOrEscapingProfiles() {
        for (String path : new String[]{"../rust.yaml", "/tmp/rust.yaml", "recipes/../rust.yaml", ""}) {
            assertThatThrownBy(() -> read(BOM.replace("recipes/core-rust.yaml", path)))
                    .isInstanceOf(GradleException.class);
        }
        assertThatThrownBy(() -> read(BOM.replace(", rust: recipes/core-rust.yaml", "")))
                .isInstanceOf(GradleException.class);
    }

    @Test void requiresImmutableImages() throws Exception {
        String digest = "sha256:" + "a".repeat(64);
        String image = BOM.replace("images: {}", "images:\n  '" + digest + "': ghcr.io/example/server");
        assertThat(read(image).images().has(digest)).isTrue();
        for (String key : new String[]{"latest", "sha256:abc", "ghcr.io/example/server:latest"}) {
            assertThatThrownBy(() -> read(image.replace(digest,key))).isInstanceOf(GradleException.class);
        }
    }
}
