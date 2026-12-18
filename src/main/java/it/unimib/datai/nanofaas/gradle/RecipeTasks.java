package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.plugins.JavaApplication;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Resolves a recipe against the evaluated build and registers the recipe tasks on the root project.
 * One resolver feeds the catalog, the preview and the build, so they cannot disagree.
 */
final class RecipeTasks {

    private static final String GROUP = "distribution";
    private static final List<String> DOCKERFILE_SDKS = List.of("bash", "go", "javascript", "python", "rust");

    /** An implementation present in this checkout; {@code projectPath} is null for Dockerfile SDKs. */
    record Implementation(String name, String sdk, Path directory, String projectPath, List<String> modes) {
    }

    /**
     * One component of the resolved recipe; {@code kind} is control-plane, function or service. {@code task} is the
     * Gradle task producing a Java artifact, else null; {@code dockerfile} and {@code contextDir} (both relative to the
     * repository) are set for Dockerfile components; {@code image} is null when the component has no container.
     * {@code jvmArgs} is null when the recipe sets none; {@code mainClass} is set only for java-lite on the JVM;
     * {@code nativeOptions} is null unless the component is native.
     */
    record Target(String field, String kind, String name, String sdk, String mode, String task, Path dockerfile,
                  Path contextDir, String stagingDir, String image, List<String> jvmArgs, String mainClass,
                  RecipeBuildProperties.NativeOptions nativeOptions) {

        boolean controlPlane() {
            return kind.equals("control-plane");
        }

        boolean rustControlPlane() {
            return controlPlane() && "rust".equals(sdk);
        }

        boolean containerBuilt() {
            return nativeOptions != null && nativeOptions.builder().equals("container");
        }
    }

    private final Project root;
    private final RecipeReader.Document recipe;
    private final boolean cliOnly;
    private final boolean standalone;
    private final Map<String, RecipeCatalog.Resolved> selected = new HashMap<>();
    private List<Target> targets;

    private RecipeTasks(Project root, RecipeReader.Document recipe, boolean cliOnly, RecipeRole role) {
        this.root = root;
        this.recipe = recipe;
        this.cliOnly = cliOnly;
        this.standalone = role == RecipeRole.FUNCTIONS;
    }

    /** @param recipe the validated recipe, or null when {@code -Precipe} is absent (only the catalog works) */
    static void register(Project root, RecipeReader.Document recipe, RecipeRole role, boolean cliOnly) {
        RecipeTasks recipeTasks = new RecipeTasks(root, recipe, cliOnly, role);
        if (role == RecipeRole.PLATFORM) {
            registerPlatform(root, recipe);
            return;
        }
        if (role == RecipeRole.LEGACY || role == RecipeRole.FUNCTIONS) {
            root.getTasks().register("listRecipeFunctions", task -> {
                task.setGroup(GROUP);
                task.setDescription("Lists the function implementations a recipe can select.");
                task.doLast(ignored -> {
                    recipeTasks.catalog().forEach(RecipeTasks::printImplementation);
                    System.out.println("Services:");
                    recipeTasks.serviceCatalog().forEach(RecipeTasks::printImplementation);
                });
            });
        }
        root.getTasks().register("validateRecipe", task -> {
            task.setGroup(GROUP);
            task.setDescription("Validates -Precipe and previews modules, build tasks, artifacts and images.");
            task.doLast(ignored -> recipeTasks.printPreview());
        });
        root.getTasks().register("assembleRecipe", task -> {
            task.setGroup(GROUP);
            task.setDescription("Builds the -Precipe artifacts and images into build/recipes/<name>/; never pushes.");
            task.doFirst(ignored -> requireRecipe(recipe, "assembleRecipe"));
        });
        root.getTasks().register("publishRecipe", task -> {
            task.setGroup(GROUP);
            task.setDescription("Assembles the whole -Precipe, then pushes its images and records their digests.");
            task.doFirst(ignored -> requireRecipe(recipe, "publishRecipe"));
        });
        if (recipe != null) {
            root.getGradle().projectsEvaluated(ignored -> {
                recipeTasks.targets = recipeTasks.resolve();
                JavaSelection selection = JavaSelection.of(root);
                if (selection != null && selection.modules().values().stream().anyMatch(e -> e.source() != null)
                        && recipeTasks.targets.stream().anyMatch(t -> t.containerBuilt() && t.name().equals("control-plane"))) {
                    throw RecipeReader.failure(recipe.source(), "External Java modules require a host builder");
                }
                RecipeArtifacts.register(root, recipe, recipeTasks.targets, recipeTasks.modules(), recipeTasks.selected);
                if (selection != null && selection.core() != null) VerifyJavaModules.register(root, selection);
            });
        }
    }

