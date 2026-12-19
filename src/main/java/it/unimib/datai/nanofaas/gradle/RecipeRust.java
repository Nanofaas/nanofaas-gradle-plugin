package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.process.ExecOperations;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Hands the Rust control-plane build to xtask and prepares its image build context. */
final class RecipeRust {

    static final String MANIFEST = "artifact-manifest.json";
    static final String BINARY = "nanofaas-control-plane";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String STAGE_ROOTFS = "scripts/stage-control-plane-rootfs.sh";

    private final Path checkout;
    private final List<JsonNode> moduleSources;
    private final List<String> moduleIds;
    private final List<String> manifestModules;
    private final List<ManifestSource> manifestSources;
    private final String rustVersion;
    private final Path recipeDirectory;
    private final String profile;
    private final List<String> args;

    RecipeRust(Project project, RecipeReader.Document recipe) {
        Object property = project.findProperty("nanofaasRustDir");
        Path root = project.getRootDir().toPath();
        if (property != null) {
            String path = property.toString();
            if (path.isBlank()) {
                throw RecipeReader.failure(recipe.source(), "nanofaasRustDir must not be blank");
            }
            checkout = root.resolve(path).normalize();
        } else if ("rust".equals(project.findProperty("nanofaasRole"))) {
            checkout = root;
        } else {
            throw RecipeReader.failure(recipe.source(), "Rust builds require -PnanofaasRustDir=<checkout> "
                    + "or a pinned Rust source in the platform BOM");
        }
        if (!Files.isRegularFile(checkout.resolve("xtask/Cargo.toml"))) {
            throw RecipeReader.failure(recipe.source(), "cannot find the Rust xtask in " + checkout
                    + "; set -PnanofaasRustDir to the Rust checkout");
        }
        rustVersion = workspaceVersion(checkout.resolve("Cargo.toml"), recipe.source());
        recipeDirectory = recipe.source().toAbsolutePath().normalize().getParent();
        List<JsonNode> sources = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        List<String> identities = new ArrayList<>();
        List<ManifestSource> expectedSources = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        for (JsonNode source : recipe.data().at("/controlPlane/modules")) {
            sources.add(source.deepCopy());
            String id = source.isTextual() ? source.asText() : source.path("id").asText();
            ids.add(id);
            String identity = identity(source, recipeDirectory);
            if (!seen.add(identity)) {
                throw RecipeReader.failure(recipe.source(), "controlPlane.modules contains duplicate source " + identity);
            }
            identities.add(identity);
            String origin = source.isTextual() ? "official" : origin(source, recipeDirectory);
            String version = source.isTextual() ? rustVersion : source.path("version").asText();
            expectedSources.add(new ManifestSource(identity, id, origin, version, source.isTextual()));
        }
        moduleSources = List.copyOf(sources);
        moduleIds = ids.stream().sorted().toList();
        manifestModules = identities.stream().sorted().toList();
        manifestSources = expectedSources.stream()
                .sorted(java.util.Comparator.comparing(ManifestSource::identity)).toList();
        profile = recipe.data().at("/controlPlane/build/profile").asText("release");
        JsonNode configuredArgs = recipe.data().at("/controlPlane/args");
        List<String> values = new ArrayList<>();
        configuredArgs.forEach(value -> values.add(value.asText()));
        args = configuredArgs.isMissingNode() ? null : List.copyOf(values);
    }

    static boolean selected(JsonNode recipe) {
        return "rust".equals(recipe.at("/controlPlane/build/mode").asText());
    }

    void validate(ExecOperations exec) {
        xtask(exec, List.of("modules", "validate"));
    }

    void assemble(ExecOperations exec, Path directory, Path scratch, boolean image) {
        xtask(exec, List.of("build"), "--profile", profile, "--output", directory.toString(), "--verify");
        JsonNode manifest = readVerifiedManifest(directory);
        Path rootfs = directory.resolve("rootfs");
        Path binary = rootfs.resolve("bin/nanofaas");
        try {
            if (args != null) {
                Files.writeString(directory.resolve("launch-args.json"), JSON.writeValueAsString(args) + "\n");
            }
            if (!image) {
                return;
            }
            Files.createDirectories(binary.getParent());
            Files.copy(directory.resolve(BINARY), binary, StandardCopyOption.COPY_ATTRIBUTES);
            if (!manifest.path("binarySha256").asText().equals(sha256(binary))) {
                throw new GradleException("The staged Rust executable differs from its manifest: " + binary);
            }
            exec.exec(spec -> spec.commandLine("sh", checkout.resolve(STAGE_ROOTFS), rootfs, scratch));
            // The context contains the exact executable authenticated by the manifest.
            List<String> imageArgs = args == null
                    ? List.of("--listen", "0.0.0.0:8080", "--management-listen", "0.0.0.0:8081") : args;
            Files.writeString(directory.resolve("Dockerfile"), "FROM scratch\n"
                    + "COPY rootfs/ /\nWORKDIR /data\nENTRYPOINT [\"/bin/nanofaas\"]\n"
                    + "CMD " + JSON.writeValueAsString(imageArgs) + "\n");
            Files.writeString(directory.resolve(".dockerignore"), "*\n!rootfs\n!rootfs/**\n");
        } catch (IOException exception) {
            throw new GradleException("Cannot stage the Rust control-plane image from " + directory, exception);
        }
    }

