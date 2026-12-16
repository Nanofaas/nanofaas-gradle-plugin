package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class NativeSdkEvidenceTest {
    @TempDir Path temp;

    @Test void replaysNpmPackFromThePinnedCommitEvenWhenTheConsumerLockAndArchiveAgree() throws Exception {
        assumeTrue(java.util.Arrays.stream(System.getenv("PATH").split(java.io.File.pathSeparator))
                .anyMatch(dir -> Path.of(dir, "npm").toFile().canExecute()), "npm required");
        Path sdk = temp.resolve("repo/sdks/javascript");
        Path impl = Files.createDirectories(temp.resolve("function"));
        write(sdk, "sdk.yaml", "id: javascript\n");
        write(sdk, "package.json", """
                {"name":"demo-sdk","version":"1.0.0","files":["dist.js"],"scripts":{"build":"node build.js"}}
                """);
        write(sdk, "package-lock.json", """
                {"name":"demo-sdk","version":"1.0.0","lockfileVersion":3,
                 "packages":{"":{"name":"demo-sdk","version":"1.0.0"}}}
                """);
        write(sdk, "build.js", "require('fs').writeFileSync('dist.js', 'original');");
        run(sdk, "git", "init", "-q");
        run(sdk, "git", "add", ".");
        run(sdk, "git", "-c", "user.name=Tests", "-c", "user.email=t@example.org", "commit", "-qm", "SDK");
        String revision = RecipeCatalog.git(sdk, "rev-parse", "HEAD");
        write(impl, "package.json", "{\"dependencies\":{\"demo-sdk\":\"file:sdk.tgz\"}}");
        write(sdk, "dist.js", "original");
        packAndLock(sdk, impl);
        Files.delete(sdk.resolve("dist.js"));
        verify("javascript", impl, sdk, revision);
        assertThat(sdk.resolve("dist.js")).doesNotExist();

        write(sdk, "dist.js", "substituted");
        packAndLock(sdk, impl);
        assertThatThrownBy(() -> verify("javascript", impl, sdk, revision))
                .isInstanceOf(GradleException.class).hasMessageContaining("SDK prepared archive integrity");
    }

    private void packAndLock(Path sdk, Path impl) throws Exception {
        run(sdk, "npm", "pack", "--silent", "--pack-destination", temp.toString());
        byte[] bytes = Files.readAllBytes(temp.resolve("demo-sdk-1.0.0.tgz"));
        Files.write(impl.resolve("sdk.tgz"), bytes);
        String sri = "sha512-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-512").digest(bytes));
        write(impl, "package-lock.json", """
                {"packages":{"":{"dependencies":{"demo-sdk":"file:sdk.tgz"}},
                "node_modules/demo-sdk":{"version":"1.0.0","resolved":"file:sdk.tgz","integrity":"%s"}}}
                """.formatted(sri));
    }

    @Test void checksEveryStagedWatchdogInputAndTheEffectiveDockerBuild() throws Exception {
        Path sdk = temp.resolve("repo/runtimes/watchdog");
        Path impl = temp.resolve("function");
        Path staged = impl.resolve(".nanofaas/sdk/runtimes/watchdog");
        String revision = "1".repeat(40);
        write(sdk, "sdk.yaml", "id: bash\n");
        for (String file : List.of("Cargo.toml", "Cargo.lock", "src/main.rs", "src/sub/module.rs")) {
            write(sdk, file, "original");
            write(staged, file, "original");
        }
        String docker = """
                FROM docker.io/library/rust:1.100-alpine AS watchdog-builder
                RUN apk add --no-cache musl-dev
                WORKDIR /build/watchdog
                COPY .nanofaas/sdk/runtimes/watchdog/Cargo.toml .nanofaas/sdk/runtimes/watchdog/Cargo.lock ./
                COPY .nanofaas/sdk/runtimes/watchdog/src ./src
                RUN cargo build --locked --release && cp target/release/nanofaas-watchdog /watchdog
                FROM docker.io/library/alpine:3.24
                RUN apk add --no-cache bash jq
                COPY --from=watchdog-builder /watchdog /usr/local/bin/watchdog
                COPY handler.sh /app/handler.sh
                RUN chmod +x /usr/local/bin/watchdog /app/handler.sh
                ENV EXECUTION_MODE=STDIO
                EXPOSE 8080
                ENTRYPOINT ["/usr/local/bin/watchdog"]
                """;
        write(impl, "Dockerfile", docker);
        verify("bash", impl, sdk, revision);
        write(impl, "Dockerfile", docker.replace("Cargo.lock ./", "Cargo.lock* ./"));
        verify("bash", impl, sdk, revision);
        for (String file : List.of("Cargo.toml", "Cargo.lock", "Cargo.lock.extra", "src/main.rs", "src/sub/module.rs", "src/extra.rs")) {
            write(staged, file, "changed");
            assertThatThrownBy(() -> verify("bash", impl, sdk, revision)).as(file)
                    .isInstanceOf(GradleException.class).hasMessageContaining("watchdog");
            Files.delete(staged.resolve(file));
            if (Files.exists(sdk.resolve(file))) write(staged, file, "original");
        }
        for (String changed : List.of(
                docker.replace("--locked ", ""),
                docker.replace("watchdog/src", "foreign/src"),
                docker.replace("RUN cargo", "COPY other ./src\nRUN cargo"),
                docker.replace("--from=watchdog-builder", "--from=foreign"),
                docker + "FROM scratch\n",
                docker + "COPY foreign /usr/local/bin/watchdog\n")) {
            write(impl, "Dockerfile", changed);
            assertThatThrownBy(() -> verify("bash", impl, sdk, revision)).as(changed)
                    .isInstanceOf(GradleException.class).hasMessageContaining("watchdog");
        }
    }

    private void verify(String runtime, Path impl, Path sdk, String revision) {
        String origin = "https://example.org/sdk";
        ObjectNode pin = RecipeCatalog.JSON.createObjectNode().put("git", origin).put("rev", revision).put("version", "1.0.0");
        var metadata = RecipeCatalog.JSON.createObjectNode().put("origin", origin).put("revision", revision).put("version", "1.0.0");
        NativeSdkEvidence.verify(impl, runtime, sdk, temp.resolve("repo"), pin, metadata);
    }

    private static void write(Path dir, String file, String text) throws Exception {
        Files.createDirectories(dir.resolve(file).getParent());
        Files.writeString(dir.resolve(file), text);
    }

    private static void run(Path dir, String... args) throws Exception {
        var builder = new ProcessBuilder(args).directory(dir.toFile()).redirectErrorStream(true);
        builder.environment().put("npm_config_offline", "true");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as(output).isZero();
    }
}
