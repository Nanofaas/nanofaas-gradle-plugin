# NanoFaaS Gradle Plugin

A Gradle **settings plugin** for building [NanoFaaS](https://github.com/Nanofaas/nanofaas)
distributions. It discovers control-plane modules, checks their requirements and
conflicts, composes OpenAPI documents, and validates and assembles YAML recipes.

- Repository: `Nanofaas/nanofaas-gradle-plugin`
- Plugin ID: `io.github.nanofaas.build`
- Implementation artifact: `io.github.nanofaas:nanofaas-gradle-plugin`
- Release: `0.1.5`
- Requirements: **Java 25**, **Gradle 9.7.1** (the included wrapper).
- License: [MIT](LICENSE).

The Java packages retain `it.unimib.datai.nanofaas.gradle` from the original implementation.
The published plugin ID replaces the unpublished, repository-local
`it.unimib.datai.nanofaas.control-plane-modules` ID.
Version `0.1.0` was submitted under `io.github.nanofaas.control-plane-modules`;
from `0.1.1`, use `io.github.nanofaas.build`. The Maven implementation coordinates
remain unchanged. The new ID requires its own Portal approval.

## Apply the plugin

Apply version `0.1.5` from the Gradle Plugin Portal in
**`settings.gradle`**, before the project includes:

```groovy
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id 'io.github.nanofaas.build' version '0.1.5'
}
```

This plugin follows the NanoFaaS repository layout; it does not turn an arbitrary
Java project into a FaaS platform. NanoFaaS pins the plugin version through
`nanofaasGradlePluginVersion` in its `gradle.properties`.
The first Portal release is a prerequisite for builds that use the published ID.
For development or before that release, use the local checkout instructions below.

## Tutorial: build a NanoFaaS distribution

### 1. Get NanoFaaS

```bash
git clone https://github.com/Nanofaas/nanofaas.git
cd nanofaas
./gradlew listRecipeFunctions
```

Use a NanoFaaS revision that consumes this plugin version. The catalog lists the
function and service implementations available in that checkout.
Validating a recipe and building a JVM artifact need no Docker daemon or GraalVM.

### 2. Write a recipe

Create `recipes/tutorial.yaml`:

```yaml
# yaml-language-server: $schema=https://raw.githubusercontent.com/Nanofaas/nanofaas-gradle-plugin/v0.1.5/src/main/resources/recipes/recipe-v2.schema.json
schemaVersion: 2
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
schemaVersion: 2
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
The complete [recipe guide](https://github.com/Nanofaas/nanofaas/blob/main/docs/recipes.md)
covers functions, services, native options, buildx and output ownership.

## Build the Java CLI from a recipe

In a NanoFaaS checkout that supports client contributions, run
`./gradlew assembleRecipeCli -Precipe=recipes/one-shot-local-jvm.yaml`.
The plugin uses the validated Java module selection and packages
`:nanofaas-cli:distZip` under `build/recipe-cli/<name>/`. This target does not
build images, functions, services or the control plane. Server platform checks
still apply to validation and full assembly.

To include the same ZIP in `assembleRecipe`, add this top-level field to a v2
Java recipe.

```yaml
cli:
  build: {mode: jvm}
```

Both modes record the CLI in `distribution.json` under `components` with
`kind: cli`, the ZIP path relative to the report, its size in bytes and a null
image. Full assembly stages the ZIP in `cli/` and omits it by default.

## Rust control plane in a mixed recipe (0.1.4)

Use `schemaVersion: 2` and `controlPlane.build.mode: rust`. The plugin
delegates the exact module selection and build to the Rust checkout's
`xtask`. Cargo and the Rust toolchain must be on the build host. By
default the checkout is `../nanofaas-rust` relative to the Gradle project.
Use `-PnanofaasRustDir=/path/to/nanofaas-rust` to select a clean checkout
that contains `scripts/stage-control-plane-rootfs.sh`.

```yaml
schemaVersion: 2
name: rust-demo
registry: {repository: "127.0.0.1:5000/nanofaas", tag: local-test}
controlPlane:
  modules: []
  build: {mode: rust, profile: release}
  container: {image: control-plane}
```

`validateRecipe` runs `xtask modules validate`. `assembleRecipe` stages
`control-plane/nanofaas-control-plane` and its `artifact-manifest.json`,
and builds an image if `controlPlane.container` is set. Its schema-v2
`distribution.json` identifies the component as `sdk: rust, mode: rust`,
with the Rust source commit, target, profile and binary digest under
`components[].rust`. `publishRecipe` uses the existing registry workflow
and records the pushed image digest. Function and service entries use
their ordinary build settings and SDKs.

The Rust profile defaults to `release`. Set `controlPlane.args` to supply
exact process arguments in place of the image defaults. The default image
command binds API and management ports on 8080 and 8081, respectively.
Explicit args are also staged in `control-plane/launch-args.json` for
a host launcher. The mode accepts Rust CLI arguments through `args`.
The Spring config, JVM arguments and GraalVM build settings are
specific to the Java control-plane modes.

Rust images are built on Linux for the host's architecture. Omit
`registry.platforms` for the regular Docker flow, or give the single
host platform for the buildx flow. A multi-platform recipe with a Rust
control plane needs a cross-platform artifact build.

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
[recipe v1](src/main/resources/recipes/recipe-v1.schema.json) and
[recipe v2](src/main/resources/recipes/recipe-v2.schema.json) **JSON Schemas**.
Schemas define allowed YAML fields and types. They are packaged in the plugin JAR
and loaded locally; validation never downloads a schema. Version 1 remains supported.

**Dockerfiles remain in NanoFaaS.** The plugin reads `deploy/recipes/Dockerfile.jvm`
and `deploy/recipes/Dockerfile.native` from the consuming checkout. The shared
native builder remains `tools/native-java/Dockerfile`, with its companion scripts
and empty Maven context. These files express NanoFaaS packaging and runtime policy.
Tests of NanoFaaS's real module descriptors and warm-echo build scripts also remain
in NanoFaaS, under `tools/build-tests`.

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
To try changes in a sibling NanoFaaS checkout, without publishing:

```bash
cd ../nanofaas
./gradlew validateRecipe -Precipe=recipes/local-demo.yaml \
  -PnanofaasGradlePluginDir=../nanofaas-gradle-plugin
./gradlew test -PnanofaasGradlePluginDir=../nanofaas-gradle-plugin
```

The override is explicit; ordinary builds resolve the pinned Portal release.
You can persist the override as `nanofaasGradlePluginDir=/absolute/path/to/checkout`
in your **user-level** `~/.gradle/gradle.properties` while developing both repositories.

### Check the published marker locally

```bash
./gradlew publishToMavenLocal
./gradlew -p examples/smoke help
```

The smoke project resolves the plugin marker and its implementation through a
Maven repository and applies the settings plugin without TestKit's injected classpath.

## CI and publishing to the Gradle Plugin Portal

[The workflow](.github/workflows/ci.yml) runs `build`, `validatePlugins`, local Maven
publication and a consumer smoke build on main pushes, pull requests and `v*` tags.
Only version tags publish to the Portal, after verification succeeds.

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
git tag v0.1.5
git push origin v0.1.5
```

The workflow rejects a tag whose version differs from `gradle.properties`, checks
that both secrets exist, and runs `publishPlugins` with credentials supplied only
to that step. Pull requests cannot trigger publication. Portal versions are
immutable; use a new version for every release and do not use `SNAPSHOT` versions.
The [Portal publishing guide](https://plugins.gradle.org/docs/publish-plugin)
explains initial manual approval and namespace ownership. A successful upload
may still be awaiting approval before users can resolve the first release.

For the initial extraction, publish and wait for `0.1.2` to become available
**before merging the NanoFaaS consumer migration**: NanoFaaS `main` builds
recipes with `build.native.maxHeap` and Rust functions that share a Dockerfile
through symbolic links, and `0.1.1` supports neither. Until then use the
explicit local checkout override above. Creating the workflow does not publish a
release or configure the secrets automatically.

### Interpreter metadata (0.1.3)

JVM recipe identities distinguish `interpreted` (`-Xint`), `c1` and `c2`.
The last `-Xint`/`-Xmixed`/`-Xcomp` selects execution mode; interpretation takes
precedence over `TieredStopAtLevel`, whose last value selects C1 versus full
tiering when JIT is enabled. These values describe configuration, not proof
that a specific application method reached C2.

Use NanoFaaS's existing `-PnanofaasGradlePluginDir=/path/to/this/checkout`
override to verify a local checkout. Reports produced by 0.1.2 are unchanged.
Consumers validating recipe metadata must recognize `interpreted` before
adopting this version. Do not rewrite reports produced by older releases.
