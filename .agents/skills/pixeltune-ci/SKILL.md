---
name: pixeltune-ci
description: >-
  Use this skill when editing .github/workflows/*.yml or diagnosing failed, stuck,
  or slow GitHub Actions builds for the private Saineeee/PixelTune repository.
---

# PixelTune GitHub Actions Runbook

## Repository-Specific Constraints

- **Private runner budget**: GitHub-hosted `ubuntu-latest` runners for private repos have 2 vCPU / 8 GB RAM. Run Gradle with `--no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx4096m -XX:MaxMetaspaceSize=768m -XX:+HeapDumpOnOutOfMemoryError -Dfile.encoding=UTF-8" -Dorg.gradle.parallel=false -Dorg.gradle.daemon=false -Dorg.gradle.java.installations.fromEnv=JAVA_HOME -Pkotlin.compiler.execution.strategy=in-process` so Gradle and Kotlin share one JVM and never leave orphan daemons.
- **Artifact storage quota**: Private Free repos have a **500 MB** artifact quota (recalculated every 6–12 hours). Use short `retention-days` (3 debug / 7 release), `if-no-files-found: error`, default debug uploads to `app-arm64-v8a-debug.apk` + `app-universal-debug.apk` (behind optional `include_all_abis`), and on tag pushes attach APKs directly via `softprops/action-gh-release@v3` while skipping `upload-artifact`.
- **Matching JDK**: `gradle/gradle-daemon-jvm.properties` pins `toolchainVendor=JETBRAINS` and `toolchainVersion=21`. Install `distribution: jetbrains` and `java-version: '21'` via `actions/setup-java@v5` so Gradle does not stall downloading from `api.foojay.io`. **Do not pass `cache-jdk`** (`setup-java@v5` does not accept that input) and **do not set `cache: gradle`** alongside `gradle/actions/setup-gradle@v5`.
- **Caching & action majors**: Stay on open-source `gradle/actions/setup-gradle@v5` (with `cache-cleanup: on-success`), not `@v6` (closed-source caching component). Match `compileSdk = 35` with `android-actions/setup-android@v4` (`packages: 'platform-tools platforms;android-35 build-tools;35.0.0'`).
- **Branches & concurrency**: Default branch is `perf/animation-frame-budget-v3` (keep `build-apk.yml` targeting `[ main, perf/animation-frame-budget-v3 ]` and `phone-debug.yml` as `workflow_dispatch` only). Always set `timeout-minutes` and `concurrency` (guard release tag pushes with `!startsWith(github.ref, 'refs/tags/')`).
- **Release signing hygiene**: Validate all 4 secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), strip whitespace with `tr -d '[:space:]'`, decode to `"$RUNNER_TEMP/release.jks"`, and delete with `if: always()`.

## Verification Checklist

1. **Validate YAML syntax** (PyYAML is not installed on this VM; use Ruby):
   ```bash
   ruby -ryaml -e 'Dir[".github/workflows/*.yml"].sort.each { |f| d = YAML.load_file(f); puts "OK #{f} -> #{d["name"]}" }'
   ```
2. **Verify every pinned action input** against upstream `action.yml`:
   ```bash
   gh api repos/<owner>/<repo>/contents/<path>/action.yml?ref=<tag> --jq '.content' | base64 -d
   ```
3. **Check artifact quota & active runs** before diagnosing failures (never cancel runs or delete artifacts without explicit user approval):
   ```bash
   gh api repos/Saineeee/PixelTune/actions/artifacts?per_page=100 --jq '{total_count, active_bytes: ([.artifacts[] | select(.expired == false) | .size_in_bytes] | add // 0)}'
   gh run list --limit 10 --json databaseId,workflowName,headBranch,status,conclusion,startedAt,updatedAt
   ```
   *(Note: `runAttempt` is not a valid `gh run list --json` field; use `attempt`.)*
