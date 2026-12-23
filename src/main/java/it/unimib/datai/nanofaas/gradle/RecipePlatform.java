package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.process.ExecOperations;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/** Each wrapper sees only its own inputs and writes to a fresh directory. */
final class RecipePlatform {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Project project;
    private final RecipeReader.Document recipe;
    private final Path root;
    private final ExecOperations exec;
    private final JsonNode sources;
    private final String pluginVersion;
    private final String bomHash;
    private final boolean cliOnly;
    private final String architecture;
    private final Map<String, String> sdkServiceDirectories = new HashMap<>();
    private final List<Part> parts = new ArrayList<>();
    private final Set<String> images = new HashSet<>();

    private record Part(String role, Path checkout, boolean local, Path input, Path output,
                        List<Expected> expected) { }
    private record Expected(String kind, String name, String sdk, String mode, String image) { }

    RecipePlatform(Project project, RecipeReader.Document recipe, boolean cliOnly) {
        this.project = project;
        this.recipe = RecipeReader.withRepository(recipe, project.getProviders().gradleProperty("recipeRegistry").getOrNull());
        this.architecture = project.getProviders().gradleProperty("recipeArchitecture").getOrNull();
        if (architecture != null) {
            if (!List.of("amd64", "arm64").contains(architecture)) {
                throw fail("Expected amd64 or arm64 for -PrecipeArchitecture");
            }
            List<String> platforms = RecipeBuildx.platforms(recipe.data());
            if (platforms != null && !platforms.equals(List.of("linux/" + architecture))) {
                throw fail("Requested architecture conflicts with registry.platforms");
            }
        }
        this.root = project.getRootDir().toPath();
        this.exec = project.getObjects().newInstance(RecipeArtifacts.Services.class).getExec();
        this.cliOnly = cliOnly;
        Path file = root.resolve("bom.yaml");
        try {
            this.bomHash = Files.exists(file) ? RecipeRust.sha256(file) : null;
        } catch (IOException e) {
            throw new GradleException("Cannot read platform BOM", e);
        }
        PlatformBom bom = bomHash == null ? null : PlatformBom.read(file);
        this.sources = bom == null ? null : bom.sources();
        this.pluginVersion = bom == null ? null : bom.pluginVersion();
    }

    static JsonNode sources(Path root) {
        if (!Files.exists(root.resolve("bom.yaml"))) return null;
        return PlatformBom.read(root.resolve("bom.yaml")).sources();
    }

