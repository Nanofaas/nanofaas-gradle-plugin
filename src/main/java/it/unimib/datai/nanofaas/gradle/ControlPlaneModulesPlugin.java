package it.unimib.datai.nanofaas.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.file.Directory;
import org.gradle.api.initialization.Settings;
import org.gradle.api.logging.Logging;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.language.jvm.tasks.ProcessResources;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

public final class ControlPlaneModulesPlugin implements Plugin<Settings> {

    private static final String SELECTOR_PROPERTY = "controlPlaneModules";
    private static final String RECIPE_PROPERTY = "recipe";
    private static final String RECIPE_TAG_PROPERTY = "recipeTag";
    private static final String BUILD_TYPE_PROPERTY = "nanofaasBuildType";
    static final String SELECTED_EXTRA_PROPERTY = "nanofaasSelectedControlPlaneModules";
    private static final String NATIVE_BUILD_EXTRA_PROPERTY = "nanofaasNativeBuildRequested";
    private static final String MODULE_PROJECT_PREFIX = ":control-plane-modules:";
    private static final String DESCRIPTOR_FILE = "module.properties";
    /** Gradle outputs and source/fixture trees: never module roots, even below a container directory. */
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of("build", "src");
    private static final Pattern MODULE_ID = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Set<String> RESERVED_SELECTORS = Set.of("none", "all");

    @Override
    public void apply(Settings settings) {
        Path modulesRoot = settings.getSettingsDir().toPath().resolve("platform/modules");
        RecipeRole role = RecipeRole.of(settings);
        RecipeReader.Document recipe = readRecipe(settings, role);
        if (recipe == null && (role == RecipeRole.SDKS || role == RecipeRole.RUST
                && settings.getStartParameter().getProjectProperties().containsKey(RECIPE_PROPERTY))) {
            return;
        }
        boolean cliOnly = RecipeRole.cliOnly(settings);
        if (recipe != null) role.requireSupported(recipe, cliOnly);
        Map<String, Path> moduleDirectories = new TreeMap<>();
        JavaSelection selection = recipe == null || !role.ownsJavaModules() || !recipe.data().has("controlPlane")
                || RecipeRust.selected(recipe.data()) ? null : JavaSelection.resolve(settings, recipe, modulesRoot);
        List<ModuleDescriptor> descriptors;
        if (recipe == null) {
            descriptors = role.ownsJavaModules() ? discover(settings, modulesRoot, moduleDirectories) : List.of();
        } else {
            if (selection != null) {
                selection.modules().forEach((key, module) -> moduleDirectories.put(key, module.root()));
            }
            if (role.ownsJavaModules()) includeModules(settings, modulesRoot, moduleDirectories);
            descriptors = List.of();
        }
        Set<String> moduleProjectPaths = moduleDirectories.keySet().stream()
                .map(id -> MODULE_PROJECT_PREFIX + id).collect(java.util.stream.Collectors.toSet());
        List<String> selected;
        boolean nativeBuild;
        if (recipe == null) {
            selected = role.ownsJavaModules() ? select(settings, descriptors) : List.of();
            new ModuleConstraintResolver().validate(descriptors, selected);
            nativeBuild = isNativeBuildRequested(settings);
        } else {
            RecipeBuildProperties.rejectOwnedFlags(recipe.source(),
                    settings.getStartParameter().getProjectProperties().keySet());
            selected = selectFromRecipe(settings, recipe, selection);
            if (selection != null && !cliOnly) {
                RecipeBuildProperties.requireBuildMetadata(recipe.source(), recipe.data(), selected);
            }
            nativeBuild = recipe.data().has("controlPlane") && role.ownsJavaModules() && recipeNativeBuild(settings, recipe);
        }
        Map<String, Map<String, String>> projectProperties =
                recipe == null || role == RecipeRole.PLATFORM ? Map.of() : RecipeBuildProperties.byProject(recipe.data());
        Path aotConfig = selection == null || cliOnly ? null : writeAotConfig(settings, recipe);
        settings.getGradle().beforeProject(project -> {
            // Before the build script runs: the scripts read these through project.findProperty,
            // exactly as they read the corresponding -P flags without a recipe.
            projectProperties.getOrDefault(project.getPath(), Map.of())
                    .forEach(project.getExtensions().getExtraProperties()::set);
            if (aotConfig != null && project.getPath().equals(RecipeBuildProperties.CONTROL_PLANE)) {
                project.getExtensions().getExtraProperties()
                        .set(RecipeBuildProperties.AOT_CONFIG_PROPERTY, aotConfig.toString());
            }
            if (project.getParent() == null) {
                RecipeTasks.register(project, recipe, role, cliOnly);
                if (selection != null) {
                    project.getExtensions().getExtraProperties().set(JavaSelection.EXTRA, selection);
                }
            }
            if (selection != null) {
                selection.configureProject(project);
            }
            if (moduleProjectPaths.contains(project.getPath())) {
                project.getPluginManager().apply(ControlPlaneModuleProjectPlugin.class);
            }
            if (role.ownsJavaModules() && project.getPath().equals(":control-plane")) {
                configureOpenApiComposition(project, moduleDirectories, selected);
            }
        });
        settings.getGradle().getExtensions().getExtraProperties()
                .set(SELECTED_EXTRA_PROPERTY, List.copyOf(selected));
        settings.getGradle().getExtensions().getExtraProperties()
                .set(NATIVE_BUILD_EXTRA_PROPERTY, nativeBuild);
    }

