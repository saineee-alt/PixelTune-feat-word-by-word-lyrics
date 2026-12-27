---
name: pixeltune-build-test
description: >-
  Use this skill when building, compiling, running unit tests, parsing JUnit XML
  results, or looking up Jetpack Compose docs in the PixelTune Android repository,
  especially on memory-constrained machines where gradle.properties' -Xmx6g OOMs,
  Kotlin 2.4 spawns a 2 GB KotlinCompileDaemon, or R8/D8 emits verbose metadata warnings.
---

# PixelTune Build, Test & Docs Runbook

## Constraints

- `gradle.properties` sets `org.gradle.jvmargs=-Xmx6g` and `org.gradle.parallel=true`. Leave it untouched for Android Studio; override on the CLI instead.
- Kotlin `2.4.21` **ignores** `-Dkotlin.daemon.jvm.options=-Xmx1536m` and keeps a separate `KotlinCompileDaemon` at `-Xmx2048m` (~2.36 GB RSS beside Gradle). Pass `-Pkotlin.compiler.execution.strategy=in-process` with `--no-daemon --max-workers=1 -Dorg.gradle.parallel=false` to stay inside a single JVM.
- `kotlin = "2.4.21"` with `agp = "8.13.2"` (R8 `8.13.19`) emits large volumes of benign `WARNING: D8: An error occurred when parsing kotlin metadata` stack traces during dexing/release shrinking. **Run unit tests separately from `assembleDebug` / `assembleRelease`** so real errors are not buried.

## Steps

1. **Unit tests + fast Kotlin compile check** (single JVM, no D8 spam):
   ```bash
   ./gradlew :app:testDebugUnitTest :app:compileDebugKotlin \
     --no-daemon --max-workers=1 \
     -Dorg.gradle.jvmargs="-Xmx3072m -XX:MaxMetaspaceSize=768m -Dfile.encoding=UTF-8" \
     -Dorg.gradle.parallel=false \
     -Pkotlin.compiler.execution.strategy=in-process
   ```
   For narrow iteration, add `--tests "com.saine.pixeltune.presentation.components.lyrics.*"`.

2. **Verify exact JUnit XML totals**:
   ```bash
   python3 -c '
   import glob, xml.etree.ElementTree as ET
   tests = fails = errs = skips = 0
   for p in sorted(glob.glob("app/build/test-results/testDebugUnitTest/TEST-*.xml")):
       r = ET.parse(p).getroot()
       tests += int(r.attrib.get("tests", 0))
       fails += int(r.attrib.get("failures", 0))
       errs += int(r.attrib.get("errors", 0))
       skips += int(r.attrib.get("skipped", 0))
   print(f"TOTAL: tests={tests} failures={fails} errors={errs} skipped={skips}")
   '
   ```

3. **Assemble debug APK** (filtering D8 metadata warning stack traces):
   ```bash
   ./gradlew :app:assembleDebug \
     --no-daemon --max-workers=1 \
     -Dorg.gradle.jvmargs="-Xmx3072m -XX:MaxMetaspaceSize=768m -Dfile.encoding=UTF-8" \
     -Dorg.gradle.parallel=false \
     -Pkotlin.compiler.execution.strategy=in-process \
     2>&1 | grep -v -E "WARNING: D8:|^\s+at (com\.|java\.|org\.)" | tail -n 60
   ```
   Check `PIPESTATUS[0]` (or omit piping when verifying failure exit codes). Outputs live in `app/build/outputs/apk/debug/app-<abi>-debug.apk` and `app-universal-debug.apk`.

## Docs Lookup Fallback

- If `context7` fails to resolve `"Jetpack Compose"` (error code `13`), use `android-cli` (`android docs search ...` / `android docs fetch ...`) for Compose graphics, `Blur`, `Brush`, and AGSL `RuntimeShader` documentation.