    void run(String action, Path scratch) {
        boolean publish = action.equals("publishRecipe");
        boolean validate = action.equals("validateRecipe");
        JsonNode data = recipe.data();
        if (architecture != null && !validate && !("linux/" + architecture).equals(
                RecipeBuildx.hostPlatform(System.getProperty("os.arch")))) {
            throw fail("Use a native worker for -PrecipeArchitecture=" + architecture);
        }
        try (var staging = new RecipeOutput.Staging(scratch)) {
            Path temp = staging.path;
            if (data.has("controlPlane")) {
                prepare(temp, RecipeRust.selected(data) ? "rust" : "java");
            }
            if (!cliOnly && (!data.path("functions").isEmpty() || !data.path("services").isEmpty())) {
                prepare(temp, "functions");
            }
            if (publish) {
                if (parts.stream().anyMatch(Part::local) || RecipeTasks.localInputs(project, data)) {
                    throw fail("publishRecipe refuses local sources or overrides");
                }
                if (!data.has("registry") || images.isEmpty()) throw fail("publishRecipe needs a registry and images");
            }
            if (validate) {
                for (Part part : parts) delegate(part, action);
                return;
            }
            // claim() replaces an entire output tree. Never nest one target under another.
            String suffix = (architecture == null ? "/" : "-by-architecture/" + architecture + "/")
                    + data.get("name").asText();
            var build = project.getLayout().getBuildDirectory();
            Path full = RecipeOutput.resolve(root, project.findProperty("recipeOutput"),
                    build.dir("recipes" + suffix).get().getAsFile().toPath());
            Path cli = RecipeOutput.resolve(root, project.findProperty("recipeCliOutput"),
                    build.dir("recipe-cli" + suffix).get().getAsFile().toPath());
            if (data.has("controlPlane")) RecipeOutput.requireSeparate(recipe.source(), root, full, cli);
            Path output = cliOnly ? cli : full;
            for (Part part : parts) {
                RecipeOutput.requireOwned(recipe.source(), output, part.checkout());
                if (!cliOnly && !part.role().equals("functions")) {
                    RecipeArtifacts.requireControlPlaneDockerfile(part.checkout(), data);
                }
            }
            RecipeOutput.claim(recipe.source(), output, root);
            ObjectNode combined = RecipeArtifacts.report(recipe, List.of(), List.of(),
                    RecipeArtifacts.source(exec, root, output), java.util.Map.of());
            List<String> platforms = RecipeBuildx.platforms(data);
            List<RecipePublication.Step> steps = new ArrayList<>();
            for (Part part : parts) {
                delegate(part, cliOnly ? "assembleRecipeCli" : "assembleRecipe");
                JsonNode assembled = merge(part, combined, output);
                if (publish && platforms != null) {
                    steps.add(new RecipePublication.Step(assembled, part.output().resolve(RecipeArtifacts.REPORT), () -> {
                        if (!recipe.sourceSha256().equals(RecipeRust.sha256(recipe.source()))
                                || !assembled.at("/recipe/sha256").asText().equals(RecipeRust.sha256(part.input()))) {
                            throw fail("Recipe changed before publication");
                        }
                        delegate(part, "publishRecipe");
                    }));
                }
            }
            if (publish) {
                for (JsonNode component : combined.path("components")) {
                    for (String key : List.of("source","sdkSource")) {
                        if (component.path(key).path("local").asBoolean() || component.path(key).path("dirty").asBoolean()) {
                            throw fail("publishRecipe refuses local or modified inputs");
                        }
                    }
                }
            }
            for (Part part : parts) verifyInputs(part);
            if (architecture != null) {
                combined.put("architecture", architecture);
                if (platforms == null) verifyImages(combined);
            }
            if (data.has("registry") && (architecture != null || project.hasProperty("recipeRegistry"))) {
                combined.put("registry", data.at("/registry/repository").asText());
            }
            Path report = output.resolve(RecipeArtifacts.REPORT);
            if (publish && platforms != null) {
                if (combined.at("/source/dirty").asBoolean(true)) throw fail("Expected a clean platform checkout");
                RecipePublication.publish(report, combined, platforms, steps);
                return;
            }
            RecipeArtifacts.writeReport(report, combined);
            if (publish) {
                RecipeArtifacts.publish(exec, project.getProviders().gradleProperty("recipeDocker").getOrElse("docker"), report);
            }
        } catch (IOException e) {
            throw new GradleException("Cannot verify platform assembly", e);
        }
    }

    private void verifyImages(JsonNode report) {
        String docker = project.getProviders().gradleProperty("recipeDocker").getOrElse("docker");
        for (JsonNode component : report.path("components")) {
            JsonNode image = component.path("image");
            if (!image.isObject()) continue;
            String ref = image.path("reference").asText();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            exec.exec(spec -> {
                spec.commandLine(docker, "image", "inspect", "--format", "{{.Os}}|{{.Architecture}}|{{.Id}}", ref);
                spec.setStandardOutput(output);
            });
            String expected = "linux|" + architecture + "|" + image.path("id").asText();
            if (!expected.equals(output.toString(StandardCharsets.UTF_8).strip())) {
                throw fail("Unexpected image identity or architecture for " + ref);
            }
        }
    }

