package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;
import org.gradle.api.initialization.Settings;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JavaSelectionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path directory;

    @Test
    void derivesOfficialPathsFromTheFullModuleId() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));
        String provider = "k8s-deployment-provider";
        official(modules, provider, "", "", "", "");
        assertThat(resolve(modules, "1.2.0", textModule(provider)).modules()).containsOnlyKeys(provider);
        assertThat(JavaSelection.apiPath("p2p-discovery")).isEqualTo(":p2p-discovery-api");

        Files.move(modules.resolve(provider), Files.createDirectory(modules.resolve("deployment-provider")).resolve("k8s"));
        assertThatThrownBy(() -> resolve(modules, "1.2.0", textModule(provider)))
                .isInstanceOf(GradleException.class).hasMessageContaining("Unknown control-plane module(s)");
    }

    @Test
    void ignoresMalformedUnselectedOfficialModules() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));
        official(modules, "selected", "", "", "", "");
        Path malformed = Files.createDirectories(modules.resolve("unselected"));
        Files.writeString(malformed.resolve("module.properties"), "not a valid descriptor\n");

        JavaSelection result = resolve(modules, "1.2.0", textModule("selected"));

        assertThat(result.modules()).containsOnlyKeys("selected");
    }

    @Test
    void rejectsUnknownRequestedOfficialModule() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));

        assertThatThrownBy(() -> resolve(modules, "1.2.0", textModule("missing")))
                .isInstanceOf(GradleException.class).hasMessageContaining("Unknown control-plane module(s)");
    }

    @Test
    void permitsLocalExternalModuleToShareOfficialId() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));
        official(modules, "same", "", "", "", "");
        Path external = external("same", "1.0.0", ">=1.0.0", "", "", "", "");

        JavaSelection result = resolve(modules, "1.2.0", textModule("same"), externalModule("same", external, "1.0.0"));

        assertThat(result.modules()).hasSize(2).containsKey("same");
        assertThat(result.modules().values()).extracting(JavaSelection.Entry::identity)
                .contains("same", "same@" + external.toRealPath());
    }

    @Test
    void rejectsAmbiguousIdReferenceAcrossLocalAndExternalHomonyms() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));
        official(modules, "same", "", "", "", "");
        Path external = external("same", "1.0.0", ">=1.0.0", "", "", "", "");
        Path consumer = external("consumer", "1.0.0", ">=1.0.0", "same", "", "", "");

        assertThatThrownBy(() -> resolve(modules, "1.2.0", textModule("same"),
                externalModule("same", external, "1.0.0"), externalModule("consumer", consumer, "1.0.0")))
                .isInstanceOf(GradleException.class).hasMessageContaining("ambiguous reference same");
    }

    @Test
    void officialAutoscalerDoesNotBindToExternalHomonymousAsyncQueue() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));
        official(modules, "autoscaler", "", "", "async-queue, sync-queue", "");
        Path externalQueue = external("async-queue", "1.0.0", ">=1.0.0", "", "", "", "");

        assertThatThrownBy(() -> resolve(modules, "1.2.0", textModule("autoscaler"),
                externalModule("async-queue", externalQueue, "1.0.0")))
                .isInstanceOf(GradleException.class).hasMessageContaining("requires at least one oneOf module");
    }

    @Test
    void resolvesExplicitExternalQueueAndForkRequirement() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));
        Path queue = external("external-queue", "1.0.0", ">=1.0.0", "", "", "", "");
        Path fork = external("external-fork", "1.0.0", ">=1.0.0", "external-queue", "", "", "");

        JavaSelection result = resolve(modules, "1.2.0", externalModule("external-queue", queue, "1.0.0"),
                externalModule("external-fork", fork, "1.0.0"));

        String queueKey = result.modules().entrySet().stream().filter(e -> e.getValue().id().equals("external-queue"))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        JavaSelection.Entry forkEntry = result.modules().values().stream()
                .filter(entry -> entry.id().equals("external-fork")).findFirst().orElseThrow();
        assertThat(result.modules().keySet()).contains(queueKey).allMatch(key -> key.contains("--"));
        assertThat(forkEntry.identity()).startsWith("external-fork@");
        assertThat(forkEntry.descriptor().strongRequirements()).containsExactly("external-queue");
    }

    @Test
    void enforcesExactExternalVersionAndCoreCompatibility() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));
        Path external = external("external", "1.0.1", ">=1.0.0", "", "", "", "");

        assertThatThrownBy(() -> resolve(modules, "1.2.0", externalModule("external", external, "1.0.0")))
                .isInstanceOf(GradleException.class).hasMessageContaining("expected exact version 1.0.0");

        Path incompatible = external("incompatible", "1.0.0", ">=2.0.0", "", "", "", "");
        assertThatThrownBy(() -> resolve(modules, "1.2.0", externalModule("incompatible", incompatible, "1.0.0")))
                .isInstanceOf(GradleException.class).hasMessageContaining("incompatible with requires.core");
    }

    @Test
    void resolvesExternalConflictsAcrossQualifiedModuleKeys() throws Exception {
        Path modules = Files.createDirectory(directory.resolve("modules"));
        Path queue = external("external-queue", "1.0.0", ">=1.0.0", "", "", "", "external-fork");
        Path fork = external("external-fork", "1.0.0", ">=1.0.0", "", "", "", "");

        assertThatThrownBy(() -> resolve(modules, "1.2.0", externalModule("external-queue", queue, "1.0.0"),
                externalModule("external-fork", fork, "1.0.0")))
                .isInstanceOf(GradleException.class).hasMessageContaining("conflict");
    }

    private JavaSelection resolve(Path modulesRoot, String core, JsonNode... modules) throws Exception {
        ObjectNode data = JSON.createObjectNode();
        ArrayNode moduleList = data.putObject("controlPlane").putArray("modules");
        for (JsonNode module : modules) moduleList.add(module);
        Path recipeFile = directory.resolve("recipe.yaml");
        RecipeReader.Document recipe = new RecipeReader.Document(recipeFile, data, "", "local", 2);
        return JavaSelection.resolve(settings(core), recipe, modulesRoot);
    }

    private JsonNode textModule(String id) {
        return JSON.getNodeFactory().textNode(id);
    }

    private ObjectNode externalModule(String id, Path path, String version) {
        ObjectNode source = JSON.createObjectNode();
        source.put("id", id).put("path", path.toString()).put("version", version);
        return source;
    }

    private Path external(String id, String version, String core, String strong, String weak,
                          String oneOf, String conflicts) throws Exception {
        Path root = Files.createDirectories(directory.resolve("external").resolve(id + "-" + directory.getNameCount()
                + "-" + System.nanoTime()));
        Files.writeString(root.resolve("build.gradle"), "");
        Files.writeString(root.resolve("module.properties"), """
                schemaVersion=2
                id=%s
                version=%s
                defaultEnabled=false
                requires.core=%s
                requires.strong=%s
                requires.weak=%s
                requires.oneOf=%s
                conflicts=%s
                """.formatted(id, version, core, strong, weak, oneOf, conflicts));
        return root;
    }

    private void official(Path modulesRoot, String id, String strong, String weak, String oneOf, String conflicts)
            throws Exception {
        Path root = Files.createDirectories(modulesRoot.resolve(id));
        Files.writeString(root.resolve("build.gradle"), "");
        Files.writeString(root.resolve("module.properties"), """
                schemaVersion=1
                id=%s
                defaultEnabled=false
                requires.strong=%s
                requires.weak=%s
                requires.oneOf=%s
                conflicts=%s
                """.formatted(id, strong, weak, oneOf, conflicts));
    }

    private Settings settings(String core) {
        Provider<String> provider = proxy(Provider.class, (method, args) -> method.equals("getOrNull") ? core : null);
        ProviderFactory providers = proxy(ProviderFactory.class,
                (method, args) -> method.equals("gradleProperty") ? provider : null);
        return proxy(Settings.class, (method, args) -> switch (method) {
            case "getProviders" -> providers;
            case "getSettingsDir" -> directory.toFile();
            default -> null;
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Invocation invocation) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) ->
                invocation.call(method.getName(), args));
    }

    @FunctionalInterface
    private interface Invocation {
        Object call(String method, Object[] args);
    }
}
