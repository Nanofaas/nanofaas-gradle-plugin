#!/bin/sh
set -eu

assemble=0
if [ "$#" -eq 2 ] && [ "$1" = "--assemble" ]; then
    assemble=1
    shift
elif [ "$#" -eq 2 ] && [ "$2" = "--assemble" ]; then
    assemble=1
    set -- "$1"
fi
if [ "$#" -ne 1 ]; then
    echo "Usage: $0 [--assemble] <nanofaas-rust-worktree>" >&2
    exit 2
fi

plugin_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd -P)
source_root=$(CDPATH= cd -- "$1" && pwd -P)
test -f "$source_root/tools/xtask/Cargo.toml" || { echo "Missing tools/xtask/Cargo.toml: $source_root" >&2; exit 1; }
test -d "$source_root/platform/control-plane/core" || { echo "Missing platform/control-plane/core: $source_root" >&2; exit 1; }
test -f "$source_root/platform/modules/async-queue/Cargo.toml" \
    || { echo "Missing async-queue manifest: $source_root/platform/modules/async-queue" >&2; exit 1; }

temp_root=$(mktemp -d "${TMPDIR:-/tmp}/nanofaas-module-source-check.XXXXXX")
trap 'rm -rf "$temp_root"' EXIT HUP INT TERM
rust_root=$temp_root/partial-rust
mkdir -p "$rust_root"
gradle_project=$temp_root/gradle-project
mkdir -p "$gradle_project"
echo 'nanofaasRole=rust' > "$gradle_project/gradle.properties"
cat > "$gradle_project/settings.gradle" <<EOF
pluginManagement { includeBuild('$plugin_root') }
plugins { id 'io.github.nanofaas.build' }
rootProject.name = 'module-source-verification'
EOF

# Mirror the Rust repository's isolation fixture: retain only descriptors for
# selected modules, while keeping the core, xtask and workspace tooling intact.
python3 - "$source_root" "$rust_root" <<'PY'
from pathlib import Path
import shutil
import sys

source, checkout = map(Path, sys.argv[1:])
selected = {"async-queue"}

def ignore(parent, names):
    parent = Path(parent)
    return [name for name in names if name in {"target", ".git", ".local"} or (
        (parent / name / "module.properties").is_file()
        and name.replace("_", "-") not in selected
    )]

for name in ("Cargo.toml", "Cargo.lock", "rust-toolchain.toml"):
    shutil.copyfile(source / name, checkout / name)
for name in ("clients", "platform", "tools", "scripts", "tests"):
    if (source / name).is_dir():
        shutil.copytree(source / name, checkout / name, ignore=ignore)

ids = sorted(path.parent.name.replace("_", "-") for path in (checkout / "clients").rglob("module.properties"))
ids += sorted(path.parent.name.replace("_", "-") for path in (checkout / "platform").rglob("module.properties"))
if sorted(ids) != ["async-queue"]:
    raise SystemExit(f"partial checkout contains unexpected module descriptors: {ids}")
for path in (checkout / "platform" / "modules").iterdir():
    if path.is_dir() and path.name.replace("_", "-") != "async-queue":
        raise SystemExit(f"partial checkout contains excluded module directory: {path.name}")
PY

# Distribution assembly requires a clean Git provenance record. This partial
# copy is the input snapshot, so give it a private synthetic commit after
# pruning modules and before Gradle creates outputs elsewhere.
git -C "$rust_root" init -q
git -C "$rust_root" add -A
git -C "$rust_root" -c user.name=fixture -c user.email=fixture@example.invalid commit -q -m 'Clean module verification snapshot'

module_dir=$rust_root/platform/modules/async-queue
local_module=$temp_root/local-async-queue
core_version=$(python3 - "$rust_root/Cargo.toml" <<'PY'
import sys
import tomllib
from pathlib import Path

version = tomllib.loads(Path(sys.argv[1]).read_text()).get("workspace", {}).get("package", {}).get("version")
if not isinstance(version, str) or not version:
    raise SystemExit("Cannot read the core workspace version")
print(version)
PY
)
python3 - "$module_dir" "$local_module" "$core_version" <<'PY'
from pathlib import Path
import shutil
import sys

shutil.copytree(Path(sys.argv[1]), Path(sys.argv[2]),
                ignore=shutil.ignore_patterns("target", ".git", ".local"))
# Keep the clone bound to the same core API after moving it outside the checkout.
manifest = Path(sys.argv[2]) / "Cargo.toml"
manifest.write_text(manifest.read_text().replace(
    '"../../control-plane/core/core-services/api"', '"../partial-rust/platform/control-plane/core/core-services/api"'))
descriptor = Path(sys.argv[2]) / "module.properties"
contents = descriptor.read_text().replace("schemaVersion=1\n", "schemaVersion=2\n")
descriptor.write_text(contents + f"requires.core=>={sys.argv[3]}\n")
PY

module_package=$(python3 - "$module_dir/Cargo.toml" <<'PYTHON'
import sys
import tomllib
from pathlib import Path

print(tomllib.loads(Path(sys.argv[1]).read_text())["package"]["name"])
PYTHON
)

