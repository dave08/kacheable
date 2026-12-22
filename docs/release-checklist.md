# Release Checklist

Use this before tagging a new public version.

Release tags use the exact Gradle version without a `v` prefix. For example, project version
`0.3.0-alpha06` is tagged `0.3.0-alpha06`, and consumers use that same version. Older `v`-prefixed
tags remain valid historical releases. The `/v/` in JitPack's badge URL is only the version-badge
endpoint and is unrelated to tag naming.

1. Confirm the version in `build.gradle.kts` is new and does not already have a Git tag or JitPack
   build.
2. Run all library tests and publish locally.

   ```bash
   ./gradlew test publishToMavenLocal
   ```

3. Run both standalone consumers against Maven Local.

   ```bash
   ./gradlew -p smoke-tests/publication -PkacheableVersion=0.3.0-alpha06 :run :telemetry:run
   ```

   The root consumer depends only on Lettuce. It checks the public suspend and blocking
   APIs, cache operations, enumeration and delegation. The telemetry consumer depends
   only on the adapters and verifies that a combined binding records a load and a hit.
   Both rely on the published metadata to bring in core and the necessary SDK APIs.

   Run the [performance acceptance comparison](../benchmarks/acceptance/README.md) against the
   previous tag when modifying a hot path. Record mixed results and the affected scenarios.

4. Compile at least one real consumer against the local artifact version.
5. Read the README quick-start examples against the current API.
6. Check `CHANGELOG.md` for the release notes.
7. Verify the release commit on `master` and create an annotated tag with the exact Gradle version.

   ```bash
   git tag -a 0.3.0-alpha06 -m "Kacheable 0.3.0-alpha06"
   ```

8. Push the branch and tag to GitHub together.

   ```bash
   git push --atomic origin master refs/tags/0.3.0-alpha06
   ```

9. Confirm JitPack built the tagged commit and run both consumers with Kacheable
   dependencies resolved exclusively from JitPack.

   ```bash
   ./gradlew -p smoke-tests/publication -PkacheableVersion=0.3.0-alpha06 -Pjitpack :run :telemetry:run --rerun-tasks
   ```

10. Do not move or reuse a published tag. Create a new patch or prerelease version for corrections.