    private static void registerPlatform(Project root, RecipeReader.Document recipe) {
        for (String name : List.of("validateRecipe", "assembleRecipe", "assembleRecipeCli", "publishRecipe")) {
            if (name.equals("assembleRecipeCli") && recipe != null && !recipe.data().has("controlPlane")) continue;
            root.getTasks().register(name, task -> {
                task.setGroup(GROUP);
                task.doLast(ignored -> {
                    requireRecipe(recipe, name);
                    new RecipePlatform(root, recipe, name.equals("assembleRecipeCli")).run(name, task.getTemporaryDir().toPath());
                });
            });
        }
    }

    static boolean localInputs(Project project, JsonNode data) {
        if (project.hasProperty("nanofaasSdksDir") || project.hasProperty("nanofaasRustDir")
                || project.hasProperty("nanofaasJavaDir") || project.hasProperty("nanofaasFunctionsDir")) return true;
        for (JsonNode module : data.at("/controlPlane/modules")) if (module.has("path")) return true;
        for (String key : List.of("functions", "services")) {
            for (JsonNode item : data.path(key)) {
                if (item.path("source").has("path") || item.path("sdkSource").has("path")) return true;
            }
        }
        return false;
    }

    /** Java implementations under {@code parentPath} depending on the SDK their directory name implies. */
    private List<Implementation> javaImplementations(Path rootDir, String parentPath, boolean servicesOnly) {
        List<Implementation> implementations = new ArrayList<>();
        for (Project project : root.getAllprojects()) {
            if (project.getParent() == null || !project.getParent().getPath().equals(parentPath)) {
                continue;
            }
            String sdk = javaSdkOf(project);
            boolean lite = "java-lite".equals(sdk);
            if (sdk == null || (servicesOnly && lite) || lite != project.getName().endsWith("-lite")
                    || !inside(rootDir, project.getProjectDir().toPath())) {
                continue;
            }
            Set<String> taskNames = project.getTasks().getNames();
            List<String> modes = Stream.of("jvm", "native").filter(mode -> taskNames.contains(taskName(sdk, mode))).toList();
            if (!modes.isEmpty()) {
                String name = lite ? project.getName().substring(0, project.getName().length() - "-lite".length())
                        : project.getName();
                implementations.add(new Implementation(name, sdk, relative(project.getProjectDir().toPath()),
                        project.getPath(), modes));
            }
        }
        return implementations;
    }

    /** Dockerfile implementations: {@code <parent>/<name>/Dockerfile}, listed under {@code sdk}. */
    private List<Implementation> dockerfileImplementations(Path rootDir, Path parent, String sdk) {
        List<Implementation> implementations = new ArrayList<>();
        if (!Files.isDirectory(parent)) {
            return implementations;
        }
        try (Stream<Path> directories = Files.list(parent)) {
            directories.filter(directory -> Files.isRegularFile(directory.resolve("Dockerfile")))
                    .filter(directory -> inside(rootDir, directory))
                    .forEach(directory -> implementations.add(new Implementation(directory.getFileName().toString(),
                            sdk, relative(directory), null, List.of("container"))));
        } catch (IOException exception) {
            throw new GradleException("Cannot list " + parent, exception);
        }
        return implementations;
    }

    List<Implementation> catalog() {
        if (standalone) return RecipeCatalog.list(root.getRootDir().toPath(), "function");
        Path rootDir = realPath(root.getRootDir().toPath());
        List<Implementation> implementations = new ArrayList<>(javaImplementations(rootDir, ":functions:java", false));
        for (String sdk : DOCKERFILE_SDKS) {
            implementations.addAll(dockerfileImplementations(rootDir, rootDir.resolve("functions").resolve(sdk), sdk));
        }
        implementations.sort(Comparator.comparing(Implementation::name).thenComparing(Implementation::sdk));
        return implementations;
    }

    /** Java services under services/java (on :sdks:java), and Dockerfile services under runtimes/. */
    List<Implementation> serviceCatalog() {
        if (standalone) return RecipeCatalog.list(root.getRootDir().toPath(), "service");
        Path rootDir = realPath(root.getRootDir().toPath());
        List<Implementation> implementations = new ArrayList<>(javaImplementations(rootDir, ":services:java", true));
        implementations.addAll(dockerfileImplementations(rootDir, rootDir.resolve("runtimes"), "dockerfile"));
        implementations.sort(Comparator.comparing(Implementation::name).thenComparing(Implementation::sdk));
        return implementations;
    }