    /**
     * Writes a native control plane's configuration now, when path and content are known, for processAot, which
     * runs long after; null when there is none. Under .gradle/, not build/: `clean` in the same invocation would
     * delete it in between. Rewritten on every invocation: harmless.
     */
    private static Path writeAotConfig(Settings settings, RecipeReader.Document recipe) {
        String yaml = RecipeBuildProperties.aotConfig(recipe.data());
        if (yaml == null) {
            return null;
        }
        Path file = settings.getSettingsDir().toPath().resolve(".gradle/recipe-aot")
                .resolve(recipe.data().get("name").asText()).resolve("control-plane.yaml");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, yaml);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return file;
    }

    private static RecipeReader.Document readRecipe(Settings settings, RecipeRole role) {
        Map<String, String> properties = settings.getStartParameter().getProjectProperties();
        String file = properties.get(RECIPE_PROPERTY);
        String tag = properties.get(RECIPE_TAG_PROPERTY);
        if (file == null) {
            if (tag != null) {
                throw failure("-PrecipeTag requires -Precipe=<file>");
            }
            return null;
        }
        Path path = settings.getSettingsDir().toPath().resolve(file).normalize();
        return new RecipeReader().read(path, tag, role == RecipeRole.RUST);
    }

    /** With a recipe, its module list is the only composition source: no selector, no environment. */
    private static List<String> selectFromRecipe(Settings settings, RecipeReader.Document recipe,
                                                 JavaSelection selection) {
        if (settings.getStartParameter().getProjectProperties().containsKey(SELECTOR_PROPERTY)) {
            throw RecipeReader.failure(recipe.source(), "-PcontrolPlaneModules cannot be combined with -Precipe;"
                    + " the recipe's controlPlane.modules selects the modules");
        }
        // A Rust recipe has no Java control-plane modules. The recipe task hands the
        // declared list to xtask for validation and keeps it in the distribution report.
        return selection == null ? List.of() : List.copyOf(selection.modules().keySet());
    }

    /**
     * With a recipe the control plane's declared mode decides AOT, not the task names: assembleRecipe contains no
     * native task name, and a native function must not turn a JVM control plane native.
     */
    private static boolean recipeNativeBuild(Settings settings, RecipeReader.Document recipe) {
        String mode = recipe.data().at("/controlPlane/build/mode").asText();
        String buildType = settings.getStartParameter().getProjectProperties().get(BUILD_TYPE_PROPERTY);
        if (buildType != null && !buildType.equals(mode)) {
            throw RecipeReader.failure(recipe.source(), "-P" + BUILD_TYPE_PROPERTY + "=" + buildType
                    + " contradicts controlPlane.build.mode " + mode);
        }
        if (!mode.equals("native") && isNativeBuildRequested(settings)) {
            throw RecipeReader.failure(recipe.source(), "native tasks " + settings.getStartParameter().getTaskNames()
                    + " requested, but the recipe declares a " + mode + " control plane; build it with assembleRecipe");
        }
        return mode.equals("native");
    }

    /**
     * Whether the invocation targets a native build. Resolved once here because both
     * {@code :control-plane} (to gate Spring AOT) and the build-metadata module (to default
     * the recorded build type) need the same answer, and two copies of the heuristic would
     * drift apart the day the native task names change.
     */
    private static boolean isNativeBuildRequested(Settings settings) {
        return settings.getStartParameter().getTaskNames().stream()
                .map(name -> name.toLowerCase(java.util.Locale.ROOT))
                .anyMatch(name -> name.contains("nativecompile") || name.contains("nativetest"));
    }

    private static void configureOpenApiComposition(Project project, Map<String, Path> moduleDirectories,
                                                    List<String> selected) {
        Map<File, String> owners = new LinkedHashMap<>();
        for (String moduleId : selected) {
            File fragment = moduleDirectories.get(moduleId).resolve("openapi.yaml").toFile();
            if (fragment.isFile()) {
                owners.put(fragment, moduleId);
            }
        }

        Provider<Directory> generatedDir = project.getLayout().getBuildDirectory().dir("generated/openapi");
        TaskProvider<ComposeOpenApiTask> composeTask = project.getTasks().register(
                "composeControlPlaneOpenApi", ComposeOpenApiTask.class, task -> {
                    task.getCoreDocument().set(project.getRootProject().file("openapi/core.yaml"));
                    task.getFragments().setFrom(owners.keySet());
                    task.getModuleIds().set(owners.values());
                    task.getDiscoveredOwners().set(owners);
                    task.getOutputFile().set(generatedDir.map(dir -> dir.file("META-INF/resources/openapi.yaml")));
                });

        project.getPluginManager().withPlugin("java", ignored ->
                project.getTasks().named("processResources", ProcessResources.class, task -> {
                    task.dependsOn(composeTask);
                    task.from(generatedDir);
                }));
    }

    /**
     * Finds every {@code module.properties} beside a build file under {@code platform/modules}, at any depth.
     * Directories without a build file (such as {@code deployment-provider/}) are containers and are searched;
     * a directory with a build file is a project and its subdirectories ({@code api/}, {@code src/}, ...) are not.
     * Symbolic links, hidden directories, {@code build/} and {@code src/} are skipped. Each module is included as
     * {@code :control-plane-modules:<id>} with its real directory; {@code directories} receives ID to directory.
     */
    private static List<ModuleDescriptor> discover(Settings settings, Path modulesRoot, Map<String, Path> directories) {
        if (!Files.isDirectory(modulesRoot, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }

        Map<String, ModuleDescriptor> descriptors = new TreeMap<>();
        try {
            Files.walkFileTree(modulesRoot, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    if (directory.equals(modulesRoot)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = directory.getFileName().toString();
                    if (name.startsWith(".") || SKIPPED_DIRECTORIES.contains(name)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    boolean project = isGradleProject(directory);
                    Path descriptorPath = directory.resolve(DESCRIPTOR_FILE);
                    if (Files.isRegularFile(descriptorPath, LinkOption.NOFOLLOW_LINKS)) {
                        if (!project) {
                            throw failure("Module descriptor " + relative(settings, descriptorPath)
                                    + " has no build.gradle or build.gradle.kts beside it");
                        }
                        ModuleDescriptor descriptor = readDescriptor(settings, descriptorPath);
                        Path previous = directories.putIfAbsent(descriptor.id(), directory);
                        if (previous != null) {
                            throw failure("Duplicate control-plane module id '" + descriptor.id() + "' in "
                                    + relative(settings, previous) + " and " + relative(settings, directory));
                        }
                        descriptors.put(descriptor.id(), descriptor);
                    }
                    return project ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException exception) {
            throw failure("Cannot discover control-plane modules under " + modulesRoot, exception);
        }

        includeModules(settings, modulesRoot, directories);
        return List.copyOf(descriptors.values());
    }

    private static void includeModules(Settings settings, Path modulesRoot, Map<String, Path> directories) {
        if (directories.isEmpty() && !Files.isDirectory(modulesRoot)) {
            return;
        }
        settings.include(":control-plane-modules");
        settings.project(":control-plane-modules").setProjectDir(modulesRoot.toFile());
        directories.forEach((id, directory) -> {
            settings.include(MODULE_PROJECT_PREFIX + id);
            var module = settings.project(MODULE_PROJECT_PREFIX + id);
            module.setProjectDir(directory.toFile());
            if (Files.isSymbolicLink(directory.resolve("build.gradle"))) {
                // Gradle would prefer the linked Groovy script over the regular Kotlin script.
                module.setBuildFileName("build.gradle.kts");
            }
        });
    }

    private static ModuleDescriptor readDescriptor(Settings settings, Path descriptorPath) {
        ModuleDescriptor descriptor;
        try {
            descriptor = new ModuleDescriptorReader().read(descriptorPath);
        } catch (IllegalArgumentException exception) {
            throw failure("Cannot load control-plane module descriptor " + relative(settings, descriptorPath)
                    + ": " + exception.getMessage(), exception);
        }
        if (!MODULE_ID.matcher(descriptor.id()).matches() || RESERVED_SELECTORS.contains(descriptor.id())) {
            throw failure("Cannot load control-plane module descriptor " + relative(settings, descriptorPath)
                    + ": id '" + descriptor.id() + "' is not a single module identifier");
        }
        return descriptor;
    }

    private static Path relative(Settings settings, Path path) {
        return settings.getSettingsDir().toPath().relativize(path);
    }

    private static boolean isGradleProject(Path directory) {
        return Files.isRegularFile(directory.resolve("build.gradle"), LinkOption.NOFOLLOW_LINKS)
                || Files.isRegularFile(directory.resolve("build.gradle.kts"), LinkOption.NOFOLLOW_LINKS);
    }

    private static List<String> select(Settings settings, List<ModuleDescriptor> descriptors) {
        Set<String> available = descriptors.stream().map(ModuleDescriptor::id).collect(java.util.stream.Collectors.toSet());
        String raw = settings.getStartParameter().getProjectProperties().get(SELECTOR_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("NANOFAAS_CONTROL_PLANE_MODULES");
        }

        LinkedHashSet<String> requested = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            descriptors.stream().filter(ModuleDescriptor::defaultEnabled)
                    .map(ModuleDescriptor::id).forEach(requested::add);
        } else {
            for (String value : raw.split(",", -1)) {
                String id = value.trim();
                if (!id.isEmpty()) {
                    if (!requested.add(id)) {
                        throw failure("Duplicate control-plane module '" + id + "'");
                    }
                }
            }
            if (requested.contains("none")) {
                if (requested.size() != 1) {
                    throw failure("Module selector 'none' cannot be combined with other values");
                }
                requested.clear();
            }
            if (requested.contains("all")) {
                if (requested.size() != 1) {
                    throw failure("Module selector 'all' cannot be combined with other values");
                }
                requested.clear();
                requested.addAll(selectAll(descriptors));
            }
        }

        List<String> unknown = requested.stream().filter(id -> !available.contains(id)).sorted().toList();
        if (!unknown.isEmpty()) {
            throw failure("Unknown control-plane module(s): " + unknown);
        }
        return requested.stream().sorted().toList();
    }

    private static List<String> selectAll(List<ModuleDescriptor> descriptors) {
        List<ModuleDescriptor> defaults = descriptors.stream().filter(ModuleDescriptor::defaultEnabled).toList();
        validateEqualPriorityConflicts(defaults);

        List<ModuleDescriptor> candidates = new ArrayList<>();
        for (ModuleDescriptor descriptor : descriptors.stream().filter(descriptor -> !descriptor.defaultEnabled()).toList()) {
            ModuleDescriptor conflictingDefault = defaults.stream().filter(candidate -> conflicts(descriptor, candidate))
                    .findFirst().orElse(null);
            if (conflictingDefault != null) {
                Logging.getLogger(ControlPlaneModulesPlugin.class).lifecycle("Skipping control-plane module '{}': "
                                + "conflicts with default-enabled module '{}'",
                        descriptor.id(), conflictingDefault.id());
            } else {
                candidates.add(descriptor);
            }
        }
        validateEqualPriorityConflicts(candidates);
        return java.util.stream.Stream.concat(defaults.stream(), candidates.stream()).map(ModuleDescriptor::id).toList();
    }

    private static void validateEqualPriorityConflicts(List<ModuleDescriptor> descriptors) {
        // ponytail: module counts are tiny; replace the pair scan only if that changes materially.
        for (int leftIndex = 0; leftIndex < descriptors.size(); leftIndex++) {
            ModuleDescriptor left = descriptors.get(leftIndex);
            for (int rightIndex = leftIndex + 1; rightIndex < descriptors.size(); rightIndex++) {
                ModuleDescriptor right = descriptors.get(rightIndex);
                if (conflicts(left, right)) {
                    throw failure("Invalid module constraints: modules '" + left.id()
                            + "' and '" + right.id() + "' conflict with equal defaultEnabled priority");
                }
            }
        }
    }

    private static boolean conflicts(ModuleDescriptor left, ModuleDescriptor right) {
        return left.conflicts().contains(right.id()) || right.conflicts().contains(left.id());
    }

    private static GradleException failure(String message) {
        return new GradleException(message);
    }

    private static GradleException failure(String message, Exception cause) {
        return new GradleException(message, cause);
    }
}
