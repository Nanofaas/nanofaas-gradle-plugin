package it.unimib.datai.nanofaas.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.Task;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.testing.Test;
import org.gradle.api.tasks.testing.TestDescriptor;
import org.gradle.api.tasks.testing.TestListener;
import org.gradle.api.tasks.testing.TestResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Verify the actual project graph and the tests executed in this invocation. */
final class VerifyJavaModules {
    private VerifyJavaModules() {}

    static void register(Project root, JavaSelection selection) {
        Map<String, Set<String>> sources = new HashMap<>();
        Map<String, String> fingerprints = new HashMap<>();
        List<String> projects = new ArrayList<>(List.of(":control-plane"));
        for (String name : List.of(":protocol", ":execution-runtime", ":execution-runtime-api", ":core-services",
                ":core-api", ":http-api", ":metrics", ":metrics-api", ":deployment-provider-api")) {
            if (root.findProject(name) != null) projects.add(name);
        }
        selection.modules().forEach((key, module) -> {
            Path dir = module.root();
            String server = JavaSelection.PREFIX + key;
            String api = JavaSelection.apiPath(key);
            String expected = module.source() == null ? selection.core() : module.source().version();
            for (String name : List.of(server, api)) {
                if (root.findProject(name) == null) throw new GradleException(module.id() + ": missing project " + name);
                if (!expected.equals(root.project(name).getVersion().toString())) {
                    throw new GradleException(name + ": expected version " + expected);
                }
                projects.add(name);
            }
            if (module.descriptor().cli() != Files.isRegularFile(dir.resolve("cli.properties"))) {
                throw new GradleException(module.id() + ": cli must agree with cli.properties");
            }
            if (module.descriptor().cli()) {
                sources.put(key + ":cli", classes(dir.resolve("cli/src/main/java")));
                sources.put(key, classes(dir.resolve("cli/src/test/java")));
            } else if (Files.exists(dir.resolve("cli/src"))) {
                throw new GradleException(module.id() + ": cli=false forbids CLI sources");
            }
            if (!Files.isRegularFile(dir.resolve("api/build.gradle")) && !Files.isRegularFile(dir.resolve("api/build.gradle.kts"))) {
                throw new GradleException(module.id() + ": missing API build");
            }
            sources.put(server + ":main", classes(dir.resolve("src/main/java")));
            sources.put(server, classes(dir.resolve("tests/java")));
            sources.put(api, classes(dir.resolve("api/src/test/java")));
            if (module.source() != null) fingerprints.put(key, JavaModuleSource.contentHash(dir));
        });

        var cli = root.getTasks().register("verifyRecipeCli", task -> {
            task.setGroup("verification");
            task.setDescription("Check the selected Java CLI contributions and their tests.");
            task.dependsOn(":nanofaas-cli:verifyCliCommands");
            Project client = root.project(":nanofaas-cli");
            PassedTests passed = observe(task, client);
            task.doLast(ignored -> {
                passed.require(client.getPath(), null);
                selection.modules().forEach((key, module) -> {
                    if (!module.descriptor().cli()) return;
                    requireCompiled(client, sources.get(key + ":cli"));
                    passed.require(module.identity() + " CLI", sources.get(key));
                });
            });
        });
        var verify = root.getTasks().register("verifyRecipeModules", task -> {
            task.setGroup("verification");
            task.setDescription("Check the selected Java contracts, implementations, CLI and actual runtime graph.");
            requireVerification(task, cli);
            for (String name : List.of(":verifyModuleContracts", ":execution-runtime:verifyNoForbiddenDependencies")) {
                if (root.getTasks().findByPath(name) != null) task.dependsOn(name);
            }
            Map<String, PassedTests> results = new HashMap<>();
            for (String path : projects) results.put(path, observe(task, root.project(path)));
            task.doLast(ignored -> {
                results.forEach((path, tests) -> tests.require(path, sources.get(path)));
                selection.modules().forEach((key, module) -> {
                    String server = JavaSelection.PREFIX + key;
                    requireCompiled(root.project(server), sources.get(server + ":main"));
                    if (module.source() != null && !fingerprints.get(key).equals(JavaModuleSource.contentHash(module.root()))) {
                        throw new GradleException(module.identity() + " changed during verification");
                    }
                });
                checkGraph(root, selection);
            });
        });
        root.getTasks().named("assembleRecipeCli").configure(task -> requireVerification(task, cli));
        for (String target : List.of("stageRecipe", "assembleRecipe")) {
            root.getTasks().named(target).configure(task -> requireVerification(task, verify));
        }
    }

