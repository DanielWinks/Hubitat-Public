---
name: hubitat-package-release
description: Prepare and verify Hubitat Package Manager manifests, repository metadata, generated bundles, and release workflow changes for this repository.
---

# Hubitat Package Release

Use only for packaging, publishing, or release work. New packages should use
standalone Apps and Drivers; libraries and `#include` are legacy maintenance
concerns.

1. Identify the package source files and any intentional legacy dependencies.
2. Create or update `PackageManifests/<PackageName>/packageManifest.json` with
   correct raw GitHub URLs and metadata.
3. Update `repository.json` only for top-level package changes.
4. Inspect the relevant GitHub workflow and preserve its inputs and naming.
5. Never manually edit `Bundles/`; regenerate generated content through the
   established GitHub Actions workflow.
6. Run targeted lint/tests and inspect URLs, paths, secrets, and unrelated
   changes before release.
7. For Sonos Advanced, generate and test all release Groovy assets with
   `cd tests && ./gradlew testSonosRelease`; never upload the development
   Controller/Player in place of their generated copies. Confirm the staged
   test tree is byte-identical to the complete release upload set. The workflow
   orders the primary Controller last among apps and Player first among drivers
   because HPM processes manifest apps before drivers; do not assume the two
   categories can be interleaved. Preserve relative order for other entries,
   check fresh-install/dependency implications, and run the manifest regression
   test after changing this ordering.

Measured SAC compile-time work supports keeping `@CompileStatic`, minimizing
unnecessary `@Field` declarations, and using only the syntax-validated
Groovy 2.4.21 release generator (literal inlining and one constants map). Closure reductions lowered generated
class count but did not show a reliable additional C-7 save-time improvement.
Do not claim performance gains from source/bytecode size alone: benchmark exact
generated artifacts on the C-7, compare changed-source saves, and distinguish
those timings from end-to-end HPM duration.

Preserve namespaces, source paths, mappings, settings, state keys, and public
commands unless the release explicitly includes a migration. Never publish,
tag, create releases, or mutate remote repository state without explicit user
authorization.
