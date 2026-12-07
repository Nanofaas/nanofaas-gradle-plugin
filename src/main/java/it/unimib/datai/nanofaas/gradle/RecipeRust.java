package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.process.ExecOperations;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Hands the Rust control-plane build to xtask and prepares its image build context. */
final class RecipeRust {

    static final String MANIFEST = "artifact-manifest.json";
    static final String BINARY = "nanofaas-control-plane";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String STAGE_ROOTFS = "scripts/stage-control-plane-rootfs.sh";

    private final Path checkout;
    private final List<String> modules;
    private final String profile;
    private final List<String> args;

    RecipeRust(Project project, RecipeReader.Document recipe, List<String> modules) {
        Object property = project.findProperty("nanofaasRustDir");
        Path root = project.getRootDir().toPath();
        checkout = root.resolve(property == null ? "../nanofaas-rust" : property.toString()).normalize();
        if (!Files.isRegularFile(checkout.resolve("xtask/Cargo.toml"))) {
            throw RecipeReader.failure(recipe.source(), "cannot find the Rust xtask in " + checkout
                    + "; set -PnanofaasRustDir to the Rust checkout");
        }
        this.modules = modules;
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
        xtask(exec, List.of("build"), "--profile", profile, "--output", directory.toString());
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

    JsonNode readVerifiedManifest(Path directory) {
        try {
            JsonNode manifest = JSON.readTree(directory.resolve(MANIFEST).toFile());
            Path binary = directory.resolve(BINARY);
            if (manifest == null || manifest.path("schemaVersion").asInt() != 1
                    || !manifest.path("sourceCommit").asText().matches("[0-9a-f]{40}")
                    || !manifest.path("lockfileSha256").asText().matches("[0-9a-f]{64}")
                    || !manifest.path("profile").asText().equals(profile)
                    || !manifest.path("target").isTextual() || manifest.path("target").asText().isBlank()
                    || !manifest.path("requestedModules").equals(JSON.valueToTree(modules))
                    || !manifest.path("effectiveModules").equals(JSON.valueToTree(modules))
                    || !Files.isRegularFile(binary) || !Files.isExecutable(binary)
                    || !manifest.path("binarySha256").asText().equals(sha256(binary))) {
                throw new GradleException("Rust artifact manifest or executable does not match the recipe: " + directory);
            }
            return manifest;
        } catch (IOException exception) {
            throw new GradleException("Cannot read the Rust artifact from " + directory, exception);
        }
    }

    private void xtask(ExecOperations exec, List<String> command, String... tail) {
        String cargo = System.getenv().getOrDefault("CARGO", "cargo");
        List<String> args = new ArrayList<>(List.of(cargo, "run", "-p", "xtask", "--locked", "--"));
        args.addAll(command);
        args.addAll(modules.isEmpty() ? List.of("--preset", "core") : List.of("--modules", String.join(",", modules)));
        args.addAll(List.of(tail));
        exec.exec(spec -> {
            spec.setWorkingDir(checkout.toFile());
            spec.commandLine(args);
        });
    }

    private static String sha256(Path path) throws IOException {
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
