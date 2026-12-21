package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Resolves only requested catalog entries. An explicit source is authoritative. */
final class RecipeCatalog {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final String OFFICIAL_SDK = "https://github.com/Nanofaas/nanofaas-sdks";
    private static final List<String> RUNTIMES = List.of("bash","go","java","java-lite","javascript","python","rust");
    record Resolved(RecipeTasks.Implementation implementation, Path sdkDirectory, Path sdkBuildRoot,
                    JsonNode source, JsonNode sdkSource, String functionHandler) { }
    private record BuildContext(Path directory, JsonNode deploy, String handler) { }
    private record Entry(Path root, Path directory, JsonNode descriptor, String version, String range) { }

    private RecipeCatalog() { }

    static Resolved resolve(Path root, JsonNode component, Path recipe, String kind, JsonNode bomSources) {
        return resolve(root, component, recipe, kind, bomSources, null);
    }

    static Resolved resolve(Path root, JsonNode component, Path recipe, String kind, JsonNode bomSources,
                            Path sdkOverride) {
        return resolve(root, component, recipe, kind, bomSources, sdkOverride, null);
    }

    static Resolved resolve(Path root, JsonNode component, Path recipe, String kind, JsonNode bomSources,
                            Path sdkOverride, Path functionsOverride) {
        String name = required(component,"name"), sdk = required(component,"sdk");
        try {
            if (component.has("sdkEntry")) {
                if (!kind.equals("service") || !sdk.equals("dockerfile") || component.has("source")
                        || component.has("sdkSource") || sdkOverride != null) {
                    throw new GradleException("sdkEntry requires a BOM-backed Dockerfile service");
                }
                JsonNode pin = pin(bomSources,"sdks");
                if (pin == null) throw new GradleException("Missing BOM pin for sdks");
                Entry service = entry(checkout(root, pin, recipe), required(component, "sdkEntry"), "sdk");
                assertVersion(pin, service.version());
                return new Resolved(implementation(name, sdk, service.directory()), null, null,
                        metadata(service, service.directory(), pin), null, null);
            }
            boolean localCatalog = functionsOverride != null && !component.has("source");
            if (localCatalog) equal("functions checkout", real(root).toString(), real(functionsOverride).toString());
            JsonNode functions = localCatalog ? null : pin(bomSources,"functions");
            JsonNode source = component.get("source");
            if (source == null) source = functions;
            checkBom(source,functions);
            Entry family = entry(source == null ? root : checkout(root,source,recipe), name, kind);
            assertVersion(source,family.version());
            Path selected = implementationDirectory(family,sdk);
            JsonNode deploy = optionalYaml(selected,"deploy.yaml");
            BuildContext build = buildContext(family,sdk,selected,deploy);
            Path implementation = build.directory();
            var impl = implementation(name,sdk,implementation);
            JsonNode metadata = metadata(family,implementation,source);
            if (localCatalog) ((ObjectNode) metadata).put("local", true);
            if ("dockerfile".equals(sdk)) {
                if (component.has("sdkSource")) throw new GradleException("Dockerfile services cannot select an SDK");
                return new Resolved(impl,null,null,metadata,null,null);
            }
            JsonNode nativePin = NativeSdkEvidence.pin(implementation,sdk,build.deploy());
            if (sdk.equals("rust") || sdk.equals("python")) {
                verifyDeclaredPin(deploy,nativePin);
                if (!selected.equals(implementation)) verifyDeclaredPin(build.deploy(),nativePin);
            }
            JsonNode sdks = pin(bomSources,"sdks");
            JsonNode requested = component.get("sdkSource");
            if (requested == null) requested = sdks;
            String id = requested == null ? sdk : requested.path("id").asText(sdk);
            if (requested == null) {
                if (!canonical(required(nativePin,"git")).equals(OFFICIAL_SDK))
                    throw new GradleException("Expected official SDK " + OFFICIAL_SDK + ", observed " + cleanGit(required(nativePin,"git")));
                // The native subdirectory identifies the package, not the catalog root.
                requested = JSON.createObjectNode().put("git",required(nativePin,"git")).put("rev",required(nativePin,"rev"))
                        .put("version",required(nativePin,"version"));
            }
            checkBom(requested,sdks);
            if (sdkOverride != null && (!List.of("java", "java-lite").contains(sdk) || requested.has("path"))) {
                throw new GradleException("The selected SDK cannot be overridden by this builder");
            }
            Entry sdkEntry = entry(sdkOverride == null ? checkout(root,requested,recipe) : real(sdkOverride),id,"sdk");
            assertVersion(requested,sdkEntry.version());
            String runtime = required(sdkEntry.descriptor(),"runtime");
            equal("runtime",sdk.equals("bash") ? "exec" : sdk,runtime);
            directory(sdkEntry.directory(),required(sdkEntry.descriptor(),"templates"));
            JsonNode sdkSource = metadata(sdkEntry,sdkEntry.directory(),sdkOverride == null ? requested : null);
            if (sdkOverride != null) {
                equal("override origin", canonical(required(requested, "git")), canonical(required(sdkSource, "origin")));
                equal("override revision", required(requested, "rev"), required(sdkSource, "revision"));
                ((ObjectNode) sdkSource).put("local", true);
            }
            CatalogVersion.require(sdkEntry.version(),family.range());
            CatalogVersion.require(sdkEntry.version(),deploy.path("sdkRange").textValue());
            if (!selected.equals(implementation)) {
                CatalogVersion.require(sdkEntry.version(),build.deploy().path("sdkRange").textValue());
            }
            Path context = NativeSdkEvidence.prepareInputs(root, implementation, sdk, sdkEntry.root(),
                    nativePin, source != null);
            if (!context.equals(implementation)) impl = implementation(name, sdk, context);
            NativeSdkEvidence.verify(context,sdk,sdkEntry.directory(),sdkEntry.root(),nativePin,sdkSource);
            return new Resolved(impl,sdkEntry.directory(),sdkEntry.root(),metadata,sdkSource,build.handler());
        } catch (GradleException ex) {
            throw RecipeReader.failure(recipe,name + "/" + sdk + ": " + ex.getMessage());
        }
    }