    private static PassedTests observe(Task task, Project project) {
        Test test = project.getTasks().named("test", Test.class).get();
        PassedTests passed = new PassedTests();
        test.addTestListener(passed);
        test.getOutputs().upToDateWhen(ignored -> false);
        test.getOutputs().doNotCacheIf("Recipe verification requires test execution", ignored -> true);
        task.dependsOn(test);
        return passed;
    }

    private static void requireVerification(Task task, TaskProvider<Task> prerequisite) {
        task.dependsOn(prerequisite);
        task.doFirst(ignored -> {
            if (!prerequisite.get().getState().getDidWork()) {
                throw new GradleException("Required task " + prerequisite.getName() + " did not run");
            }
        });
    }

    private static void requireCompiled(Project project, Set<String> names) {
        var dirs = project.getExtensions().getByType(SourceSetContainer.class)
                .getByName("main").getOutput().getClassesDirs().getFiles();
        if (names.stream().noneMatch(name -> dirs.stream().anyMatch(dir ->
                Files.isRegularFile(dir.toPath().resolve(name.replace('.', '/') + ".class"))))) {
            throw new GradleException(project.getPath() + ": no compiled production classes for " + names);
        }
    }

    private static void checkGraph(Project root, JavaSelection selection) {
        Set<String> actual = new HashSet<>();
        for (var artifact : root.project(":control-plane").getConfigurations().getByName("runtimeClasspath")
                .getIncoming().getArtifacts().getArtifacts()) {
            if (artifact.getId().getComponentIdentifier() instanceof ProjectComponentIdentifier project
                    && project.getProjectPath().startsWith(JavaSelection.PREFIX)) {
                actual.add(project.getProjectPath().substring(JavaSelection.PREFIX.length()));
            }
        }
        if (!actual.equals(selection.modules().keySet())) {
            throw new GradleException("Expected Java modules " + selection.modules().keySet() + ", resolved " + actual);
        }
    }

    private static Set<String> classes(Path dir) {
        Set<String> names = new HashSet<>();
        try (var files = Files.walk(dir)) {
            files.filter(f -> Files.isRegularFile(f) && f.toString().endsWith(".java"))
                    .map(f -> dir.relativize(f).toString().replace(java.io.File.separatorChar, '.'))
                    .filter(name -> !name.endsWith("package-info.java") && !name.endsWith("module-info.java"))
                    .forEach(name -> names.add(name.substring(0, name.length() - 5)));
        } catch (IOException e) {
            throw new GradleException("Missing or unreadable Java module section " + dir, e);
        }
        if (names.isEmpty()) throw new GradleException("No Java sources in " + dir);
        return names;
    }

    private static final class PassedTests implements TestListener {
        private final Set<String> classes = ConcurrentHashMap.newKeySet();

        @Override public void beforeSuite(TestDescriptor suite) {}
        @Override public void afterSuite(TestDescriptor suite, TestResult result) {}
        @Override public void beforeTest(TestDescriptor test) {}
        @Override public void afterTest(TestDescriptor test, TestResult result) {
            if (result.getResultType() == TestResult.ResultType.SUCCESS && test.getClassName() != null) {
                classes.add(test.getClassName().split("\\$", 2)[0]);
            }
        }

        void require(String label, Set<String> owners) {
            if (classes.isEmpty() || (owners != null && classes.stream().noneMatch(owners::contains))) {
                throw new GradleException(label + ": no successful module-owned tests executed");
            }
        }
    }
}
