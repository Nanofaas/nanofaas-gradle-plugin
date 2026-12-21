package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import org.gradle.api.GradleException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Resolves one explicitly sourced Java module into a stable local directory. */
record JavaModuleSource(String id, String origin, String version, String revision, Path root) {
    private static final String COMMIT = "[0-9a-f]{40}";

    /** Only fixed operation names and status codes may cross the catalog diagnostic boundary. */
    static final class CheckoutFailure extends GradleException {
        private CheckoutFailure(String reason) {
            super(reason);
        }
    }

    static JavaModuleSource resolve(JsonNode spec, Path recipeFile, Path cache) {
        String id = text(spec, "id");
        String version = text(spec, "version");
        try {
            if (spec.hasNonNull("path")) {
                Path path = Path.of(text(spec, "path"));
                Path module = (path.isAbsolute() ? path : recipeFile.toAbsolutePath().getParent().resolve(path))
                        .toRealPath();
                if (!Files.isDirectory(module)) throw new GradleException("Java module path is not a directory: " + module);
                return new JavaModuleSource(id, module.toString(), version, contentHash(module), module);
            }
            if (spec.hasNonNull("git")) return git(spec, id, version, cache);
            if (spec.hasNonNull("registry")) return registry(spec, id, version, cache);
            throw new GradleException("Java module " + id + " must specify path, git, or registry");
        } catch (GradleException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new GradleException("Cannot resolve Java module " + id + ": " + exception.getMessage(), exception);
        }
    }

    String identity() {
        return id + "@" + origin;
    }

    private static JavaModuleSource git(JsonNode spec, String id, String version, Path cache) throws Exception {
        String url = text(spec, "git");
        validateGitUrl(url);
        String revision = text(spec, "rev");
        if (!revision.matches(COMMIT)) throw new GradleException("Java module git rev must be 40 lowercase hexadecimal characters");
        String subdir = spec.hasNonNull("subdir") ? text(spec, "subdir") : "";
        Path checkout = cache.toAbsolutePath().normalize().resolve("git").resolve(sha256(url + "\n" + revision));
        Path gitDir = checkout.resolve(".git");
        if (!Files.isDirectory(gitDir)) {
            Files.createDirectories(checkout.getParent());
            runGit(checkout.getParent(), "clone", "--no-checkout", "--", url, checkout.toString());
            runGit(checkout, "checkout", "--detach", revision);
        }
        String actual = runGit(checkout, "rev-parse", "HEAD").trim();
        if (!revision.equals(actual)) throw new CheckoutFailure("Git checkout did not resolve to requested revision");
        if (!runGit(checkout, "status", "--porcelain", "--untracked-files=no").isBlank()) {
            throw new CheckoutFailure("Java module Git cache has tracked modifications");
        }
        if (!runGit(checkout, "ls-files", "--others", "--", ".", ":(exclude,glob)**/build/**",
                ":(exclude,glob)**/.gradle/**").isBlank()) {
            throw new CheckoutFailure("Java module Git cache has untracked sources");
        }
        Path root = checkout;
        if (!subdir.isEmpty()) {
            Path relative = Path.of(subdir);
            if (relative.isAbsolute() || relative.normalize().startsWith("..")) {
                throw new GradleException("Java module git subdir must stay inside the checkout");
            }
            root = checkout.resolve(relative).normalize();
        }
        Path realCheckout = checkout.toRealPath();
        Path realRoot = root.toRealPath();
        if (!realRoot.startsWith(realCheckout) || !Files.isDirectory(realRoot)) {
            throw new GradleException("Java module git subdir is not a directory inside the checkout: " + subdir);
        }
        String origin = url + (subdir.isEmpty() ? "" : "#" + subdir);
        return new JavaModuleSource(id, origin, version, revision, realRoot);
    }

