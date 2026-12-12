package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.initialization.Settings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Only recipe entries are resolved. Project names never contain a URL or system path. */
record JavaSelection(Map<String, Entry> modules, String core) {
    static final String EXTRA = "nanofaasJavaSelection";
    static final String PREFIX = ":control-plane-modules:";
    private static final Pattern COMPARISON = Pattern.compile("(>=|<=|>|<|=)?\\s*([0-9]+\\.[0-9]+\\.[0-9]+)");

    record Entry(String id, Path root, ModuleDescriptor descriptor, JavaModuleSource source) {
        String identity() {
            return source == null ? id : source.identity();
        }
    }

    static JavaSelection resolve(Settings settings, RecipeReader.Document recipe, Path modulesRoot) {
        String core = settings.getProviders().gradleProperty("nanofaasCoreVersion").getOrNull();
        Map<String, Entry> entries = new TreeMap<>();
        Path cache = settings.getSettingsDir().toPath().resolve(".gradle/module-sources");
        ModuleDescriptorReader reader = new ModuleDescriptorReader();
        try {
            for (JsonNode spec : recipe.data().at("/controlPlane/modules")) {
                JavaModuleSource source = spec.isTextual() ? null : JavaModuleSource.resolve(spec, recipe.source(), cache);
                String id = source == null ? spec.asText() : source.id();
                if (!id.matches("[a-z0-9]+(-[a-z0-9]+)*") || id.equals("all") || id.equals("none")) {
                    throw new IllegalArgumentException("Invalid control-plane module id " + id);
                }
                Path root = source == null ? official(modulesRoot, id) : source.root();
                Path file = root.resolve("module.properties");
                if (!Files.isRegularFile(file)) {
                    throw new IllegalArgumentException("Unknown control-plane module(s): [" + id + "] at " + file);
                }
                if (!Files.isRegularFile(root.resolve("build.gradle")) && !Files.isRegularFile(root.resolve("build.gradle.kts"))) {
                    throw new IllegalArgumentException(id + " has no build.gradle or build.gradle.kts");
                }
                ModuleDescriptor descriptor = source == null ? reader.read(file)
                        : reader.readExternal(file, source.version(), core);
                if (!id.equals(descriptor.id())) {
                    throw new IllegalArgumentException(file + " declares " + descriptor.id() + " instead of " + id);
                }
                Entry module = new Entry(id, root, descriptor, source);
                String key = source == null ? id : id + "--" + java.util.UUID.nameUUIDFromBytes(
                        module.identity().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if (entries.putIfAbsent(key, module) != null) {
                    throw new IllegalArgumentException("Duplicate module " + module.identity());
                }
            }
            JavaSelection result = new JavaSelection(Collections.unmodifiableMap(entries), core);
            result.validate();
            return result;
        } catch (IllegalArgumentException | GradleException e) {
            throw RecipeReader.failure(recipe.source(), "controlPlane.modules: " + e.getMessage());
        }
    }

    private static Path official(Path root, String id) {
        Path direct = root.resolve(id);
        if (!Files.isDirectory(direct) && id.endsWith("-deployment-provider")) {
            return root.resolve("deployment-provider").resolve(id.substring(0, id.length() - "-deployment-provider".length()));
        }
        return direct;
    }

    private void validate() {
        List<ModuleDescriptor> resolved = new ArrayList<>();
        modules.forEach((key, module) -> {
            ModuleDescriptor d = module.descriptor();
            resolved.add(new ModuleDescriptor(d.schemaVersion(), key, d.defaultEnabled(),
                    bind(module, d.strongRequirements()), bind(module, d.weakRequirements()),
                    bind(module, d.oneOfRequirements()), bind(module, d.conflicts())));
        });
        new ModuleConstraintResolver().validateSelection(resolved, modules.keySet());
    }

    private List<String> bind(Entry owner, List<String> names) {
        return names.stream().map(name -> {
            if (owner.source() == null) {
                return name;
            }
            List<String> matches = modules.entrySet().stream()
                    .filter(e -> name.equals(e.getValue().identity()) || name.equals(e.getValue().id()))
                    .map(Map.Entry::getKey).toList();
            if (matches.size() > 1) {
                throw new IllegalArgumentException(owner.identity() + ": ambiguous reference " + name);
            }
            return matches.isEmpty() ? name : matches.getFirst();
        }).toList();
    }

    static void checkCompatibility(String core, String range) {
        if (core == null || !core.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) {
            throw new IllegalArgumentException("external modules require nanofaasCoreVersion=x.y.z");
        }
        for (String part : range.split(",", -1)) {
            var match = COMPARISON.matcher(part.trim());
            if (!match.matches()) throw new IllegalArgumentException("invalid requires.core " + range);
            int cmp = java.util.Arrays.compare(parts(core), parts(match.group(2)));
            boolean accepted = switch (match.group(1) == null ? "=" : match.group(1)) {
                case ">=" -> cmp >= 0;
                case "<=" -> cmp <= 0;
                case ">" -> cmp > 0;
                case "<" -> cmp < 0;
                default -> cmp == 0;
            };
            if (!accepted) throw new IllegalArgumentException("core " + core + " incompatible with requires.core=" + range);
        }
    }

    private static int[] parts(String version) {
        return java.util.Arrays.stream(version.split("\\.")).mapToInt(Integer::parseInt).toArray();
    }

    void configureProject(Project project) {
        String name = project.getName();
        if (project.getPath().equals(":" + name) && name.endsWith("-api")) {
            name = name.substring(0, name.length() - 4);
        } else if (!project.getPath().startsWith(PREFIX)) {
            return;
        }
        Entry entry = modules.get(name);
        if (entry == null || entry.source() == null) return;
        project.setVersion(entry.source().version());
        var extra = project.getExtensions().getExtraProperties();
        extra.set("nanofaasModuleApi", apiPath(name));
        Map<String, String> dependencies = new TreeMap<>();
        var descriptor = entry.descriptor();
        for (var group : List.of(descriptor.strongRequirements(), descriptor.oneOfRequirements(), descriptor.weakRequirements())) {
            for (String reference : group) {
                String key = bind(entry, List.of(reference)).getFirst();
                if (modules.containsKey(key)) dependencies.put(reference, apiPath(key));
            }
        }
        extra.set("nanofaasRequiredApis", Map.copyOf(dependencies));
    }

    static String apiPath(String key) {
        return key.equals("p2p-discovery") ? ":p2p-api" : ":" + key + "-api";
    }

    static JavaSelection of(Project root) {
        var extra = root.getExtensions().getExtraProperties();
        return extra.has(EXTRA) ? (JavaSelection) extra.get(EXTRA) : null;
    }

    List<String> identities() {
        return modules.values().stream().map(Entry::identity).toList();
    }

    static void recordSources(Project root, ObjectNode report) {
        JavaSelection selection = of(root);
        if (selection != null && selection.core() != null) selection.report(report);
    }

    private void report(ObjectNode report) {
        report.put("coreVersion", core);
        var names = report.putArray("modules");
        var sources = report.putArray("moduleSources");
        modules.values().forEach(module -> {
            names.add(module.identity());
            JavaModuleSource source = module.source();
            sources.addObject().put("id", module.id()).put("origin", source == null ? "official" : source.origin())
                    .put("version", source == null ? core : source.version())
                    .put("revision", source == null ? report.path("source").path("revision").asText(null) : source.revision());
        });
        report.set("requestedModules", names.deepCopy());
        report.set("effectiveModules", names.deepCopy());
    }
}
