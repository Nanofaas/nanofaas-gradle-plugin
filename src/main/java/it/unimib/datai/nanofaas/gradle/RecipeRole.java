package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import org.gradle.api.GradleException;
import org.gradle.api.initialization.Settings;

import java.util.List;

enum RecipeRole {
    LEGACY, JAVA, RUST, SDKS, FUNCTIONS, PLATFORM;

    static RecipeRole of(Settings settings) {
        String value = settings.getProviders().gradleProperty("nanofaasRole").getOrNull();
        if (value == null) return LEGACY;
        return switch (value) {
            case "java" -> JAVA;
            case "rust" -> RUST;
            case "sdks" -> SDKS;
            case "functions" -> FUNCTIONS;
            case "platform" -> PLATFORM;
            default -> throw new GradleException("Unknown nanofaasRole '" + value
                    + "' (expected java, rust, sdks, functions or platform)");
        };
    }

    boolean ownsJavaModules() {
        return this == LEGACY || this == JAVA;
    }

    boolean supportsCli() {
        return this != FUNCTIONS && this != SDKS;
    }

    static boolean cliOnly(Settings settings) {
        List<String> tasks = settings.getStartParameter().getTaskNames().stream()
                .map(task -> task.substring(task.lastIndexOf(':') + 1)).toList();
        return tasks.contains("assembleRecipeCli") && tasks.stream().noneMatch(
                task -> task.contains("Recipe") && !task.equals("assembleRecipeCli"));
    }

    void requireSupported(RecipeReader.Document recipe, boolean cliOnly) {
        JsonNode data = recipe.data();
        boolean server = data.has("controlPlane");
        boolean rust = RecipeRust.selected(data);
        boolean components = !data.path("functions").isEmpty() || !data.path("services").isEmpty();
        boolean supported = switch (this) {
            case LEGACY -> (!cliOnly || server) && (recipe.declaredVersion() < 3 || !components || !server || cliOnly);
            case PLATFORM -> !cliOnly || server;
            case JAVA -> server && !rust && (cliOnly || !components);
            case RUST -> server && rust && (cliOnly || !components);
            case FUNCTIONS -> !server && !cliOnly;
            case SDKS -> false;
        };
        if (!supported) {
            if (cliOnly && !server) {
                throw RecipeReader.failure(recipe.source(), "assembleRecipeCli requires a controlPlane selection");
            }
            String task = cliOnly ? "assembleRecipeCli" : "assembleRecipe";
            throw RecipeReader.failure(recipe.source(), "The " + name().toLowerCase(java.util.Locale.ROOT)
                    + " repository cannot build this selection. In the NanoFaaS platform run ./gradlew "
                    + task + " -Precipe=" + recipe.source());
        }
    }
}
