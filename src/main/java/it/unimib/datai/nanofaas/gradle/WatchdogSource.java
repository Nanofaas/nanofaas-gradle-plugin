package it.unimib.datai.nanofaas.gradle;

import org.gradle.api.GradleException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static it.unimib.datai.nanofaas.gradle.RecipeCatalog.regular;

/** Watchdog releases built from the staged SDK sources instead of an image digest. */
final class WatchdogSource {
    private static final String STAGED = ".nanofaas/sdk/runtimes/watchdog/";

    private WatchdogSource() { }

    static void verify(Path impl, Path sdk) {
        try {
            Path staged = impl.toRealPath().resolve(STAGED);
            if (!staged.equals(staged.toRealPath())) throw new GradleException("Unexpected watchdog source link");
            Set<Path> inputs = inputs(sdk);
            if (!inputs.equals(inputs(staged))) throw new GradleException("Unexpected watchdog source files");
            for (Path file : inputs) {
                if (Files.mismatch(sdk.resolve(file), staged.resolve(file)) != -1) {
                    throw new GradleException("Changed watchdog input " + file);
                }
            }
            verifyBuild(regular(impl, "Dockerfile"), staged);
        } catch (IOException ex) {
            throw new GradleException("Cannot verify staged watchdog source", ex);
        }
    }

    private static Set<Path> inputs(Path root) throws IOException {
        var inputs = new HashSet<>(List.of(Path.of("Cargo.toml"), Path.of("Cargo.lock")));
        try (var paths = Files.walk(root.resolve("src"))) {
            for (Path file : paths.toList()) {
                if (Files.isSymbolicLink(file)) throw new GradleException("Unexpected watchdog link " + file);
                if (!Files.isDirectory(file)) inputs.add(root.relativize(file));
            }
        }
        for (Path file : inputs) {
            if (!Files.isRegularFile(root.resolve(file), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new GradleException("Invalid watchdog input " + file);
        }
        return inputs;
    }

    // Accept the fn-init build stages, allowing per-function packages and runtime settings.
    // Unknown build steps could replace either the staged sources or the final executable.
    private static void verifyBuild(Path dockerfile, Path staged) throws IOException {
        String manifestCopy = "COPY " + STAGED + "Cargo.toml " + STAGED + "Cargo.lock";
        List<String> instructions = Files.readAllLines(dockerfile).stream()
                .map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .toList();
        if (instructions.contains(manifestCopy + "* ./")) {
            // The fn-init template permits a wildcard, but it must copy only the verified lock.
            try (var matches = Files.newDirectoryStream(staged, "Cargo.lock*")) {
                for (Path match : matches) {
                    if (!match.equals(staged.resolve("Cargo.lock")))
                        throw new GradleException("Unexpected watchdog lock input " + match);
                }
            }
            manifestCopy += "*";
        }
        if (instructions.size() < 12
                || !instructions.getFirst().matches("FROM (docker[.]io/library/)?rust:[0-9.]+-alpine AS watchdog-builder")
                || !instructions.subList(1, 6).equals(List.of(
                        "RUN apk add --no-cache musl-dev",
                        "WORKDIR /build/watchdog",
                        manifestCopy + " ./",
                        "COPY " + STAGED + "src ./src",
                        "RUN cargo build --locked --release && cp target/release/nanofaas-watchdog /watchdog"))
                || !instructions.get(6).matches("FROM (docker[.]io/library/)?alpine:[0-9.]+")
                || !instructions.get(7).matches("RUN apk add --no-cache( [a-zA-Z0-9_.+-]+)+")
                || !instructions.subList(8, 11).equals(List.of(
                        "COPY --from=watchdog-builder /watchdog /usr/local/bin/watchdog",
                        "COPY handler.sh /app/handler.sh",
                        "RUN chmod +x /usr/local/bin/watchdog /app/handler.sh"))
                || instructions.subList(11, instructions.size() - 1).stream()
                        .anyMatch(line -> !(line.startsWith("ENV ") || line.startsWith("EXPOSE ")) || line.endsWith("\\"))
                || !instructions.getLast().equals("ENTRYPOINT [\"/usr/local/bin/watchdog\"]")) {
            throw new GradleException("Expected a locked watchdog build from the staged SDK");
        }
    }
}