    Path checkout() {
        return checkout;
    }

    JsonNode assembleCli(ExecOperations exec, Path directory, String name) {
        ObjectNode nativeRecipe = JSON.createObjectNode().put("kind", "nanofaas-rust").put("schemaVersion", 1)
                .put("name", name);
        nativeRecipe.putObject("controlPlane").put("profile", profile).put("cli", true).set("modules", selection());
        try {
            Path input = Files.createTempFile("nanofaas-cli-", ".json");
            try {
                Files.writeString(input, JSON.writeValueAsString(nativeRecipe));
                cargo(exec, List.of("recipe", "cli", "--recipe", input.toString(), "--output", directory.toString()));
                return readVerifiedManifest(directory, true);
            } finally {
                Files.deleteIfExists(input);
            }
        } catch (IOException exception) {
            throw new GradleException("Cannot prepare the Rust CLI recipe", exception);
        }
    }

    JsonNode readVerifiedManifest(Path directory) {
        return readVerifiedManifest(directory, false);
    }

    JsonNode readVerifiedManifest(Path directory, boolean cli) {
        try {
            JsonNode manifest = JSON.readTree(directory.resolve(MANIFEST).toFile());
            Path binary = directory.resolve(cli ? "nanofaas" : BINARY);
            if (manifest == null || manifest.path("schemaVersion").asInt() != 1
                    || !manifest.path("sourceCommit").asText().matches("[0-9a-f]{40}")
                    || !manifest.path("lockfileSha256").asText().matches("[0-9a-f]{64}")
                    || !manifest.path("profile").asText().equals(profile)
                    || !manifest.path("target").isTextual() || manifest.path("target").asText().isBlank()
                    || (cli ? !"cli".equals(manifest.path("artifact").asText())
                            || !manifest.path("modules").equals(JSON.valueToTree(manifestModules))
                            : manifest.has("artifact")
                            || !manifest.path("requestedModules").equals(JSON.valueToTree(manifestModules))
                            || !manifest.path("effectiveModules").equals(JSON.valueToTree(manifestModules)))
                    || Files.isSymbolicLink(binary) || Files.isSymbolicLink(directory.resolve(MANIFEST))
                    || !validModuleSources(manifest, manifest.path("sourceCommit").asText())
                    || !Files.isRegularFile(binary) || !Files.isExecutable(binary)
                    || !manifest.path("binarySha256").asText().equals(sha256(binary))) {
                throw new GradleException("Rust artifact manifest or executable does not match the recipe: " + directory);
            }
            return manifest;
        } catch (IOException exception) {
            throw new GradleException("Cannot read the Rust artifact from " + directory, exception);
        }
    }

    private boolean validModuleSources(JsonNode manifest, String sourceCommit) {
        JsonNode rows = manifest.path("moduleSources");
        if (!rows.isArray() || rows.size() != manifestSources.size()) {
            return false;
        }
        for (int index = 0; index < manifestSources.size(); index++) {
            ManifestSource expected = manifestSources.get(index);
            JsonNode actual = rows.get(index);
            String revision = actual.path("revision").asText();
            if (!actual.isObject()
                    || !actual.path("id").asText().equals(expected.id())
                    || !actual.path("origin").asText().equals(expected.origin())
                    || !actual.path("version").asText().equals(expected.version())
                    || (expected.official()
                        ? !revision.equals(sourceCommit)
                        : !revision.matches("[0-9a-f]{64}"))) {
                return false;
            }
        }
        return true;
    }

    private record ManifestSource(String identity, String id, String origin, String version, boolean official) { }

    String version() {
        return rustVersion;
    }

    static String workspaceVersion(Path manifest, Path recipe) {
        try {
            String text = Files.readString(manifest);
            Matcher section = Pattern.compile("(?ms)^\\[workspace\\.package\\]\\s*(.*?)(?m)^\\[").matcher(text + "\n[");
            if (!section.find()) {
                throw RecipeReader.failure(recipe, "Rust workspace Cargo.toml has no [workspace.package] section");
            }
            Matcher version = Pattern.compile("(?m)^\\s*version\\s*=\\s*\"([^\"]+)\"\\s*$").matcher(section.group(1));
            if (!version.find()) {
                throw RecipeReader.failure(recipe, "Rust workspace package version is missing");
            }
            return version.group(1);
        } catch (IOException exception) {
            throw new GradleException("Cannot read Rust workspace package version from " + manifest, exception);
        }
    }