    private List<Target> resolve() {
        JsonNode data = recipe.data();
        List<Target> resolved = new ArrayList<>();
        Set<String> images = new HashSet<>();

        String controlPlaneMode = data.at("/controlPlane/build/mode").asText();
        if (RecipeRust.selected(data)) {
            resolved.add(new Target("controlPlane", "control-plane", "control-plane", "rust", controlPlaneMode,
                    null, null, null, "control-plane/", image(data.path("controlPlane"), "controlPlane", images),
                    null, null, null));
        } else if (data.has("controlPlane") && !cliOnly) {
            Project controlPlane = root.findProject(":control-plane");
            if (controlPlane == null) {
                throw fail("controlPlane: project :control-plane is not available in this build");
            }
            if (!controlPlane.getTasks().getNames().contains(taskName("java", controlPlaneMode))) {
                throw fail("controlPlane.build.mode: the control plane does not support " + controlPlaneMode);
            }
            resolved.add(new Target("controlPlane", "control-plane", "control-plane", "java", controlPlaneMode,
                    controlPlane.getPath() + ":" + taskName("java", controlPlaneMode), null, null, "control-plane/",
                    image(data.path("controlPlane"), "controlPlane", images), jvmArgs(data.path("controlPlane")), null,
                    RecipeBuildProperties.effectiveNative(data.path("controlPlane"))));
        }

        if (!cliOnly && root.hasProperty("nanofaasSdksDir")) {
            for (String list : List.of("functions", "services")) {
                for (JsonNode item : data.path(list)) {
                    if (!standalone || !List.of("java", "java-lite").contains(item.path("sdk").asText())) {
                        throw fail("-PnanofaasSdksDir requires a standalone Java builder that verifies SDK substitution");
                    }
                }
            }
        }
        if (!cliOnly && !data.path("functions").isEmpty()) {
            resolveComponents(data.path("functions"), "functions", "function", standalone ? List.of() : catalog(), images, resolved);
        }
        if (!cliOnly && !data.path("services").isEmpty()) {
            resolveComponents(data.path("services"), "services", "service", standalone ? List.of() : serviceCatalog(), images, resolved);
        }
        // A CLI build can run alongside clean or tests on a different host from the server.
        root.getGradle().getTaskGraph().whenReady(graph -> {
            if (graph.hasTask(":assembleRecipeCli") && !graph.hasTask(":validateRecipe")
                    && !graph.hasTask(":stageRecipe") && !graph.hasTask(":assembleRecipe")) {
                return;
            }
            if (cliOnly) {
                throw fail("Request the full recipe task explicitly when combining it with assembleRecipeCli");
            }
            boolean needsImageBuilder = needsImageBuilder(graph.hasTask(":stageRecipe"),
                    graph.hasTask(":assembleRecipe"), graph.hasTask(":publishRecipe"));
            List<String> platforms = RecipeBuildx.platforms(data);
            for (Target target : resolved) {
                if (target.rustControlPlane() && !needsImageBuilder) {
                    continue;
                }
                String problem = hostProblem(System.getProperty("os.name"), target, recipe.declaredVersion());
                if (problem == null) {
                    problem = RecipeBuildx.platformProblem(System.getProperty("os.arch"), platforms, target);
                }
                if (problem != null) {
                    throw fail(target.field() + ".container.image: " + problem);
                }
            }
        });
        return List.copyOf(resolved);
    }

    static boolean needsImageBuilder(boolean stage, boolean assemble, boolean publish) {
        return stage || assemble || publish;
    }

