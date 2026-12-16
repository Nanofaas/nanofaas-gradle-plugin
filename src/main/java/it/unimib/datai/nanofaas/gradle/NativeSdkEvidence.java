package it.unimib.datai.nanofaas.gradle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.gradle.api.GradleException;
import org.tomlj.Toml;
import org.tomlj.TomlArray;
import org.tomlj.TomlTable;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static it.unimib.datai.nanofaas.gradle.RecipeCatalog.*;

/** Reads the consuming project's dependency and checks it against the acquired SDK. */
final class NativeSdkEvidence {
    private static final String PACKAGE = "nanofaas-sdk";

    private NativeSdkEvidence() { }

    static JsonNode pin(Path implementation,String sdk,JsonNode deploy) {
        if (sdk.equals("python") || sdk.equals("rust")) return locked(implementation,sdk.equals("python"));
        JsonNode declared = deploy.path("sdkSource");
        if (!declared.isObject()) throw new GradleException("Missing project SDK pin in deploy.yaml sdkSource");
        return declared;
    }

    private static ObjectNode locked(Path impl, boolean python) {
        String lockFile = python ? "uv.lock" : "Cargo.lock";
        TomlArray packages = toml(impl,lockFile).getArray("package");
        if (packages == null) throw new GradleException("Missing SDK in " + lockFile);
        var matches = packages.toList().stream().filter(TomlTable.class::isInstance).map(TomlTable.class::cast)
                .filter(p -> PACKAGE.equals(p.getString("name"))).toList();
        if (matches.size() != 1) throw new GradleException("Expected one " + PACKAGE + " in " + lockFile);
        TomlTable p = matches.getFirst();
        String source = p.getString(python ? "source.git" : "source");
        if (source == null) throw new GradleException("Expected a Git SDK dependency in " + lockFile);
        var result = lockSource(source);
        String version = p.getString("version");
        if (version == null) throw new GradleException("Missing SDK version in " + lockFile);
        result.put("version",version);

        TomlTable manifest = toml(impl,python ? "pyproject.toml" : "Cargo.toml");
        TomlTable dependency = manifest.getTable((python ? "tool.uv.sources." : "dependencies.") + PACKAGE);
        if (dependency == null) throw new GradleException("Missing native SDK dependency in project manifest");
        if (python) {
            var dependencies = manifest.getArray("project.dependencies");
            if (dependencies == null || dependencies.toList().stream().noneMatch(value -> value instanceof String s
                    && s.matches("(?i)nanofaas[-_]sdk(?:\\s*[<>=!~;\\[].*)?")))
                throw new GradleException("Missing project dependency nanofaas-sdk");
            equal("SDK subdir",string(dependency,"subdirectory",""),result.path("subdir").asText(""));
        } else if (manifest.contains("patch") || manifest.contains("replace")) {
            throw new GradleException("Cargo dependency overrides cannot attest the locked SDK");
        }
        equal("SDK origin",canonical(string(dependency,"git","")),canonical(required(result,"git")));
        equal("SDK revision",string(dependency,"rev",""),required(result,"rev"));
        return result;
    }

    private static ObjectNode lockSource(String source) {
        try {
            String spec = source.startsWith("git+") ? source.substring(4) : source;
            URI uri = URI.create(spec);
            String base = cleanGit(spec.split("[?#]",2)[0]);
            Map<String,String> params = new HashMap<>();
            for (String pair : (uri.getRawQuery() == null ? "" : uri.getRawQuery()).split("&")) {
                String[] parts = pair.split("=",2);
                if (parts.length != 2 || params.put(parts[0],URLDecoder.decode(parts[1],StandardCharsets.UTF_8)) != null)
                    throw new GradleException("Invalid SDK Git query in lockfile");
            }
            String rev = uri.getFragment();
            if (rev == null || !rev.matches("[0-9a-f]{40}") || !params.getOrDefault("rev","").matches("[0-9a-f]{40}"))
                throw new GradleException("Expected full SDK rev and resolved commit in lockfile");
            equal("SDK revision",params.get("rev"),rev);
            return JSON.createObjectNode().put("git",base).put("rev",rev).put("subdir",params.getOrDefault("subdirectory",""));
        } catch (IllegalArgumentException ex) { throw new GradleException("Invalid Git source in lockfile"); }
    }

