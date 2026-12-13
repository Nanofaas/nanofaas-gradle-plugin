package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecipeRustTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path directory;

    @Test
    void rustValidationDoesNotRequireImageBuilder() {
        assertFalse(RecipeTasks.needsImageBuilder(false, false, false));
        assertTrue(RecipeTasks.needsImageBuilder(true, false, false));
        assertTrue(RecipeTasks.needsImageBuilder(false, true, false));
        assertTrue(RecipeTasks.needsImageBuilder(false, false, true));
    }

    @Test
    void identitiesMatchRustPathGitAndRegistryOrigins() throws Exception {
        Path module = Files.createDirectory(directory.resolve("module"));
        assertThat(identity("{\"id\":\"same\",\"path\":\"module/../module\",\"version\":\"1.0.0\"}"))
                .isEqualTo("same@" + module.toRealPath());
        assertThat(identity("{\"id\":\"same\",\"git\":\"ssh://git@host.example/team/mod.git\",\"rev\":\"0123456789012345678901234567890123456789\",\"version\":\"1.0.0\",\"subdir\":\"platform/mod\"}"))
                .isEqualTo("same@ssh://host.example/team/mod.git#platform/mod");
        assertThat(identity("{\"id\":\"same\",\"registry\":\"private\",\"package\":\"module-pkg\",\"version\":\"1.0.0\"}"))
                .isEqualTo("same@private/module-pkg");
    }

    private String identity(String json) throws Exception {
        JsonNode source = JSON.readTree(json);
        return RecipeRust.identity(source, directory);
    }
}
