package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.gradle.api.GradleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JavaModuleSourceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REV = "0123456789012345678901234567890123456789";

    @TempDir
    Path directory;

    @Test
    void resolvesAbsoluteAndRecipeRelativePathsWithStableContentRevision() throws Exception {
        Path recipeDir = Files.createDirectory(directory.resolve("recipes"));
        Path module = Files.createDirectory(recipeDir.resolve("module"));
        Files.writeString(module.resolve("module.properties"), "id=demo\n");
        Files.createDirectories(module.resolve("build")).resolve("ignored.txt");
        Files.writeString(module.resolve("build/ignored.txt"), "first");

        JavaModuleSource relative = resolve("{\"id\":\"demo\",\"path\":\"module\",\"version\":\"1.2.3\"}", recipeDir, directory.resolve("cache"));
        JavaModuleSource absolute = resolve("{\"id\":\"demo\",\"path\":\"" + module + "\",\"version\":\"1.2.3\"}", recipeDir, directory.resolve("cache"));

        assertThat(relative.root()).isEqualTo(module.toRealPath());
        assertThat(relative.origin()).isEqualTo(module.toRealPath().toString());
        assertThat(relative.version()).isEqualTo("1.2.3");
        assertThat(relative.revision()).isEqualTo(absolute.revision());
        assertThat(relative.identity()).isEqualTo("demo@" + module.toRealPath());
    }

    @Test
    void resolvesMavenZipFromHttpsStyleRepositoryLayoutAndCache() throws Exception {
        Path repo = directory.resolve("repo");
        Path archive = repo.resolve("org/example/addon/1.2.3/addon-1.2.3.zip");
        writeZip(archive, "module.properties", "id=addon\n", "src/Main.java", "class Main {}\n");
        JsonNode spec = JSON.readTree("{\"id\":\"addon\",\"registry\":\"" + repo.toUri() + "\",\"package\":\"org.example:addon\",\"version\":\"1.2.3\"}");

        JavaModuleSource source = JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache"));

        assertThat(source.root()).isDirectory();
        assertThat(source.root().resolve("module.properties")).isRegularFile();
        assertThat(source.origin()).isEqualTo(repo.toUri().toString().replaceAll("/$", "") + "/org.example/addon");
        assertThat(source.version()).isEqualTo("1.2.3");
        assertThat(source.revision()).matches("[0-9a-f]{64}").isEqualTo(JavaModuleSource.contentHash(source.root()));
        assertThat(source.identity()).isEqualTo("addon@" + source.origin());
        assertThat(JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache")).root())
                .isEqualTo(source.root());
        Path nextArchive = repo.resolve("org/example/addon/1.2.4/addon-1.2.4.zip");
        writeZip(nextArchive, "module.properties", "id=addon\nversion=1.2.4\n");
        JsonNode newerSpec = JSON.readTree("{\"id\":\"addon\",\"registry\":\"" + repo.toUri()
                + "\",\"package\":\"org.example:addon\",\"version\":\"1.2.4\"}");
        JavaModuleSource newer = JavaModuleSource.resolve(newerSpec, directory.resolve("recipe.yaml"), directory.resolve("cache"));
        assertThat(newer.version()).isEqualTo("1.2.4");
        assertThat(newer.identity()).isEqualTo(source.identity());
        Files.writeString(source.root().resolve("module.properties"), "tampered\n");
        JavaModuleSource rechecked = JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache"));
        assertThat(rechecked.revision()).matches("[0-9a-f]{64}").isNotEqualTo(source.revision());
        assertThat(rechecked.identity()).isEqualTo(source.identity());
    }

    @Test
    void resolvesPinnedLocalGitCheckoutAndRejectsTrackedCacheChanges() throws Exception {
        Path repository = Files.createDirectory(directory.resolve("local-git"));
        git(repository, "init");
        git(repository, "config", "user.email", "test@example.invalid");
        git(repository, "config", "user.name", "Test");
        Files.createDirectories(repository.resolve("module/src"));
        Files.writeString(repository.resolve("module/module.properties"), "id=demo\n");
        Files.writeString(repository.resolve("module/src/Main.java"), "class Main {}\n");
        git(repository, "add", "module");
        git(repository, "commit", "-m", "module");
        String revision = git(repository, "rev-parse", "HEAD").trim();
        JsonNode spec = JSON.readTree("{\"id\":\"demo\",\"git\":\"" + repository.toUri()
                + "\",\"rev\":\"" + revision + "\",\"subdir\":\"module\",\"version\":\"1.0\"}");

        JavaModuleSource source = JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache"));

        assertThat(source.revision()).isEqualTo(revision);
        assertThat(source.root().resolve("src/Main.java")).isRegularFile();
        assertThat(source.identity()).isEqualTo("demo@" + repository.toUri() + "#module");
        Files.createDirectories(source.root().resolve("build"));
        Files.writeString(source.root().resolve("build/last-test"), "generated");
        assertThat(JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache"))).isEqualTo(source);
        Path extra = Files.writeString(source.root().resolve("src/Extra.java"), "class Extra {}");
        assertThatThrownBy(() -> JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache")))
                .isInstanceOf(GradleException.class).hasMessageContaining("untracked sources");
        Files.delete(extra);
        Files.writeString(source.root().resolve("module.properties"), "modified\n");
        assertThatThrownBy(() -> JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache")))
                .isInstanceOf(GradleException.class).hasMessageContaining("tracked modifications");
    }

    @Test
    void rejectsDotSegmentsInMavenCoordinates() throws Exception {
        assertFailure("{\"id\":\"x\",\"registry\":\"https://repo.example/maven\",\"package\":\"..:addon\",\"version\":\"1.0\"}", "group:artifact");
        assertFailure("{\"id\":\"x\",\"registry\":\"https://repo.example/maven\",\"package\":\"org.example:..\",\"version\":\"1.0\"}", "group:artifact");
    }

    @Test
    void rejectsGitCredentialAndUnpinnedOrInvalidRevision() throws Exception {
        assertFailure("{\"id\":\"x\",\"git\":\"https://user:secret@example.com/repo.git\",\"rev\":\"" + REV + "\",\"version\":\"1\"}", "credentials");
        assertFailure("{\"id\":\"x\",\"git\":\"https://example.com/repo.git?depth=1\",\"rev\":\"" + REV + "\",\"version\":\"1\"}", "query parameters");
        assertFailure("{\"id\":\"x\",\"git\":\"https://example.com/repo.git\",\"rev\":\"main\",\"version\":\"1\"}", "40 lowercase");
    }

    @Test
    void rejectsArchiveTraversal() throws Exception {
        Path repo = directory.resolve("bad-repo");
        writeZip(repo.resolve("g/a/1/a-1.zip"), "../escape.txt", "unsafe", "module.properties", "id=a\n");
        JsonNode spec = JSON.readTree("{\"id\":\"a\",\"registry\":\"" + repo.toUri() + "\",\"package\":\"g:a\",\"version\":\"1\"}");

        assertThatThrownBy(() -> JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache")))
                .isInstanceOf(GradleException.class).hasMessageContaining("unsafe path");
        assertThat(directory.resolve("cache/registry").resolve("escape.txt")).doesNotExist();
    }

    private JavaModuleSource resolve(String json, Path recipeDirectory, Path cache) throws Exception {
        return JavaModuleSource.resolve(JSON.readTree(json), recipeDirectory.resolve("recipe.yaml"), cache);
    }

    private void assertFailure(String json, String message) throws Exception {
        JsonNode spec = JSON.readTree(json);
        assertThatThrownBy(() -> JavaModuleSource.resolve(spec, directory.resolve("recipe.yaml"), directory.resolve("cache")))
                .isInstanceOf(GradleException.class).hasMessageContaining(message);
    }

    private static void writeZip(Path path, String... nameAndContents) throws IOException {
        Files.createDirectories(path.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (int i = 0; i < nameAndContents.length; i += 2) {
                zip.putNextEntry(new ZipEntry(nameAndContents[i]));
                zip.write(nameAndContents[i + 1].getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    private static String git(Path directory, String... args) throws Exception {
        java.util.ArrayList<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(directory.toString());
        command.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (var stream = process.getInputStream()) {
            output = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        if (process.waitFor() != 0) throw new IllegalStateException("Git failed: " + output);
        return output;
    }
}