    /** Only the calling build can supply the preparation hook, never a dependency. */
    static Path prepareInputs(Path root, Path impl, String sdk, Path sdkRoot, JsonNode pin, boolean external) {
        Path hook = root.resolve("gradle/prepare-recipe-inputs.py");
        if (sdk.equals("java") || sdk.equals("java-lite") || !Files.isRegularFile(hook)) return impl;
        try {
            Path context = impl;
            if (external) {
                Path inputs = Files.createDirectories(root.resolve("build/recipe-inputs"));
                context = Files.createTempDirectory(inputs, sdk + "-");
            }
            command(root, List.of("python3", regular(root, "gradle/prepare-recipe-inputs.py").toString(),
                    impl.toString(), context.toString(), sdk, sdkRoot.toString(), pin.toString()),
                    Map.of("GOWORK", "off"), sdk + " Docker inputs for " + impl.getFileName());
            return context;
        } catch (IOException ex) {
            throw new GradleException("Cannot create isolated Docker context", ex);
        }
    }

    static void verify(Path impl,String sdk,Path sdkDir,Path sdkRoot,JsonNode nativePin,JsonNode metadata) {
        var resolved = JSON.createObjectNode().put("git",required(metadata,"origin"))
                .put("rev",required(metadata,"revision")).put("version",required(metadata,"version"))
                .put("subdir",metadata.path("subdir").asText(""));
        ObjectNode observed = nativePin.deepCopy();
        if (!sdk.equals("python")) {
            // Cargo locates a crate by package identity within the repo; other builders use a catalog pin.
            String selector = nativePin.path("subdir").asText("");
            if (!selector.isEmpty() && !selector.equals(resolved.path("subdir").asText()))
                throw new GradleException("SDK subdir disagrees with selected project pin");
            observed.put("subdir",resolved.path("subdir").asText());
        }
        verifySdk(resolved,observed,null);
        switch (sdk) {
            case "python" -> { /* The uv lock includes the exact package subdirectory. */ }
            case "rust" -> {
                var cargo = toml(sdkDir,"Cargo.toml");
                equal("Cargo crate",PACKAGE,string(cargo,"package.name",""));
                equal("Cargo version",required(metadata,"version"),string(cargo,"package.version",""));
            }
            case "java","java-lite" -> verifyGradle(impl,sdk,sdkRoot,sdkDir,required(metadata,"version"));
            case "javascript" -> verifyNpm(impl,sdkDir,metadata);
            case "go" -> verifyGo(impl, sdkDir, metadata, Map.of("GOWORK", "off"));
            case "bash" -> verifyWatchdog(impl,sdkDir);
            default -> throw new GradleException("Unsupported native SDK " + sdk);
        }
    }

    private static void verifyGradle(Path impl,String sdk,Path sdkRoot,Path sdkDir,String version) {
        Path wrapper = regular(impl,"gradlew");
        try (GradleVerification verification = gradleVerification(sdkRoot, sdkDir, sdk, version)) {
            command(impl, List.of(wrapper.toString(), "-q", "--no-configuration-cache", "--console=plain",
                    "--init-script", verification.init().toString(), VERIFY_TASK), verification.environment(),
                    "Gradle composite SDK selection");
        }
    }

    static final String VERIFY_TASK = "nanofaasVerifySdkSelection";

    record GradleVerification(Path init, Path proof, Map<String, String> environment) implements AutoCloseable {
        @Override public void close() {
            try {
                Files.deleteIfExists(init);
                Files.deleteIfExists(proof);
            } catch (IOException ex) {
                throw new GradleException("Cannot clean up Gradle SDK verification files");
            }
        }
    }