    private void resolveComponents(JsonNode components, String list, String kind, List<Implementation> catalog,
                                   Set<String> images, List<Target> resolved) {
        Map<List<String>, Implementation> available = new HashMap<>();
        catalog.forEach(implementation -> available.put(List.of(implementation.name(), implementation.sdk()), implementation));
        Set<List<String>> declared = new HashSet<>();
        for (int index = 0; index < components.size(); index++) {
            JsonNode component = components.get(index);
            String field = list + "[" + index + "]";
            String name = component.get("name").asText();
            String sdk = component.get("sdk").asText();
            if (!declared.add(List.of(name, sdk))) {
                throw fail(field + ": " + name + " (" + sdk + ") is already declared");
            }
            Implementation implementation;
            if (standalone) {
                JsonNode pins = root.hasProperty("nanofaasBom")
                        ? RecipePlatform.sources(root.file(root.property("nanofaasBom")).toPath().getParent()) : null;
                Path override = root.hasProperty("nanofaasSdksDir") ? root.file(root.property("nanofaasSdksDir")).toPath() : null;
                var entry = RecipeCatalog.resolve(root.getRootDir().toPath(), component, recipe.source(), kind, pins,
                        override, root.hasProperty("nanofaasFunctionsDir")
                                ? root.file(root.property("nanofaasFunctionsDir")).toPath() : null);
                selected.put(field, entry);
                implementation = entry.implementation();
            } else {
                if (component.has("source") || component.has("sdkSource") || component.has("sdkEntry")) {
                    throw fail("Explicit component sources require the functions or platform role");
                }
                implementation = available.get(List.of(name, sdk));
            }
            if (implementation == null) {
                throw fail(field + ": " + sdk + " implementation of " + name + " is not available");
            }
            boolean java = sdk.equals("java") || sdk.equals("java-lite");
            String mode = java ? component.at("/build/mode").asText() : "container";
            if (!implementation.modes().contains(mode)) {
                throw fail(field + ".build.mode: " + sdk + " implementation of " + name + " does not support " + mode);
            }
            // Dockerfile functions copy repository paths (sdks/, runtimes/watchdog); a Dockerfile service is self-contained.
            Path contextDir = java ? null : standalone || kind.equals("service") ? implementation.directory() : Path.of("");
            resolved.add(new Target(field, kind, name, sdk, mode,
                    java && !standalone ? implementation.projectPath() + ":" + taskName(sdk, mode) : null,
                    java ? null : implementation.directory().resolve("Dockerfile"), contextDir,
                    java ? list + "/" + sdk + "/" + name + "/" : null,
                    image(component, field, images), jvmArgs(component),
                    !standalone && sdk.equals("java-lite") && mode.equals("jvm") ? mainClass(field, implementation) : null,
                    RecipeBuildProperties.effectiveNative(component)));
            if (standalone && java) {
                RecipeJavaBuilder.validate(resolved.getLast(), implementation.directory());
                if (resolved.getLast().containerBuilt()) RecipeJavaContainer.validateSdk(selected.get(field));
            }
        }
    }

    /** GraalVM cannot cross-compile: a host-built executable is copied as-is into a Linux image. The container builder is Linux. */
    static String hostProblem(String osName, Target target, int declaredVersion) {
        if (target.rustControlPlane()) {
            return target.image() != null && !osName.startsWith("Linux")
                    ? "a Rust control-plane image needs a Linux build host" : null;
        }
        if (osName.startsWith("Linux") || !target.mode().equals("native") || target.image() == null || target.containerBuilt()) {
            return null;
        }
        return "a native image needs a Linux host, but the executable would be compiled on " + osName
                + (declaredVersion >= 2 ? "; use build.builder: container"
                        : " (build.builder: container needs schemaVersion: 2)");
    }