    /** Listing is an explicit discovery operation; resolution never calls it. */
    static List<RecipeTasks.Implementation> list(Path root, String kind) {
        JsonNode catalog = optionalYaml(root,"catalog.yaml");
        var names = new ArrayList<String>();
        if (catalog.has("entries")) catalog.path("entries").properties().forEach(item -> {
            if (kind.equals(item.getValue().path("kind").asText("function"))) names.add(item.getKey());
        });
        else if (Files.exists(root.resolve("function.yaml"))) names.add(required(yaml(root,"function.yaml"),"name"));
        var result = new ArrayList<RecipeTasks.Implementation>();
        for (String name : names.stream().sorted().toList()) {
            Entry family = entry(root,name,kind);
            for (String sdk : kind.equals("service") ? List.of("dockerfile","java") : RUNTIMES) {
                if (Files.isDirectory(family.directory().resolve(sdk)) || directService(family,sdk)) {
                    Path selected = implementationDirectory(family,sdk);
                    var build = buildContext(family,sdk,selected,optionalYaml(selected,"deploy.yaml"));
                    result.add(implementation(name,sdk,build.directory()));
                }
            }
        }
        return List.copyOf(result);
    }

    /** A variant names another catalog entry. The CLI context only confirms that selection. */
    private static BuildContext buildContext(Entry family, String sdk, Path selected, JsonNode deploy) {
        if (!deploy.has("buildFrom")) return new BuildContext(selected,deploy,null);
        String name = required(deploy,"buildFrom");
        if (!sdk.equals("rust") || !family.descriptor().path("kind").asText().equals("function")
                || !Files.isRegularFile(family.root().resolve("catalog.yaml")) || !name.matches("[a-z0-9]+(-[a-z0-9]+)*"))
            throw new GradleException("buildFrom requires a Rust function in this catalog");
        Path source = implementationDirectory(entry(family.root(),name,"function"),sdk);
        JsonNode sourceDeploy = optionalYaml(source,"deploy.yaml");
        if (selected.equals(source) || sourceDeploy.has("buildFrom"))
            throw new GradleException("buildFrom cannot form a cycle or chain");
        String handler = required(deploy.path("env"),"FUNCTION_HANDLER");
        if (!handler.matches("[a-zA-Z0-9][a-zA-Z0-9_-]*")) throw new GradleException("Invalid FUNCTION_HANDLER");
        JsonNode cli = deploy.at("/x-cli/build");
        equal("x-cli.build.context",selected.relativize(source).toString().replace('\\','/'),required(cli,"context"));
        equal("x-cli.build.dockerfile","Dockerfile",required(cli,"dockerfile"));
        if (!deploy.path("sdkSource").isObject()) throw new GradleException("Missing variant sdkSource");
        return new BuildContext(source,sourceDeploy,handler);
    }