    /** Staging uses the same model check in the Gradle invocation that builds the component. */
    static GradleVerification gradleVerification(Path sdkRoot, Path sdkDir, String sdk, String version) {
        String script = """
                gradle.projectsEvaluated {
                    def project = gradle.rootProject
                    if (project.projectDir.canonicalFile == new File(System.getenv('NANOFAAS_SDK')).canonicalFile) {
                        def sdkProject = project.allprojects.find { it.projectDir.canonicalFile == new File(System.getenv('NANOFAAS_VERIFY_DIR')).canonicalFile }
                        if (sdkProject != null) new File(System.getenv('NANOFAAS_VERIFY_ID')).text = sdkProject.path
                    }
                    project.tasks.register('nanofaasVerifySdkSelection') {
                        doLast {
                            def deps = project.configurations.runtimeClasspath.incoming.resolutionResult.allComponents
                            def sdk = System.getenv('NANOFAAS_VERIFY_SDK')
                            def matches = deps.findAll {
                                (it.moduleVersion?.group == 'io.github.nanofaas' && it.moduleVersion.name == "sdk-${sdk}") ||
                                (it.moduleVersion?.group == 'it.unimib.datai.nanofaas' && it.moduleVersion.name == sdk)
                            }
                            if (matches.size() != 1 || matches[0].moduleVersion.version != System.getenv('NANOFAAS_VERIFY_VERSION'))
                                throw new GradleException('SDK module or version mismatch')
                            def id = matches[0].id
                            if (!(id instanceof org.gradle.api.artifacts.component.ProjectComponentIdentifier))
                                throw new GradleException('Expected an included SDK build')
                            def included = gradle.includedBuilds.find { ":" + it.name == id.build.buildPath }
                            if (included == null || included.projectDir.canonicalFile != new File(System.getenv('NANOFAAS_SDK')).canonicalFile)
                                throw new GradleException('SDK checkout mismatch')
                            def proof = new File(System.getenv('NANOFAAS_VERIFY_ID'))
                            if (!proof.isFile() || proof.text != id.projectPath)
                                throw new GradleException('SDK project directory mismatch')
                        }
                    }
                }
                """;
        try {
            Path init = Files.createTempFile("nanofaas-verify-sdk-", ".gradle");
            Path proof = Files.createTempFile("nanofaas-sdk-project-", ".txt");
            var verification = new GradleVerification(init, proof, Map.of(
                    "NANOFAAS_SDK", sdkRoot.toString(), "NANOFAAS_VERIFY_DIR", sdkDir.toString(),
                    "NANOFAAS_VERIFY_ID", proof.toString(), "NANOFAAS_VERIFY_SDK", sdk, "NANOFAAS_VERIFY_VERSION", version));
            try {
                Files.writeString(init, script);
                return verification;
            } catch (IOException ex) {
                verification.close();
                throw ex;
            }
        } catch (IOException ex) { throw new GradleException("Cannot verify Gradle composite SDK selection"); }
    }

    private static void verifyNpm(Path impl,Path sdkDir,JsonNode source) {
        JsonNode pkg = json(sdkDir,"package.json");
        String name = required(pkg,"name"), version = required(source,"version");
        equal("npm SDK version",version,required(pkg,"version"));
        String dependency = required(json(impl,"package.json").path("dependencies"),name);
        JsonNode packages = json(impl,"package-lock.json").path("packages");
        equal("npm root SDK lock",dependency,required(packages.path("").path("dependencies"),name));
        JsonNode dep = packages.path("node_modules/" + name);
        equal("npm SDK version",version,required(dep,"version"));
        equal("npm archive",dependency,required(dep,"resolved"));
        if (!dependency.startsWith("file:")) throw new GradleException("Expected a prepared SDK npm archive");
        Path archive = regular(impl,dependency.substring(5));
        String digest = archiveIntegrity(archive);
        equal("npm lock integrity",digest,required(dep,"integrity"));
        JsonNode descriptor = optionalYaml(sdkDir, "sdk.yaml");
        String expected = descriptor.has("npmIntegrity") ? required(descriptor, "npmIntegrity")
                : npmIntegrity(sdkDir, required(source, "revision"));
        equal("SDK prepared archive integrity", expected, digest);
    }