    private static List<String> jvmArgs(JsonNode component) {
        JsonNode args = component.path("jvm").path("args");
        if (args.isMissingNode()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        args.forEach(arg -> values.add(arg.asText()));
        return List.copyOf(values);
    }

    private String mainClass(String field, Implementation implementation) {
        JavaApplication application = root.project(implementation.projectPath()).getExtensions()
                .findByType(JavaApplication.class);
        if (application == null || !application.getMainClass().isPresent()) {
            throw fail(field + ": " + implementation.projectPath() + " declares no application mainClass");
        }
        return application.getMainClass().get();
    }

    private String image(JsonNode component, String field, Set<String> images) {
        JsonNode image = component.path("container").path("image");
        if (image.isMissingNode()) {
            return null;
        }
        JsonNode registry = recipe.data().path("registry");
        String repository = registry.isMissingNode()
                ? "nanofaas/" + recipe.data().get("name").asText() : registry.get("repository").asText();
        String reference = repository + "/" + image.asText() + ":" + recipe.effectiveTag();
        if (!images.add(reference)) {
            throw fail(field + ".container.image: image " + reference + " is already used");
        }
        return reference;
    }

    @SuppressWarnings("unchecked")
    private List<String> modules() {
        if (RecipeRust.selected(recipe.data())) {
            List<String> requested = new ArrayList<>();
            recipe.data().at("/controlPlane/modules").forEach(node -> requested.add(
                    node.isTextual() ? node.asText() : node.path("id").asText()));
            return requested.stream().sorted().toList();
        }
        return (List<String>) root.getGradle().getExtensions().getExtraProperties()
                .get(ControlPlaneModulesPlugin.SELECTED_EXTRA_PROPERTY);
    }

    static void requireRecipe(RecipeReader.Document recipe, String taskName) {
        if (recipe == null) {
            throw new GradleException(taskName + " requires -Precipe=<file>");
        }
    }

    private void printPreview() {
        requireRecipe(recipe, "validateRecipe");
        JavaSelection selection = JavaSelection.of(root);
        List<String> modules = selection == null ? modules() : selection.identities();
        System.out.println("Recipe " + recipe.data().get("name").asText() + ": " + recipe.source()
                + " (sha256 " + recipe.sourceSha256() + ")");
        System.out.println("Tag: " + recipe.effectiveTag());
        if (recipe.data().has("controlPlane")) {
            System.out.println("Control-plane modules: " + (modules.isEmpty() ? "(core only)" : String.join(", ", modules)));
        }
        if (recipe.data().path("cli").isObject()) {
            String builder = RecipeRust.selected(recipe.data()) ? "cargo xtask recipe cli" : ":nanofaas-cli:distZip";
            System.out.println("CLI artifact: " + builder + " (included in full assembly)");
        }
        List<String> platforms = RecipeBuildx.platforms(recipe.data());
        String buildx = platforms == null ? "" : " (docker buildx build --platform " + String.join(",", platforms)
                + ", provenance: " + (RecipeBuildx.provenance(recipe.data()) ? "max" : "off") + ")";
        for (Target target : targets) {
            String handler = String.join(" ", RecipeArtifacts.handlerArguments(selected.get(target.field())));
            String build = target.rustControlPlane()
                    ? "cargo xtask build (" + recipe.data().at("/controlPlane/build/profile").asText("release") + ")"
                    : target.containerBuilt() && target.task() == null
                    ? "standalone native container (" + target.nativeOptions().distribution() + ", "
                            + (platforms == null || target.image() == null ? RecipeContainerBuild.TARGET : RecipeBuildx.NATIVE_TARGET) + ")"
                    : platforms != null && target.containerBuilt() && target.image() != null
                    ? "docker buildx build -f " + RecipeContainerBuild.DOCKERFILE + " --target " + RecipeBuildx.NATIVE_TARGET
                            + " (container builder, " + target.nativeOptions().distribution() + ")"
                    : target.containerBuilt()
                    ? "docker build -f " + RecipeContainerBuild.DOCKERFILE + " --target " + RecipeContainerBuild.TARGET
                            + " (container builder, " + target.nativeOptions().distribution() + ")"
                    : target.task() != null ? target.task()
                    : target.dockerfile() == null ? "./gradlew " + taskName(target.sdk(), target.mode())
                    : "docker build " + (handler.isEmpty() ? "" : handler + " ") + "-f " + slash(target.dockerfile()) + " "
                            + (target.contextDir().toString().isEmpty() ? "." : slash(target.contextDir()));
            System.out.printf("  %-20s %-11s %-10s %s%s%s%n", target.name(), target.sdk(), target.mode(), build,
                    target.stagingDir() == null ? "" : " -> " + target.stagingDir(),
                    target.image() == null ? "" : "  image " + target.image() + buildx);
        }
    }

    private static String javaSdkOf(Project project) {
        Configuration implementation = project.getConfigurations().findByName("implementation");
        if (implementation == null) {
            return null;
        }
        Set<String> paths = implementation.getDependencies().withType(ProjectDependency.class).stream()
                .map(ProjectDependency::getPath).collect(Collectors.toSet());
        return paths.contains(":sdks:java-lite") ? "java-lite" : paths.contains(":sdks:java") ? "java" : null;
    }

    static String taskName(String sdk, String mode) {
        if (mode.equals("native")) {
            return "nativeCompile";
        }
        return sdk.equals("java-lite") ? "installDist" : "bootJar";
    }

    private static boolean inside(Path rootDir, Path directory) {
        Path real = realPath(directory);
        return real != null && real.startsWith(rootDir);
    }

    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException exception) {
            return null;
        }
    }

    private Path relative(Path directory) {
        return realPath(root.getRootDir().toPath()).relativize(realPath(directory));
    }

    private static void printImplementation(Implementation implementation) {
        System.out.printf("%-24s %-11s %-44s %s%n", implementation.name(), implementation.sdk(),
                slash(implementation.directory()), String.join(", ", implementation.modes()));
    }

    private static String slash(Path path) {
        return path.toString().replace('\\', '/');
    }

    private GradleException fail(String message) {
        return RecipeReader.failure(recipe.source(), message);
    }
}
