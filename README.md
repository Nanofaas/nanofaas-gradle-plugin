# NanoFaaS Gradle Plugin

A Gradle **settings plugin** for building [NanoFaaS](https://github.com/Nanofaas/nanofaas/tree/main)
distributions. It discovers control-plane modules, checks their requirements and
conflicts, composes OpenAPI documents, and validates and assembles YAML recipes.

- Repository: `Nanofaas/nanofaas-gradle-plugin`
- Plugin ID: `io.github.nanofaas.build`
- Implementation artifact: `io.github.nanofaas:nanofaas-gradle-plugin`
- Release: `0.2.1`
- Requirements: **Java 25**, **Gradle 9.7.1** (the included wrapper).
- License: [MIT](LICENSE).

## Apply the plugin

Apply version `0.2.1` from the Gradle Plugin Portal in
**`settings.gradle`**, before the project includes:

```groovy
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id 'io.github.nanofaas.build' version '0.2.1'
}
```

The Java control plane pins the version in `nanofaasGradlePluginVersion`.
Rust, functions and the platform use `nanofaasPluginVersion`.
See [local development](#check-the-published-marker-locally) to test a
plugin build before publishing.

## Multi-repository builds

The plugin requires `nanofaasRole` in the consumer's `gradle.properties`.
Set exactly one role, for example `nanofaasRole=java`. Only the functions
role discovers implementations, using `catalog.yaml`.

| Role | Recipe tasks |
| --- | --- |
| `java`, `rust` | Server and matching CLI. `assembleRecipeCli` selects just the client and its modules. |
| `functions` | Functions and services, including `listRecipeFunctions` for explicit discovery. |
| `platform` | Complete distributions, including mixed recipes. |
| `sdks` | The SDK build owns its lifecycle. No distribution tasks. |

Use [recipe schema v3](src/main/resources/recipes/recipe-v3.schema.json) for Gradle
distributions. Run mixed recipes from the platform checkout. Catalogs and module
descriptors keep their own versions.

For a nonempty output directory without the plugin's ownership marker, only a
valid v2 `distribution.json` in a recognized assembly layout can establish ownership.
Select a fresh directory with `-PrecipeOutput` when upgrading older outputs.

Version 3 permits a server, functions,
services or a combination. It requires work and a matching server for a CLI.
A Java CLI uses `cli.build.mode: jvm`, a Rust CLI uses `rust`.

```yaml
schemaVersion: 3
name: example
functions:
  - name: word-stats
    sdk: python
    container: {image: word-stats}
```

A catalog has `schemaVersion: 1`, a SemVer `version` and an `entries` map
from ID to relative `path`. Mark services with `kind: service`. The functions
catalog declares `sdkRange`, for example `'[1.0.0,2.0.0)'`. The implementation's
`deploy.yaml` may further restrict it. Family directories have a
`function.yaml` with schema version 1, name and description. Each runtime
has its own directory. An SDK entry has `sdk.yaml` with schema version 1,
`id`, `runtime` and a relative `templates` directory. Single entries outside
a catalog declare their own version.

Add `source` to select a different catalog or standalone family.
Use `sdkSource` with an additional `id` to select an SDK origin for the
given toolchain. Each source takes `git`, full commit `rev`, `version` and
optional `subdir`, or a recipe-relative `path` and `version`. Only use trusted
sources. Validation can execute Gradle settings and native dependency tools.
A conflicting dependency fails validation. The recipe never updates a lock.

- Python and Rust use the manifest and Git pin in `uv.lock` or `Cargo.lock`.
- Java, Java Lite, JavaScript, Go and Bash declare `sdkSource` in the
  implementation's `deploy.yaml`. Java uses its own wrapper and a verified
  Gradle composite selected by `NANOFAAS_SDK`. Standalone native builds accept
  either `builder: host` or `builder: container`. Go verifies the module, tag
  and checksum.
  JavaScript checks the prepared npm archive against `npmIntegrity` or
  reproduces the package from the pinned SDK. Bash verifies the watchdog
  image digest or compares staged source files and the builder instructions.

The functions build may supply `gradle/prepare-recipe-inputs.py`. For each
selected non-Java SDK, the plugin runs that script from the calling root
with the implementation directory, Docker context, SDK ID, SDK checkout
and native pin (JSON). An explicit source gets an empty context under
`build/recipe-inputs` so preparation can ignore stale local dependencies.
The plugin checks the resulting context and passes it to Docker. The hook
is never loaded from a selected dependency. Git origins using a filesystem
path, a `file:` URL or a rewritten transport are marked local and cannot
be published.

From the platform, supply component roots explicitly for local development.
The component wrappers must load the same plugin. Only selected components
need a checkout. For a Rust server, substitute `-PnanofaasRustDir` for
`-PnanofaasJavaDir`.

```sh
./gradlew assembleRecipe -Precipe=recipes/local-demo.yaml \
  -PnanofaasPluginDir=/work/nanofaas-gradle-plugin \
  -PnanofaasJavaDir=/work/java -PnanofaasFunctionsDir=/work/functions
```

Platform builds run each delegated wrapper with `--no-daemon`. This isolates
Git transport settings between builds. Explicit transport restrictions still
apply. Use `./gradlew --no-daemon validateRecipe -Precipe=...` to isolate the
top-level build too when diagnosing a checkout failure.

For pinned platform builds, `bom.yaml` schema 1 supplies `sources` keyed by
`java`, `rust`, `functions` and `sdks` with Git URL, full revision and version.
Set `pluginVersion` in the BOM to the exact version used by the build.
The Java pin must match `nanofaasCoreVersion` in `gradle.properties`, and the
Rust pin must match `workspace.package.version` in `Cargo.toml`. Pinned Rust
builds write Cargo outputs to the platform's `build/recipe-cargo/<revision>`.
Component-only builds do not need a BOM. `-PnanofaasSdksDir` is supported for
standalone Java composites whose resolved SDK matches the pin. Local overrides
block publication. The Rust checkout uses v3 distribution recipes with Gradle.
Direct Cargo and xtask builds use explicit module selectors.

Starting with 0.1.12, for a Java server with the built-in
`containerd-deployment-provider`, pass
`-PcontainerdMavenLocal=true -Dmaven.repo.local=/absolute/path/to/staged-m2`
to the platform. The Java build receives these options for validation and
assembly. Relative repository paths resolve from the platform root. Functions,
Rust, CLI-only builds and other provider selections receive neither option.

`validateRecipe` checks the selection without compiling functions.
`assembleRecipe` never pushes. The platform checks the projected recipe
hash, requested components and staged file checksums before writing
`build/recipes/<name>/distribution.json`. Its schema stays at 2 and its recipe
hash covers the original input. Each component carries source information
and `files` with report-relative paths and SHA-256 hashes. Image-only builds
use a null artifact and an empty file list. Rust CLI outputs live under
`cli/` with their own manifest. SDK consumers include `sdkSource`.
Keep `-PrecipeOutput` and `-PrecipeCliOutput` in separate directories. The
plugin rejects identical or nested paths before clearing either one.

On the platform, use `-PrecipeRegistry=registry.example/team` to replace
`registry.repository` and `-PrecipeTag=...` to select the effective tag.
Use `-PrecipeArchitecture=amd64` or `arm64` to select one native Linux
image target per worker. Validation can check either target. Assembly
requires a matching worker and verifies the OS, architecture and image ID
with Docker before writing the report. With the architecture option,
default output paths use `build/recipes-by-architecture/<arch>/<name>`
or `build/recipe-cli-by-architecture/<arch>/<name>`. Explicit
output paths must be unique for each build. These options preserve the
original profile hash. They require plugin 0.1.11 or later.

A v3 Dockerfile service can select an SDK catalog entry directly. For
example, `{name: watchdog, sdk: dockerfile, sdkEntry: bash, container: {image: watchdog}}`
builds the Dockerfile at the pinned Bash SDK entry. Its component source
is the SDK repository. This selection requires the SDK pin in the BOM and
excludes explicit `source` and `sdkSource` overrides.

Only `publishRecipe` pushes. Role-based and v3 builds require a digest from
the push itself. Missing evidence fails the task with `published-unverified`.
For platform recipes with `registry.platforms`, the source build first
assembles every selected component into the Buildx cache. Use a clean
platform checkout and pinned sources. Only after checking all component
reports does it delegate `publishRecipe` to each builder with images.
No local Docker tag is pushed on this path.

Check `distribution.json` for `publication: complete`, the original recipe
hash, each published digest and the manifest digest for every requested
platform. On failure, `publication: incomplete` retains the last verified
receipts. Earlier registry writes cannot be rolled back. Inspect the registry
for any unverified writes before retrying. The released 0.2.1 plugin still
requires separate component publication for multi-platform images.

### Build a standalone native function in Docker

The container builder for standalone Java functions and services is available
from version 0.1.10. Save the following as `native-check.yaml` in a functions
catalog using this version of the plugin.

```yaml
schemaVersion: 3
name: native-check
registry: {repository: "127.0.0.1:5000/nanofaas", tag: local}
functions:
  - name: json-transform
    sdk: java-lite
    build:
      mode: native
      builder: container
      native: {gc: serial, optimization: "3"}
    container: {image: java-lite-json-transform}
```

```sh
./gradlew validateRecipe assembleRecipe -Precipe=native-check.yaml
```

Java, Java Lite and Java services such as `warm-echo` use the component's
Gradle wrapper in a Linux BuildKit stage. The SDK checkout must be clean and
match the pinned commit. The builder receives that commit, the component's
wrapper, Gradle build files, `deploy.yaml`, `buildSrc` and `src`. Keep secrets
out of these inputs. Symbolic links in the selected inputs fail the build.
The builder verifies the SDK composite again and runs `nativeCompile`.
Serial GC uses GraalVM Community. Selecting G1 opts into Oracle GraalVM.

With no `registry.platforms`, the build exports `application` and any sibling
shared libraries to the distribution before packaging the image. With
explicit platforms and an image, Buildx compiles inside each target platform
and the report records an image-only component. Use a builder that supports
the requested Linux architectures. There is no fallback to host compilation.

## Tutorial: build a NanoFaaS distribution

### 1. Get NanoFaaS

```bash
git clone --branch main https://github.com/Nanofaas/nanofaas.git
cd nanofaas
```

Use JDK 25. Check that `pluginVersion` in `bom.yaml` matches
`nanofaasPluginVersion` in `gradle.properties`. Use the version pinned by that checkout.
The platform resolves the control plane from the BOM. For optional function
discovery, check out the [functions catalog](https://github.com/Nanofaas/nanofaas-functions)
at `sources.functions.rev`. In that checkout, run
`git submodule update --init .nanofaas/sdk` and `./gradlew listRecipeFunctions`.
Return to the platform checkout for the remaining steps.
Validating a recipe and building a JVM artifact need no Docker daemon or GraalVM.

### 2. Write a recipe

Create `recipes/tutorial.yaml`:

```yaml
# yaml-language-server: $schema=https://raw.githubusercontent.com/Nanofaas/nanofaas-gradle-plugin/v0.2.1/src/main/resources/recipes/recipe-v3.schema.json
schemaVersion: 3
name: tutorial
controlPlane:
  modules: []
  build:
    mode: jvm
```

This selects a core-only JVM control plane. Replace `modules: []` with an exact
list of module IDs when you need optional features. Requirements and conflicts
are checked before compilation.

### 3. Validate and assemble

```bash
./gradlew validateRecipe -Precipe=recipes/tutorial.yaml
./gradlew assembleRecipe -Precipe=recipes/tutorial.yaml
```

Validation prints the build plan. Assembly writes artifacts and
`distribution.json` under `build/recipes/tutorial/`. There is no container image
in this recipe, so assembly does not invoke Docker.

### 4. Add a container image

With a running Docker daemon, extend the recipe:

```yaml
schemaVersion: 3
name: tutorial
registry:
  repository: ghcr.io/YOUR-ORGANIZATION
  tag: tutorial
controlPlane:
  modules: []
  build: {mode: jvm}
  container: {image: control-plane}
```

```bash
./gradlew validateRecipe -Precipe=recipes/tutorial.yaml
./gradlew assembleRecipe -Precipe=recipes/tutorial.yaml
# Log in to the registry first; this command assembles and then pushes the image.
./gradlew publishRecipe -Precipe=recipes/tutorial.yaml
```

Use `-PrecipeTag=<tag>` to replace the image tag in CI. Native recipes use
`build.mode: native` and need GraalVM on the host, or the NanoFaaS container builder.
The [Java recipe guide](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/main/docs/recipes.md)
covers functions, services, native options, buildx and output ownership.

## Build the Java CLI from a recipe

In a NanoFaaS checkout that supports client contributions, run
`./gradlew assembleRecipeCli -Precipe=recipes/one-shot-local-jvm.yaml`.
The plugin uses the validated Java module selection and packages
`:nanofaas-cli:distZip` under `build/recipe-cli/<name>/`. This target does not
build images, functions, services or the control plane. Server platform checks
still apply to validation and full assembly.

To include the same ZIP in `assembleRecipe`, add this top-level field to a v3
Java recipe.

```yaml
cli:
  build: {mode: jvm}
```

Both modes record the CLI in `distribution.json` under `components` with
`kind: cli`, the ZIP path relative to the report, its size in bytes and a null
image. Full assembly stages the ZIP in `cli/` and omits it by default.

## Java module sources and verification

With a Java recipe, the settings plugin reads only the listed modules. For an
official ID it opens `platform/modules/<id>`, or the corresponding provider
under `platform/modules/deployment-provider/`. A build without a recipe
keeps repository discovery and the existing selectors.

A host opts into enforced verification by setting `nanofaasCoreVersion=x.y.z`
in `gradle.properties`. Its settings register a sibling `:<key>-api` project
for every selected server (the historical `:p2p-api` name is retained).
Official servers and APIs use the core version. Each module owns its server,
`api/` and `cli/` sources and tests, plus `module.properties` and
`cli.properties`. A CLI without commands declares `noop=true` and tests its
empty registration method.

```yaml
schemaVersion: 3
name: fork
controlPlane:
  build: {mode: jvm}
  modules:
    - {id: redis-queue, path: ../redis-queue, version: "1.0.1"}
    - id: autoscaler
      git: https://example.org/team/autoscaler.git
      rev: "0123456789012345678901234567890123456789"
      version: "3.2.0"
```

A path is relative to the recipe. A Git entry may specify a `subdir`.
An external registry source uses `registry: https://example.org/maven` and
`package: org.example:my-module` with an exact version. The Maven artifact
must be a ZIP with the module build and descriptor at its root. Only use
trusted sources because Gradle executes their build scripts. External modules
require a host builder.

For the fork above, the descriptor could contain

```properties
schemaVersion=2
id=autoscaler
version=3.2.0
requires.core=>=0.24.0, <0.25.0
defaultEnabled=false
requires.oneOf=redis-queue
```

A module is identified by its ID and origin. An official requirement resolves
only to its official dependency. An external descriptor can use an unambiguous
ID or an explicit `id@origin`. Strong requirements, one-of alternatives and
conflicts are checked against the selected identities. Weak requirements may
be absent. A fork can use `implementation project(nanofaasModuleApi)` and
`implementation project(nanofaasRequiredApis['redis-queue'])` without
depending on generated Gradle names.

`verifyRecipeModules` runs the host and selected projects' tests and checks
the actual runtime project graph. `assembleRecipe` requires this verification.
`assembleRecipeCli` requires only `verifyRecipeCli`, which exercises selected
CLI contributions. Passing results from a previous run cannot satisfy either
task. The report includes `coreVersion`, `requestedModules`, `effectiveModules`
and `moduleSources` with each module's origin, version and revision.

## Rust control plane

Use `schemaVersion: 3` and `controlPlane.build.mode: rust`. The plugin
delegates the exact module selection and build to the Rust checkout's
`xtask`. Cargo and the Rust toolchain must be on the build host.

To override the Rust checkout, supply a clean directory containing
`xtask/Cargo.toml` and `scripts/stage-control-plane-rootfs.sh`.
Relative paths start at the Gradle project root.

```sh
./gradlew validateRecipe -Precipe=recipe.yaml \
  -PnanofaasRustDir=/work/nanofaas-control-plane-rust
```

The Rust role uses its own project root by default. A platform build
resolves the Rust revision from its BOM unless given a local override.

```yaml
schemaVersion: 3
name: rust-demo
registry: {repository: "127.0.0.1:5000/nanofaas", tag: local-test}
controlPlane:
  modules: []
  build: {mode: rust, profile: release}
  container: {image: control-plane}
```

`validateRecipe` runs `xtask modules validate` on hosts supported by the Rust
toolchain, including macOS. `assembleRecipe` stages
`control-plane/nanofaas-control-plane` and its `artifact-manifest.json`,
and builds an image if `controlPlane.container` is set. Its schema-v2
`distribution.json` identifies the component as `sdk: rust, mode: rust`,
with the Rust source commit, target, profile and binary digest under
`components[].rust`. `publishRecipe` uses the existing registry workflow
and records the pushed image digest. Function and service entries use
their ordinary build settings and SDKs.

The Rust profile defaults to `release`. The image's default command is
`["@/app/launch-args.json"]`. The binary reads that file only for this exact
argument list. Arguments supplied to `docker run` replace the default command.
With `controlPlane.args` omitted, the file binds the API and management
listeners to `0.0.0.0:8080` and `0.0.0.0:8081`. An explicit list replaces
both defaults, including `[]` for no arguments. The plugin also writes
explicit lists to `control-plane/launch-args.json` for host launchers.
The Spring config, JVM arguments and GraalVM build settings are
specific to the Java control-plane modes.

For recipes that include a Rust control-plane image, `stageRecipe`,
`assembleRecipe`, and `publishRecipe` require Linux before any task runs,
including when requested alongside `validateRecipe`. Rust images target the
builder's host architecture. Omit `registry.platforms` for the regular
Docker flow, or give the single host platform for the buildx flow. A
multi-platform recipe with a Rust control plane needs a cross-platform
artifact build.

### Rust module sources and verification

Rust recipes may mix conventional module IDs with explicitly sourced modules.
An ID such as `async-queue` selects that module from the Rust checkout. Objects
select a local path, a pinned Git source or an exact package version from a Cargo
registry:

```yaml
controlPlane:
  modules:
    - async-queue
    - id: custom-autoscaler
      path: ../custom-autoscaler
      version: "2.3.1"
    - id: custom-forecasting
      git: https://example.org/forecasting.git
      rev: "0123456789012345678901234567890123456789"
      version: "1.4.0"
    - id: custom-offload
      registry: company
      package: nanofaas-custom-offload
      version: "1.2.0"
```

Local paths are relative to the recipe file. A local Rust source can specify
`package` to validate the crate name in its Cargo manifest. Git revisions are full lowercase
40-character commit IDs; Git URLs cannot contain a query, fragment or password.
SSH URLs may use the `git` user, for example `ssh://git@example.org/team/module.git`.
Keep registry credentials in Cargo configuration or the build environment, not
in the recipe. A module object requires an exact `version`.

`validateRecipe` sends the full ordered source list to `xtask modules validate`
when any object is present. `assembleRecipe` always asks `xtask build --verify`
to run required core and selected-module checks before producing an artifact.
`assembleRecipeCli` uses the same module selection with `xtask build --cli --verify`.
Rust CLI builds require a control plane with explicit CLI selectors (Rust commit
`751a63d74941eafb0ae52899a6d713e1b32be4e6` or later on main).
To validate Gradle-to-xtask transport against a partial Rust checkout containing
only `platform/core` and `platform/modules/async-queue`, run this from the plugin
checkout after providing its path:

```bash
scripts/verify-rust-module-sources.sh /path/to/partial-nanofaas-control-plane-rust
```

Add `--assemble` to also run `assembleRecipe` for the core and internal
`async-queue` against a clean temporary snapshot. This builds the verified
binary and manifest without publishing an image:

```bash
scripts/verify-rust-module-sources.sh --assemble /path/to/nanofaas-control-plane-rust
```

The verification uses the real `xtask` for the core, the internal
`async-queue`, and an explicit local source with the same ID and exact Cargo
package version. It captures the actual source-file argument as well as running
validation. Assembly mode additionally builds and verifies the core and
`async-queue` binaries without publishing them.

## Module selection without recipes

```bash
./gradlew :control-plane:bootJar -PcontrolPlaneModules=none
./gradlew :control-plane:bootJar -PcontrolPlaneModules=all
./gradlew :control-plane:bootJar -PcontrolPlaneModules=async-queue,k8s-deployment-provider
```

When no selector is supplied, default-enabled modules are selected. The
`NANOFAAS_CONTROL_PLANE_MODULES` environment variable is a fallback to the
`-PcontrolPlaneModules` property. With `-Precipe`, the recipe's exact module list
is authoritative: the selector property is rejected and the environment fallback
is ignored.

A module is a directory under `platform/modules/`, at any depth, holding a
`build.gradle` or `build.gradle.kts` and a `module.properties` descriptor such as:

```properties
schemaVersion=1
id=example
defaultEnabled=false
requires.strong=
requires.weak=
requires.oneOf=
conflicts=
```

The descriptor's `id` names the module, not its directory: it is the Gradle
project `:control-plane-modules:<id>`, the selector value and the recipe entry.
It must be a single lowercase identifier (`[a-z0-9]+(-[a-z0-9]+)*`, not `none` or
`all`) and unique; a duplicate fails naming both directories. For example:

```text
platform/modules/
  sync-queue/                 # :control-plane-modules:sync-queue
    module.properties         # id=sync-queue
    api/build.gradle          # not a module: include it from settings.gradle
  deployment-provider/        # container: no build file, searched
    api/build.gradle          # not a module
    k8s/                      # :control-plane-modules:k8s-deployment-provider
      build.gradle
      module.properties       # id=k8s-deployment-provider
      openapi.yaml
  execution-runtime/build.gradle  # no descriptor: a project, not a module
```

When upgrading a flat layout from 0.1.4, check IDs previously used with
`-PcontrolPlaneModules` or `NANOFAAS_CONTROL_PLANE_MODULES`. For example, change
`metrics_v2` to `metrics-v2` in the descriptor, module references, selectors
and Gradle project paths. The directory can keep its original name.

Discovery descends only through directories without a build file. It stops at
each Gradle project after reading its root `module.properties`, so `api/`, `src/`
and fixtures inside a project are never modules. It skips symbolic links, hidden
directories and any `build/` or `src/` directory. A descriptor without a build
file beside it is an error. Projects without a descriptor, such as API and
structural projects, are included by the consuming `settings.gradle` under their
own paths.

`requires.strong` adds implementation dependencies; `requires.weak` adds
compile-only dependencies. `requires.oneOf` validates that at least one provider
is selected, without adding a dependency. All references must name known modules.
The plugin composes `openapi/core.yaml` with the `openapi.yaml` fragment in each
selected module's directory, when present, for the `:control-plane` project's
resources.

Set `nanofaasExplicitModuleDependencies=true` when modules declare their Gradle
dependencies on contract projects. The plugin still validates descriptor
requirements and selects implementation modules for the control-plane artifact.
The module build scripts supply their own compile and runtime dependencies.

## Repository boundary

This repository owns the Java plugin, its tests and the
[recipe v3 JSON Schema](src/main/resources/recipes/recipe-v3.schema.json).
The schema defines allowed YAML fields and types. The plugin loads it
from its own JAR, so validation works offline.

Packaging a staged control plane requires a checkout with
`packaging/Dockerfile.jvm` or `packaging/Dockerfile.native` for Java, or
`packaging/Dockerfile.rust` and support for the JSON argument file for Rust.
The Rust checkout selected by `-PnanofaasRustDir` supplies its own Dockerfile.
Artifact-only builds need no runtime Dockerfile. The Java native container
builder still uses `tools/native-java/Dockerfile`. With Buildx, its
`recipe-native` stage produces the image directly.

Staged Java functions and services continue to use `deploy/recipes/Dockerfile.jvm`
and `deploy/recipes/Dockerfile.native` from the functions checkout.
Java functions and services use the [native builder](src/main/resources/recipes/native)
packaged in the plugin, so the catalog can build without a server checkout.

Configuration Cache and Isolated Projects are currently declared unsupported.

## Develop locally

```bash
git clone https://github.com/Nanofaas/nanofaas-gradle-plugin.git
cd nanofaas-gradle-plugin
./gradlew build validatePlugins
# Optional advisory analysis, or add -PdeadCodeStrict=true to fail on findings:
./gradlew pmdMain
```

The plugin suite uses temporary fixture projects and a fake Docker executable;
it does not need a NanoFaaS checkout, Docker daemon or registry credentials.
To test a local plugin build, use the platform checkout from the tutorial
as a sibling of the plugin repository.

```bash
cd ../nanofaas
./gradlew validateRecipe -Precipe=recipes/local-demo.yaml \
  -PnanofaasPluginDir="$PWD/../nanofaas-gradle-plugin"
./gradlew test -PnanofaasPluginDir="$PWD/../nanofaas-gradle-plugin"
```

The platform uses `nanofaasPluginDir`. The Java control-plane checkout
uses `nanofaasGradlePluginDir` for the same purpose. Omit the override to
verify the published version.

### Check the published marker locally

```bash
./gradlew publishToMavenLocal
./gradlew -p examples/smoke help
```

The smoke project resolves the plugin marker and its implementation through a
Maven repository and applies the settings plugin without TestKit's injected classpath.

## CI and publishing to the Gradle Plugin Portal

[The workflow](.github/workflows/ci.yml) runs `build`, `validatePlugins`, local Maven
publication and a consumer smoke build for code changes. Documentation-only
edits use the shared documentation check. On `main`, CI can reuse a successful
pull request check for identical merge inputs. When evidence is missing the
checks run again.

A `v*` tag always checks its version against `gradle.properties` and verifies
the checked-out commit. The verification job looks up the latest push to
`main` for that exact SHA in `ci.yml`. It reuses a successful run only if
the same attempt recorded a successful code check in the `verify` job.
This record follows either the build and smoke test or a verified PR merge.
Documentation-only runs, missing evidence and GitHub API errors trigger the
full build and smoke test. Only version tags publish to the Portal after
verification succeeds. The publication job builds from the tagged checkout.

Run `python3 -B -m unittest discover -s scripts` to test the evidence lookup
offline.

One-time setup:

1. Push this repository to `Nanofaas/nanofaas-gradle-plugin` and make its English
   documentation publicly accessible.
2. Create or use a [Plugin Portal account](https://plugins.gradle.org/user/register)
   associated with the NanoFaaS organization and generate API credentials.
3. Add GitHub Actions secrets **`GRADLE_PUBLISH_KEY`** and
   **`GRADLE_PUBLISH_SECRET`** to the repository's `gradle-plugin-portal` environment.
   Configure environment protection rules if desired.

For a release, set `version` in `gradle.properties`, commit and push the changes,
then push a matching version tag:

```bash
git tag v0.2.1
git push origin v0.2.1
```

The workflow rejects a tag whose version differs from `gradle.properties`, checks
that both secrets exist, and runs `publishPlugins` with credentials supplied only
to that step. Pull requests cannot trigger publication. Portal versions are
immutable; use a new version for every release and do not use `SNAPSHOT` versions.
The [Portal publishing guide](https://plugins.gradle.org/docs/publish-plugin)
explains initial manual approval and namespace ownership. A successful upload
may still be awaiting approval before users can resolve the first release.

### Interpreter metadata

JVM recipe identities distinguish `interpreted` (`-Xint`), `c1` and `c2`.
The last `-Xint`/`-Xmixed`/`-Xcomp` selects execution mode; interpretation takes
precedence over `TieredStopAtLevel`, whose last value selects C1 versus full
tiering when JIT is enabled. These values describe configuration, not proof
that a specific application method reached C2.

Use NanoFaaS's existing `-PnanofaasGradlePluginDir=/path/to/this/checkout`
override to verify a local checkout. Reports produced by 0.1.2 are unchanged.
Consumers validating recipe metadata must recognize `interpreted` before
adopting this version. Do not rewrite reports produced by older releases.