    private void prepare(Path temp, String role) throws IOException {
        boolean functions = role.equals("functions");
        String property = "nanofaas" + Character.toUpperCase(role.charAt(0)) + role.substring(1) + "Dir";
        Object override = project.findProperty(property);
        JsonNode pin = sources == null ? null : sources.get(role);
        if (override == null && pin == null) throw fail("Select " + role + " in bom.yaml or supply -P" + property);
        Path checkout = override == null ? RecipeCatalog.checkout(root, pin, root.resolve("bom.yaml"))
                : root.resolve(override.toString()).toRealPath();
        if (checkout.equals(root) || !Files.isExecutable(checkout.resolve("gradlew"))) {
            throw fail("Expected a separate " + role + " checkout with an executable gradlew");
        }
        if (!functions && override == null) {
            String version = role.equals("rust")
                    ? RecipeRust.workspaceVersion(checkout.resolve("Cargo.toml"), recipe.source())
                    : javaVersion(checkout);
            RecipeCatalog.equal(role + " version", pin.get("version").asText(), version);
        }
        ObjectNode selection = recipe.data().deepCopy();
        selection.put("schemaVersion", 3);
        List<Expected> wanted = new ArrayList<>();
        if (functions) {
            selection.remove(List.of("controlPlane", "cli"));
            for (String key : List.of("functions", "services")) {
                for (JsonNode item : selection.path(key)) {
                    if (item.has("sdkEntry")) {
                        var service = RecipeCatalog.resolve(checkout, item, recipe.source(), "service", sources);
                        sdkServiceDirectories.put(item.get("name").asText(),
                                RecipeCatalog.required(service.source(), "subdir"));
                    }
                    for (String field : List.of("source", "sdkSource")) rebase(item.path(field), temp);
                    expected(wanted, key.equals("functions") ? "function" : "service",
                            item.get("name").asText(), item.get("sdk").asText(), item);
                }
            }
        } else {
            selection.remove(List.of("functions", "services"));
            selection.at("/controlPlane/modules").forEach(module -> rebase(module, temp));
            if (!cliOnly) expected(wanted,"control-plane","control-plane",role,selection.get("controlPlane"));
            if (cliOnly || selection.has("cli")) {
                wanted.add(new Expected("cli","nanofaas-cli",role,role.equals("rust") ? "rust" : "jvm",null));
            }
        }
        Path input = temp.resolve(role + ".json");
        JSON.writeValue(input.toFile(), selection);
        parts.add(new Part(role, checkout, override != null || pin.has("path"), input, temp.resolve(role), wanted));
    }