    private static void verifyDeclaredPin(JsonNode deploy, JsonNode nativePin) {
        if (!deploy.has("sdkSource")) return;
        if (!(deploy.path("sdkSource") instanceof ObjectNode declared)) throw new GradleException("Invalid sdkSource");
        ObjectNode expected = declared.deepCopy();
        if (!expected.has("subdir")) expected.put("subdir",nativePin.path("subdir").asText(""));
        verifySdk(expected,nativePin,null);
    }

    private static RecipeTasks.Implementation implementation(String name, String sdk, Path directory) {
        boolean java = sdk.equals("java") || sdk.equals("java-lite");
        if (java && !Files.isRegularFile(directory.resolve("build.gradle"))
                && !Files.isRegularFile(directory.resolve("build.gradle.kts"))) throw new GradleException("Missing Gradle build");
        if (!java) regular(directory,"Dockerfile");
        return new RecipeTasks.Implementation(name, sdk, directory, java ? List.of("jvm", "native") : List.of("container"));
    }

    private static Path implementationDirectory(Entry entry, String sdk) {
        return directService(entry,sdk) ? entry.directory() : directory(entry.directory(),sdk);
    }

    private static boolean directService(Entry entry, String sdk) {
        if (!"service".equals(entry.descriptor().path("kind").asText())) return false;
        Path project = entry.directory();
        boolean gradle = Files.isRegularFile(project.resolve("build.gradle"))
                || Files.isRegularFile(project.resolve("build.gradle.kts"));
        // A Java service's runtime Dockerfile must not bypass the SDK selected by its Gradle project.
        if (sdk.equals("java")) return gradle;
        return sdk.equals("dockerfile") && Files.isRegularFile(project.resolve("Dockerfile"))
                && !(gradle && optionalYaml(project,"deploy.yaml").has("sdkSource"));
    }

    private static Entry entry(Path input, String id, String kind) {
        Path root = real(input);
        String filename = kind.equals("sdk") ? "sdk.yaml" : "function.yaml";
        boolean catalog = Files.exists(root.resolve("catalog.yaml"),LinkOption.NOFOLLOW_LINKS);
        Path dir = root;
        String version = null, range = null;
        if (catalog) {
            if (Files.exists(root.resolve(filename),LinkOption.NOFOLLOW_LINKS)) throw new GradleException("ambiguous catalog and " + filename);
            JsonNode doc = descriptor(root,"catalog.yaml");
            version = required(doc,"version");
            JsonNode entry = doc.path("entries").path(id);
            if (!entry.isObject()) throw new GradleException("Missing selected entry " + id);
            if (!kind.equals("sdk")) {
                equal("entry kind",kind,entry.path("kind").asText("function"));
                range = required(doc,"sdkRange");
            }
            dir = directory(root,required(entry,"path"));
        }
        ObjectNode doc = descriptor(dir,filename);
        equal("descriptor identity",id,required(doc,kind.equals("sdk") ? "id" : "name"));
        if (!kind.equals("sdk")) {
            required(doc,"description");
            if (doc.has("kind")) equal("descriptor kind",kind,required(doc,"kind"));
            doc.put("kind",kind);
        }
        if (!catalog) version = required(doc,"version");
        CatalogVersion.parse(version);
        return new Entry(root,dir,doc,version,range);
    }