    private static JavaModuleSource registry(JsonNode spec, String id, String version, Path cache) throws Exception {
        URI repository = URI.create(text(spec, "registry"));
        if (!repository.isAbsolute() || repository.getRawUserInfo() != null || repository.getRawQuery() != null
                || repository.getRawFragment() != null
                || !("https".equalsIgnoreCase(repository.getScheme()) || "file".equalsIgnoreCase(repository.getScheme()))) {
            throw new GradleException("Java module registry must be an https URL (or file URL for local repositories), without credentials or URL parameters");
        }
        if ("https".equalsIgnoreCase(repository.getScheme()) && repository.getHost() == null
                || "file".equalsIgnoreCase(repository.getScheme())
                && (repository.getRawAuthority() != null && !repository.getRawAuthority().isEmpty()
                || repository.getPath() == null || repository.getPath().isBlank())) {
            throw new GradleException("Java module registry must be a valid https or local file URL");
        }
        String coordinate = text(spec, "package");
        if (!validCoordinate(coordinate)) {
            throw new GradleException("Java module package must be group:artifact");
        }
        if (!version.matches("[A-Za-z0-9][A-Za-z0-9_.+-]*")) {
            throw new GradleException("Java module version must be a single safe Maven version segment");
        }
        String[] parts = coordinate.split(":", 2);
        String artifact = parts[1];
        String path = parts[0].replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version + ".zip";
        String base = repository.toString();
        URI archive = URI.create((base.endsWith("/") ? base : base + "/") + path);
        Path root = cache.toAbsolutePath().normalize().resolve("registry").resolve(sha256(archive.toString()));
        if (!Files.isDirectory(root)) {
            Path parent = root.getParent();
            Files.createDirectories(parent);
            Path temp = Files.createTempDirectory(parent, "extract-");
            try (InputStream input = archive.toURL().openStream(); ZipInputStream zip = new ZipInputStream(input)) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    Path destination = temp.resolve(entry.getName()).normalize();
                    if (!destination.startsWith(temp) || destination.equals(temp)) {
                        throw new GradleException("Java module archive contains an unsafe path: " + entry.getName());
                    }
                    if (entry.isDirectory()) Files.createDirectories(destination);
                    else {
                        Files.createDirectories(destination.getParent());
                        Files.copy(zip, destination, StandardCopyOption.REPLACE_EXISTING);
                    }
                    zip.closeEntry();
                }
            } catch (Exception exception) {
                deleteTree(temp);
                throw exception;
            }
            try {
                Files.move(temp, root, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException exception) {
                Files.move(temp, root);
            }
        }
        Path realRoot = root.toRealPath();
        if (!realRoot.startsWith(cache.toAbsolutePath().normalize().resolve("registry").toRealPath())) {
            throw new GradleException("Java module registry cache resolves outside its cache directory");
        }
        return new JavaModuleSource(id, repository.toString().replaceAll("/$", "") + "/" + coordinate.replace(':', '/'),
                version, contentHash(realRoot), realRoot);
    }

    private static void validateGitUrl(String value) {
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException exception) { throw new GradleException("Invalid Java module git URL", exception); }
        boolean localFile = "file".equalsIgnoreCase(uri.getScheme()) && uri.getRawAuthority() == null;
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || "ssh".equalsIgnoreCase(uri.getScheme()) || localFile)) {
            throw new GradleException("Java module git URL must use https, ssh, or a local file URL and must not contain credentials, query parameters, or fragments");
        }
        if ((!localFile && uri.getHost() == null) || uri.getPath() == null || uri.getPath().isBlank()) {
            throw new GradleException("Invalid Java module git URL");
        }
    }

    private static String runGit(Path directory, String... args) throws IOException, InterruptedException {
        java.util.ArrayList<String> command = new java.util.ArrayList<>();
        command.add("git"); command.add("-C"); command.add(directory.toString()); command.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (InputStream stream = process.getInputStream()) { output = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
        int status = process.waitFor();
        if (status != 0) throw new CheckoutFailure("git " + args[0] + " failed (exit " + status + ")");
        return output;
    }

    static String contentHash(Path root) {
        MessageDigest digest = digest();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile).filter(path -> !excluded(root.relativize(path))).sorted().toList()) {
                String name = root.relativize(file).toString().replace('\\', '/');
                byte[] nameBytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                updateLong(digest, nameBytes.length);
                digest.update(nameBytes);
                long size = Files.size(file);
                updateLong(digest, size);
                try (InputStream input = Files.newInputStream(file)) {
                    input.transferTo(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest));
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException exception) {
            throw new GradleException("Cannot hash Java module source directory " + root, exception);
        }
    }

    private static boolean validCoordinate(String coordinate) {
        String[] parts = coordinate.split(":", -1);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) return false;
        if (!parts[0].matches("[A-Za-z0-9_.-]+") || !parts[1].matches("[A-Za-z0-9_.-]+")) return false;
        for (String segment : parts[0].split("\\.", -1)) if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
        return !parts[1].equals(".") && !parts[1].equals("..");
    }

    private static void updateLong(MessageDigest digest, long value) {
        for (int shift = 56; shift >= 0; shift -= 8) digest.update((byte) (value >>> shift));
    }

    private static boolean excluded(Path relative) {
        for (Path part : relative) {
            String name = part.toString();
            if (name.equals(".git") || name.equals(".gradle") || name.equals("build")) return true;
        }
        return false;
    }

    private static String text(JsonNode node, String key) {
        JsonNode value = node.path(key);
        if (!value.isTextual() || value.asText().isBlank()) throw new GradleException("Java module source requires " + key);
        return value.asText();
    }

    private static String sha256(String value) {
        return HexFormat.of().formatHex(digest().digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    private static void deleteTree(Path root) throws IOException {
        if (Files.exists(root)) try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