    private static String javaVersion(Path checkout) throws IOException {
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(checkout.resolve("gradle.properties"))) {
            properties.load(reader);
        }
        return properties.getProperty("nanofaasCoreVersion", "");
    }

    private void rebase(JsonNode source, Path temp) {
        if (source.has("path")) {
            Path path = recipe.source().toAbsolutePath().getParent().resolve(source.get("path").asText()).normalize();
            ((ObjectNode) source).put("path", temp.relativize(path).toString());
        }
    }

    private void expected(List<Expected> list, String kind, String name, String sdk, JsonNode component) {
        if (list.stream().anyMatch(e -> e.kind().equals(kind) && e.name().equals(name) && e.sdk().equals(sdk))) {
            throw fail("Duplicate destination for " + kind + " " + name + " " + sdk);
        }
        String image = component.at("/container/image").asText(null);
        if (image != null) {
            String repo = recipe.data().at("/registry/repository").asText("nanofaas/" + recipe.data().get("name").asText());
            image = repo + "/" + image + ":" + recipe.effectiveTag();
            if (!images.add(image)) throw fail("Duplicate image " + image);
        }
        list.add(new Expected(kind, name, sdk, component.at("/build/mode").asText("container"), image));
    }

    private void verifyInputs(Part part) throws IOException {
        if (bomHash != null && !bomHash.equals(RecipeRust.sha256(root.resolve("bom.yaml")))) {
            throw fail("BOM changed during assembly");
        }
        if (!part.local()) PlatformBom.verifyCheckout(part.role(), part.checkout(), sources.get(part.role()));
    }

    private void addContainerdRepository(List<String> args) {
        if (!project.getProviders().gradleProperty("containerdMavenLocal").map(Boolean::parseBoolean).getOrElse(false)) {
            return;
        }
        for (JsonNode module : recipe.data().at("/controlPlane/modules")) {
            if (RecipeContainerBuild.CONTAINERD_MODULE.equals(module.asText())) {
                args.add("-PcontainerdMavenLocal=true");
                String repository = project.getProviders().systemProperty("maven.repo.local").getOrNull();
                if (repository != null) args.add("-Dmaven.repo.local=" + root.resolve(repository).normalize());
                return;
            }
        }
    }

    private void delegate(Part part, String task) throws IOException {
        verifyInputs(part);
        // A reused daemon can pass an absent GIT_ALLOW_PROTOCOL as an empty
        // variable after a restricted build. Git interprets that as denying all
        // transports. Isolate delegates and preserve the caller's actual policy.
        List<String> args = new ArrayList<>(List.of(part.checkout().resolve("gradlew").toString(), task, "--no-daemon",
                "-PnanofaasRole=" + part.role(), "-Precipe=" + part.input(),
                (cliOnly ? "-PrecipeCliOutput=" : "-PrecipeOutput=") + part.output()));
        if (part.role().equals("java") && !cliOnly) addContainerdRepository(args);
        if (part.role().equals("java") && project.hasProperty("nanofaasPluginDir")) {
            // The existing Java settings file still uses the original includeBuild property.
            args.add("-PnanofaasGradlePluginDir=" + root.resolve(project.property("nanofaasPluginDir").toString()).normalize());
        }
        if (part.role().equals("functions")) {
            if (sources != null) {
                args.add("-PnanofaasBom=" + root.resolve("bom.yaml"));
                args.add("-PnanofaasPluginVersion=" + pluginVersion);
            }
            if (part.local()) args.add("-PnanofaasFunctionsDir=" + part.checkout());
        }
        for (String key : List.of("recipeTag","recipeBuilder","recipeDocker","nanofaasPluginDir","nanofaasSdksDir")) {
            if (project.hasProperty(key)) {
                Object value = project.property(key);
                args.add("-P" + key + "=" + (key.endsWith("Dir") ? root.resolve(value.toString()).normalize() : value));
            }
        }
        exec.exec(spec -> {
            spec.setWorkingDir(part.checkout());
            if (architecture != null) spec.environment("DOCKER_DEFAULT_PLATFORM", "linux/" + architecture);
            if (part.role().equals("rust") && !part.local()) {
                // Keep generated Cargo files out of the verified source checkout across invocations.
                String rev = sources.at("/rust/rev").asText();
                // xtask imports scripts from this checkout when checking crate boundaries.
                spec.environment("PYTHONDONTWRITEBYTECODE", "1");
                spec.environment("CARGO_TARGET_DIR", project.getLayout().getBuildDirectory()
                        .dir("recipe-cargo/" + rev).get().getAsFile().getAbsolutePath());
            }
            spec.commandLine(args);
        });
        verifyInputs(part);
    }

    private JsonNode merge(Part part, ObjectNode combined, Path output) throws IOException {
        Path report = part.output().resolve(RecipeArtifacts.REPORT);
        if (Files.isSymbolicLink(part.output()) || Files.isSymbolicLink(report)) throw fail("Unsafe builder output");
        JsonNode child = JSON.readTree(report.toFile());
        if (!RecipeOutput.validReport(child) || child.get("schemaVersion").intValue() != 2
                || !recipe.effectiveTag().equals(child.get("tag").asText())
                || !recipe.data().get("name").equals(child.at("/recipe/name"))
                || !RecipeRust.sha256(part.input()).equals(child.at("/recipe/sha256").asText())
                || child.path("components").size() != part.expected().size()) {
            throw fail("Incomplete or mismatched " + part.role() + " report");
        }
        if (!part.role().equals("functions")) {
            verifyModules(child, part.role());
            for (String field : List.of("modules", "moduleSources", "effectiveModules", "requestedModules", "coreVersion")) {
                if (child.has(field)) combined.set(field, child.get(field));
            }
        }
        int index = 0;
        for (JsonNode node : child.path("components")) {
            Expected want = part.expected().get(index++);
            ObjectNode component = (ObjectNode) node;
            Expected actual = new Expected(node.path("kind").asText(), node.path("name").asText(),
                    node.path("sdk").asText(), node.path("mode").asText(), node.at("/image/reference").asText(null));
            if (!want.equals(actual) || (want.image() != null && !"built".equals(node.at("/image/status").asText()))) {
                throw fail("Unexpected component for " + want.name() + " (" + want.sdk() + ")");
            }
            if (!node.path("source").isObject() || !node.path("files").isArray()) throw fail("Missing component evidence");
            if (want.kind().equals("service") && want.sdk().equals("dockerfile")
                    && sdkServiceDirectories.containsKey(want.name())) {
                if (sources == null || !sources.has("sdks")) throw fail("Missing BOM pin for sdks");
                checkPin(node.get("source"), sources.get("sdks"));
                RecipeCatalog.equal("SDK service directory", sdkServiceDirectories.get(want.name()),
                        node.at("/source/subdir").asText(""));
            } else if (part.local()) {
                ((ObjectNode) node.get("source")).put("local", true);
            } else {
                checkPin(node.get("source"), sources.get(part.role()));
            }
            if (part.role().equals("functions") && !want.sdk().equals("dockerfile")) {
                if (!node.path("sdkSource").isObject()) throw fail("Missing SDK evidence");
                if (sources != null && sources.has("sdks")) checkPin(node.get("sdkSource"), sources.get("sdks"));
            }
            copyFiles(part.output(), output, component, want);
            combined.withArray("components").add(component);
        }
        return child;
    }

    private void verifyModules(JsonNode child, String role) {
        List<String> requested = new ArrayList<>();
        for (JsonNode module : recipe.data().at("/controlPlane/modules")) {
            if (module.isTextual()) requested.add(module.asText());
            else requested.add(module.path("id").asText() + (role.equals("java") ? "@" : ""));
        }
        // Java qualifies external IDs with their origin, verified against moduleSources by validReport.
        List<String> actual = new ArrayList<>();
        for (JsonNode module : child.path("modules")) {
            String name = module.asText();
            int qualifier = name.indexOf('@');
            actual.add(qualifier < 0 ? name : name.substring(0, qualifier + 1));
        }
        if (!requested.stream().sorted().toList().equals(actual.stream().sorted().toList())) {
            throw fail("Unexpected " + role + " module selection");
        }
    }

    private void checkPin(JsonNode actual, JsonNode expected) {
        RecipeCatalog.equal("origin", RecipeCatalog.canonical(expected.path("git").asText()),
                RecipeCatalog.canonical(actual.path("origin").asText()));
        RecipeCatalog.equal("revision", expected.path("rev").asText(), actual.path("revision").asText());
        RecipeCatalog.equal("version", expected.path("version").asText(), actual.path("version").asText());
        // Pinned local mirrors are usable in development. Publication checks local evidence separately.
        if (actual.path("dirty").asBoolean(true) || !actual.path("local").isBoolean()) throw fail("Unverified checkout");
    }

    private void copyFiles(Path input, Path output, JsonNode component, Expected expected) throws IOException {
        String artifact = component.path("artifact").asText(null);
        JsonNode files = component.path("files");
        if (artifact == null) {
            if (!files.isEmpty()) throw fail("Unexpected files for an image-only component");
            return;
        }
        String prefix = switch (expected.kind()) {
            case "control-plane", "cli" -> expected.kind() + "/";
            default -> expected.kind() + "s/" + expected.sdk() + "/" + expected.name() + "/";
        };
        if (files.isEmpty() || !artifact.startsWith(prefix)) throw fail("Invalid artifact " + artifact);
        boolean binary = false, manifest = false;
        for (JsonNode file : files) {
            String name = file.path("path").asText();
            Path relative = Path.of(name);
            if (relative.isAbsolute() || !relative.normalize().equals(relative)
                    || !(artifact.endsWith("/") ? name.startsWith(artifact) : name.equals(artifact))) {
                throw fail("Unsafe artifact path " + name);
            }
            Path from = input.resolve(relative);
            if (!Files.isRegularFile(from) || !from.toRealPath().equals(input.toRealPath().resolve(relative))) {
                throw fail("Missing or linked artifact " + name);
            }
            Path to = output.resolve(relative);
            Files.createDirectories(to.getParent());
            Files.copy(from, to);
            String digest = RecipeRust.sha256(to);
            if (!digest.equals(file.path("sha256").asText())) throw fail("Artifact checksum mismatch for " + name);
            if (name.equals(component.at("/rust/manifest").asText())) manifest = true;
            if (name.equals(prefix + (expected.kind().equals("cli") ? "nanofaas" : RecipeRust.BINARY))) {
                binary = digest.equals(component.at("/rust/binarySha256").asText());
            }
        }
        if ("rust".equals(expected.mode()) && !(binary && manifest)) throw fail("Unverified Rust artifact");
    }

    private GradleException fail(String message) {
        return RecipeReader.failure(recipe.source(), message);
    }
}