module_version=$(python3 - "$rust_root" "$module_dir/Cargo.toml" <<'PY'
import sys
import tomllib
from pathlib import Path

root = Path(sys.argv[1])
manifest = tomllib.loads(Path(sys.argv[2]).read_text())
version = manifest.get("package", {}).get("version")
if isinstance(version, dict) and version.get("workspace"):
    version = tomllib.loads((root / "Cargo.toml").read_text()).get("workspace", {}).get("package", {}).get("version")
if not isinstance(version, str) or not version:
    raise SystemExit("Cannot read the selected module's exact Cargo package version")
print(version)
PY
)

write_recipe() {
    recipe_name=$1
    modules_yaml=$2
    cat > "$temp_root/$recipe_name.yaml" <<EOF
schemaVersion: 3
name: $recipe_name
controlPlane:
  modules: $modules_yaml
  build: {mode: rust, profile: dev}
EOF
}

write_recipe verify-core '[]'
write_recipe verify-async '[async-queue]'
cat > "$temp_root/verify-same-name.yaml" <<EOF
schemaVersion: 3
name: verify-same-name
controlPlane:
  modules:
    - async-queue
    - id: async-queue
      path: local-async-queue
      package: "$module_package"
      version: "$module_version"
  build: {mode: rust}
EOF

run_validation() {
    recipe=$1
    (
        cd "$plugin_root"
        CARGO_NET_OFFLINE=true \
        CARGO_TARGET_DIR="$temp_root/cargo-target" \
            ./gradlew --no-daemon --offline -p "$gradle_project" validateRecipe \
                "-Precipe=$temp_root/$recipe.yaml" "-PnanofaasRustDir=$rust_root"
    ) > "$temp_root/$recipe.log" 2>&1 || {
        cat "$temp_root/$recipe.log" >&2
        return 1
    }
}

run_assembly() {
    recipe=$1
    (
        cd "$plugin_root"
        CARGO_NET_OFFLINE=true \
        CARGO_TARGET_DIR="$temp_root/cargo-target" \
            ./gradlew --no-daemon --offline -p "$gradle_project" assembleRecipe \
                "-Precipe=$temp_root/$recipe.yaml" "-PnanofaasRustDir=$rust_root"
    ) > "$temp_root/$recipe-assemble.log" 2>&1 || {
        cat "$temp_root/$recipe-assemble.log" >&2
        return 1
    }
}

run_validation verify-core
run_validation verify-async
run_validation verify-same-name
sed "s/package: \"$module_package\"/package: \"wrong-module-package\"/" \
    "$temp_root/verify-same-name.yaml" > "$temp_root/verify-wrong-package.yaml"
if run_validation verify-wrong-package 2>/dev/null; then
    echo "Expected the wrong Cargo package name to fail validation" >&2
    exit 1
fi
grep -Fq 'module package name mismatch: expected wrong-module-package' "$temp_root/verify-wrong-package.log" || {
    cat "$temp_root/verify-wrong-package.log" >&2
    exit 1
}
if [ "$assemble" -eq 1 ]; then
    run_assembly verify-core
    run_assembly verify-async
fi

local_module_canonical=$(CDPATH= cd -- "$local_module" && pwd -P)
cat "$temp_root/verify-core.log" "$temp_root/verify-async.log" "$temp_root/verify-same-name.log"
if [ "$assemble" -eq 1 ]; then
    cat "$temp_root/verify-core-assemble.log" "$temp_root/verify-async-assemble.log"
fi
python3 - "$temp_root" "$local_module_canonical" <<'PY'
import sys
from pathlib import Path

logs = Path(sys.argv[1])
core = (logs / "verify-core.log").read_text()
async_module = (logs / "verify-async.log").read_text()
same_name = (logs / "verify-same-name.log").read_text()
assert "modules validate --preset core" in core, "core recipe did not reach xtask"
assert "architecturally valid: (none)" in core
assert "modules validate --modules async-queue" in async_module, "internal async-queue selection did not reach xtask"
assert "architecturally valid: async-queue" in async_module
assert "modules validate --module-sources-file" in same_name, "same-name local source was lost before xtask"
assert f"architecturally valid: async-queue,async-queue@{sys.argv[2]}" in same_name, same_name
print("Gradle-to-xtask module source validation passed.")
PY
if [ "$assemble" -eq 1 ]; then
    python3 - "$gradle_project/build/recipes/verify-core/control-plane/artifact-manifest.json" \
        "$gradle_project/build/recipes/verify-async/control-plane/artifact-manifest.json" <<'PY'
import json
import sys
from pathlib import Path

core = json.loads(Path(sys.argv[1]).read_text())
async_module = json.loads(Path(sys.argv[2]).read_text())
assert core["requestedModules"] == [] and core["effectiveModules"] == []
assert core["moduleSources"] == []
assert async_module["requestedModules"] == ["async-queue"]
assert async_module["effectiveModules"] == ["async-queue"]
assert async_module["moduleSources"][0]["id"] == "async-queue"
assert async_module["moduleSources"][0]["origin"] == "official"
print("Gradle non-publishing Rust assembly passed for core and async-queue.")
PY
fi