    static Path checkout(Path root, JsonNode source, Path recipe) {
        CatalogVersion.parse(required(source,"version"));
        if (source.has("path") == source.has("git")) throw new GradleException("Expected exactly one of path and git");
        if (source.has("path")) {
            if (source.has("rev") || source.has("subdir")) throw new GradleException("Local path cannot select git rev or subdir");
            return real(recipe.toAbsolutePath().getParent().resolve(required(source,"path")));
        }
        String git = cleanGit(required(source,"git")), rev = required(source,"rev");
        if (!rev.matches("[0-9a-f]{40}")) throw new GradleException("Expected git rev to be a full lowercase commit SHA");
        String subdir = source.path("subdir").asText("");
        if (!subdir.isEmpty()) safeRelative(subdir);
        ObjectNode spec = JSON.createObjectNode().put("git",git).put("rev",rev).put("id","recipe-source")
                .put("version",required(source,"version"));
        Path checkout;
        try {
            checkout = JavaModuleSource.resolve(spec,recipe,root.resolve(".gradle/module-sources")).root();
        } catch (JavaModuleSource.CheckoutFailure failure) {
            throw new GradleException("Cannot verify clean checkout of " + git + " at " + rev
                    + ": " + failure.getMessage());
        } catch (RuntimeException ex) {
            // Git diagnostics may contain credential helper output or rewritten remote URLs.
            throw new GradleException("Cannot verify clean checkout of " + git + " at " + rev);
        }
        equal("checkout origin",canonical(git),canonical(git(checkout,"config","--local","--get","remote.origin.url")));
        return subdir.isEmpty() ? checkout : directory(checkout,subdir);
    }

    private static JsonNode metadata(Entry entry, Path implementation, JsonNode spec) {
        ObjectNode node = JSON.createObjectNode().put("version",entry.version());
        String gitRoot = tryGit(entry.directory(),"rev-parse","--show-toplevel");
        if (gitRoot == null) {
            node.put("origin",entry.root().toUri().toString()).put("revision",JavaModuleSource.contentHash(implementation))
                    .put("local",true).put("dirty",true);
            node.put("subdir",entry.root().relativize(entry.directory()).toString());
        } else {
            Path top = real(Path.of(gitRoot));
            String url = spec != null && spec.has("git") ? required(spec,"git")
                    : tryGit(top,"config","--local","--get","remote.origin.url");
            // A local git clone stores an absolute path, even when it contains spaces.
            if (url != null && url.startsWith("/")) url = Path.of(url).normalize().toUri().toString();
            // An insteadOf mirror can provide the pinned commit for testing, never for publication.
            boolean local = (spec != null && spec.has("path")) || url == null || url.startsWith("file:")
                    || !url.equals(tryGit(top,"remote","get-url","origin"));
            node.put("origin",url == null ? top.toUri().toString() : cleanGit(url))
                    .put("revision",git(top,"rev-parse","HEAD")).put("local",local)
                    .put("dirty",!git(top,"status","--porcelain","--",entry.directory().toString(),implementation.toString()).isEmpty())
                    .put("subdir",top.relativize(entry.directory()).toString());
        }
        return node;
    }

    static void verifySdk(JsonNode requested, JsonNode observed, String range) {
        equal("SDK origin",canonical(required(requested,"git")),canonical(required(observed,"git")));
        equal("SDK revision",required(requested,"rev"),required(observed,"rev"));
        if (!required(observed,"rev").matches("[0-9a-f]{40}")) throw new GradleException("Expected full SDK git rev");
        equal("SDK version",required(requested,"version"),required(observed,"version"));
        equal("SDK subdir",requested.path("subdir").asText(""),observed.path("subdir").asText(""));
        CatalogVersion.require(required(observed,"version"),range);
    }

    private static void checkBom(JsonNode source, JsonNode bom) {
        if (bom == null || source == null) return;
        try {
            equal("origin",canonical(required(bom,"git")),canonical(required(source,"git")));
            equal("rev",required(bom,"rev"),required(source,"rev"));
            equal("version",required(bom,"version"),required(source,"version"));
        } catch (GradleException ex) {
            throw new GradleException("BOM pin: " + ex.getMessage());
        }
    }