    private static String archiveIntegrity(Path archive) {
        try (var stream = Files.newInputStream(archive)) {
            var hash = MessageDigest.getInstance("SHA-512");
            stream.transferTo(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(),hash));
            return "sha512-" + Base64.getEncoder().encodeToString(hash.digest());
        } catch (Exception ex) { throw new GradleException("Cannot verify npm archive integrity"); }
    }

    // Replay the SDK release build without packaging ignored files from a previous build.
    private static String npmIntegrity(Path sdkDir, String revision) {
        try {
            Path temp = Files.createTempDirectory("nanofaas-npm-");
            try {
                Path project = Files.createDirectory(temp.resolve("sdk"));
                Path tar = temp.resolve("source.tar");
                git(sdkDir, "archive", "--format=tar", "--output=" + tar, revision, ".");
                command(project, List.of("tar", "-xf", tar.toString()), Map.of(), "SDK source archive");
                command(project, List.of("npm", "ci", "--no-audit", "--no-fund"), Map.of(), "SDK npm ci");
                command(project, List.of("npm", "run", "build"), Map.of(), "SDK npm build");
                String filename = command(project, List.of("npm", "pack", "--silent", "--pack-destination",
                        temp.toString()), Map.of(), "SDK npm pack").strip();
                return archiveIntegrity(regular(temp, filename));
            } finally {
                try (var paths = Files.walk(temp)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
        } catch (IOException ex) {
            throw new GradleException("Cannot prepare temporary SDK npm build", ex);
        }
    }

    static void verifyGo(Path impl, Path sdkDir, JsonNode source, Map<String, String> environment) {
        String module = jsonCommand(sdkDir,List.of("go","mod","edit","-json"),environment)
                .at("/Module/Path").asText();
        URI uri = URI.create(cleanGit(required(source,"origin")));
        String repo = uri.getHost() + uri.getPath().replaceFirst("\\.git/?$","").replaceFirst("/$","");
        String subdir = source.path("subdir").asText("");
        equal("Go module origin",repo + (subdir.isEmpty() ? "" : "/" + subdir),module);
        String version = "v" + required(source,"version");
        equal("Go module tag revision",required(source,"revision"),git(sdkDir,"rev-parse","refs/tags/"
                + (subdir.isEmpty() ? "" : subdir + "/") + version + "^{commit}"));
        // A temporary alternate module file prevents even a change to the original go.sum during discovery.
        try {
            Path temp = Files.createTempDirectory("nanofaas-go-selection-");
            try {
                Path mod = temp.resolve("verify.mod");
                Files.copy(regular(impl,"go.mod"),mod);
                Path sum = regular(impl,"go.sum");
                Files.copy(sum,temp.resolve("verify.sum"));
                JsonNode selected = jsonCommand(impl,List.of("go","list","-mod=readonly","-modfile=" + mod,
                        "-m","-json",module),environment);
                if (selected.hasNonNull("Replace")) throw new GradleException("Go module replacement changes SDK origin");
                equal("Go module",module,required(selected,"Path"));
                equal("Go version",version,required(selected,"Version"));
                JsonNode downloaded = jsonCommand(impl, List.of("go", "mod", "download", "-modfile=" + mod,
                        "-json", module), environment);
                String checksum = required(downloaded, "Sum");
                if (!Files.readAllLines(sum).contains(module + " " + version + " " + checksum))
                    throw new GradleException("Missing or incorrect Go SDK checksum");
            } finally {
                Files.deleteIfExists(temp.resolve("verify.mod"));
                Files.deleteIfExists(temp.resolve("verify.sum"));
                Files.deleteIfExists(temp);
            }
        } catch (IOException ex) { throw new GradleException("Cannot verify Go module selection"); }
    }

    private static void verifyWatchdog(Path impl,Path sdkDir) {
        JsonNode descriptor = optionalYaml(sdkDir, "sdk.yaml");
        if (!descriptor.has("watchdogDigest")) {
            WatchdogSource.verify(impl, sdkDir);
            return;
        }
        String digest = required(descriptor, "watchdogDigest");
        if (!digest.matches("sha256:[0-9a-f]{64}")) throw new GradleException("Expected immutable watchdog image digest");
        try {
            var verifiedStages = new HashSet<String>();
            boolean pinned = false;
            String stage = "";
            for (String line : Files.readAllLines(regular(impl,"Dockerfile"))) {
                String[] words = line.strip().split("\\s+");
                if (words.length >= 2 && words[0].equalsIgnoreCase("FROM")) {
                    pinned = words[1].endsWith("@" + digest) || verifiedStages.contains(words[1]);
                    stage = words.length == 4 && words[2].equalsIgnoreCase("AS") ? words[3] : "";
                    if (pinned && !stage.isEmpty()) verifiedStages.add(stage);
                } else if (words.length == 4 && words[0].equalsIgnoreCase("COPY")
                        && words[1].startsWith("--from=") && verifiedStages.contains(words[1].substring(7))
                        && words[2].endsWith("/watchdog") && words[3].endsWith("/watchdog")) {
                    pinned = true;
                    if (!stage.isEmpty()) verifiedStages.add(stage);
                }
            }
            if (!pinned) throw new GradleException("Missing pinned watchdog image " + digest);
        } catch (IOException ex) { throw new GradleException("Cannot verify watchdog Dockerfile"); }
    }

    private static JsonNode jsonCommand(Path dir,List<String> args,Map<String,String> env) {
        String output = command(dir,args,env,args.getFirst() + " module selection");
        try { return JSON.readTree(output); }
        catch (IOException ex) { throw new GradleException("Invalid module selection"); }
    }

    private static String command(Path dir,List<String> args,Map<String,String> env,String description) {
        try {
            var builder = new ProcessBuilder(args).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().putAll(env);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
            if (process.waitFor() != 0) throw new GradleException("Cannot verify " + description);
            return output;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new GradleException("Interrupted verifying " + description);
        } catch (IOException ex) { throw new GradleException("Cannot run " + description); }
    }

    private static String string(TomlTable table,String key,String fallback) {
        return table.getString(key,() -> fallback);
    }

    private static TomlTable toml(Path root,String file) {
        try {
            var result = Toml.parse(regular(root,file));
            if (result.hasErrors()) throw new GradleException("Invalid " + file);
            return result;
        } catch (IOException ex) { throw new GradleException("Cannot read " + file); }
    }

    private static JsonNode json(Path root,String file) {
        try { return JSON.readTree(regular(root,file).toFile()); }
        catch (IOException ex) { throw new GradleException("Cannot read " + file); }
    }
}