    private ArrayNode selection() {
        ArrayNode selection = JSON.createArrayNode();
        for (JsonNode module : moduleSources) {
            JsonNode resolved = module.deepCopy();
            if (resolved.isObject() && resolved.has("path")) {
                Path source = Path.of(resolved.path("path").asText());
                Path absolute = canonicalOrAbsolute(recipeDirectory.resolve(source));
                ((ObjectNode) resolved).put("path", absolute.toString());
            }
            selection.add(resolved);
        }
        return selection;
    }

    private void cargo(ExecOperations exec, List<String> command) {
        String cargo = System.getenv().getOrDefault("CARGO", "cargo");
        List<String> args = new ArrayList<>(List.of(cargo, "run", "-p", "xtask", "--locked", "--"));
        args.addAll(command);
        exec.exec(spec -> {
            spec.setWorkingDir(checkout.toFile());
            spec.commandLine(args);
        });
    }

    private void xtask(ExecOperations exec, List<String> command, String... tail) {
        List<String> args = new ArrayList<>(command);
        Path selection = null;
        try {
            if (moduleSources.stream().anyMatch(JsonNode::isObject)) {
                selection = Files.createTempFile("nanofaas-module-sources-", ".json");
                Files.writeString(selection, JSON.writeValueAsString(selection()) + "\n");
                args.add("--module-sources-file");
                args.add(selection.toString());
            } else {
                args.addAll(moduleIds.isEmpty() ? List.of("--preset", "core")
                        : List.of("--modules", String.join(",", moduleIds)));
            }
            args.addAll(List.of(tail));
            cargo(exec, args);
        } catch (IOException exception) {
            throw new GradleException("Cannot prepare Rust module sources from recipe " + recipeDirectory, exception);
        } finally {
            if (selection != null) {
                try {
                    Files.deleteIfExists(selection);
                } catch (IOException ignored) {
                    // The file contains source locations only and is outside the project checkout.
                }
            }
        }
    }

    static String identity(JsonNode source, Path recipeDirectory) {
        if (source.isTextual()) {
            return source.asText();
        }
        String id = source.path("id").asText();
        if (source.has("path")) {
            Path path = Path.of(source.path("path").asText());
            return id + "@" + canonicalOrAbsolute(path.isAbsolute() ? path : recipeDirectory.resolve(path));
        }
        if (source.has("git")) {
            return id + "@" + redactGitOrigin(source.path("git").asText())
                    + (source.has("subdir") ? "#" + source.path("subdir").asText() : "");
        }
        return id + "@" + source.path("registry").asText() + "/" + source.path("package").asText();
    }

    private static String origin(JsonNode source, Path recipeDirectory) {
        if (source.has("path")) {
            Path path = Path.of(source.path("path").asText());
            return canonicalOrAbsolute(path.isAbsolute() ? path : recipeDirectory.resolve(path)).toString();
        }
        if (source.has("git")) {
            return redactGitOrigin(source.path("git").asText())
                    + (source.has("subdir") ? "#" + source.path("subdir").asText() : "");
        }
        return source.path("registry").asText() + "/" + source.path("package").asText();
    }

    static String redactGitOrigin(String url) {
        String withoutQuery = url.split("[?#]", 2)[0];
        int scheme = withoutQuery.indexOf("://");
        if (scheme >= 0) {
            int authorityStart = scheme + 3;
            int pathStart = withoutQuery.indexOf('/', authorityStart);
            if (pathStart < 0) pathStart = withoutQuery.length();
            String authority = withoutQuery.substring(authorityStart, pathStart);
            int user = authority.lastIndexOf('@');
            String host = user >= 0 ? authority.substring(user + 1) : authority;
            return withoutQuery.substring(0, authorityStart) + host + withoutQuery.substring(pathStart);
        }
        int user = withoutQuery.lastIndexOf('@');
        return user >= 0 ? withoutQuery.substring(user + 1) : withoutQuery;
    }

    private static Path canonicalOrAbsolute(Path path) {
        Path absolute = path.normalize().toAbsolutePath();
        try {
            return Files.exists(absolute) ? absolute.toRealPath() : absolute;
        } catch (IOException exception) {
            throw new GradleException("Cannot resolve Rust module source path " + absolute, exception);
        }
    }

    static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream input = new DigestInputStream(Files.newInputStream(path), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