    private static JsonNode pin(JsonNode sources,String key) {
        if (sources == null || sources.isMissingNode() || sources.isNull()) return null;
        if (!sources.path(key).isObject()) throw new GradleException("Missing BOM pin for " + key);
        return sources.get(key);
    }

    static void equal(String field, String expected, String observed) {
        if (!expected.equals(observed)) throw new GradleException("Expected " + field + " " + expected + ", observed " + observed);
    }

    static String required(JsonNode node,String key) {
        JsonNode value = node.path(key);
        if (!value.isTextual() || value.asText().isBlank()) throw new GradleException("Missing " + key);
        return value.textValue();
    }

    private static void assertVersion(JsonNode spec,String version) {
        if (spec != null) equal("descriptor version",required(spec,"version"),version);
    }

    private static ObjectNode descriptor(Path root,String name) {
        ObjectNode data = yaml(root,name);
        if (!data.path("schemaVersion").isIntegralNumber() || !data.path("schemaVersion").asText().equals("1"))
            throw new GradleException("Expected schemaVersion 1 in " + name);
        return data;
    }

    static ObjectNode optionalYaml(Path root,String name) {
        return Files.exists(root.resolve(name),LinkOption.NOFOLLOW_LINKS) ? yaml(root,name) : JSON.createObjectNode();
    }

    private static ObjectNode yaml(Path root,String name) {
        Path file = regular(root,name);
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        try (var stream = Files.newInputStream(file)) {
            JsonNode data = JSON.valueToTree(new Yaml(new SafeConstructor(options)).load(stream));
            if (data instanceof ObjectNode object) return object;
        } catch (Exception ex) {
            throw new GradleException("Invalid " + name);
        }
        throw new GradleException("Expected mapping in " + name);
    }

    static Path regular(Path root,String file) {
        Path path = confined(root,file);
        if (!Files.isRegularFile(path)) throw new GradleException("Expected file " + file);
        return path;
    }

    private static Path directory(Path root,String dir) {
        Path path = confined(root,dir);
        if (!Files.isDirectory(path)) throw new GradleException("Expected directory " + dir);
        return path;
    }

    private static Path confined(Path root,String name) {
        Path target = real(root.resolve(safeRelative(name)));
        if (!target.startsWith(real(root))) throw new GradleException("Path outside selected source: " + name);
        return target;
    }

    private static Path safeRelative(String name) {
        Path path = Path.of(name);
        if (path.isAbsolute() || path.normalize().startsWith("..") || name.isBlank())
            throw new GradleException("Path or subdir outside selected source");
        return path;
    }

    private static Path real(Path path) {
        try { return path.toRealPath(); }
        catch (IOException ex) { throw new GradleException("Cannot resolve " + path); }
    }

    static String cleanGit(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            if (("https".equals(scheme) || "ssh".equals(scheme)) && uri.getHost() != null
                    || "file".equals(scheme) && uri.getAuthority() == null) {
                if (uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                        && uri.getPath() != null && uri.getPath().startsWith("/") && !uri.getPath().isBlank())
                    return value;
            }
        } catch (IllegalArgumentException ignored) { }
        throw new GradleException("Invalid Git origin (expected a URL without credentials or parameters)");
    }

    static String canonical(String url) {
        URI uri = URI.create(cleanGit(url));
        if ("file".equals(uri.getScheme())) {
            Path path = Path.of(uri);
            return (Files.exists(path) ? real(path) : path.normalize()).toUri().toString().replaceFirst("/$", "");
        }
        return url.replaceFirst("/$","").replaceFirst("\\.git$","");
    }

    static String git(Path dir,String... args) {
        String result = tryGit(dir,args);
        if (result == null) throw new GradleException("Could not verify Git " + args[0]);
        return result;
    }

    private static String tryGit(Path dir,String... args) {
        var command = new ArrayList<>(List.of("git","-C",dir.toString()));
        command.addAll(List.of(args));
        try {
            Process p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String output = new String(p.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            return p.waitFor() == 0 ? output.strip() : null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new GradleException("Interrupted verifying Git source");
        } catch (IOException ex) { throw new GradleException("Cannot run Git"); }
    }
}
