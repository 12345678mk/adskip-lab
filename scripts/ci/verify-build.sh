#!/usr/bin/env bash
set -euo pipefail
mode=${1:?mode required}
source_dir=${2:?source directory required}
cd -- "$source_dir"
export PINNED_SHA=${PINNED_SHA:-301e7e0a2aeb6ede954dcb93dbf53e56ae45a57d}
mkdir -p ci-reports
case "$mode" in
  prerequisites)
    [[ $(git rev-parse HEAD) == "$PINNED_SHA" ]]
    [[ -z $(git status --porcelain --untracked-files=no) ]]
    [[ -f LICENSE && -f gradle/wrapper/gradle-wrapper.jar ]]
    # Do not inherit any release signing/upload credentials.
    for key in GKD_STORE_FILE GKD_STORE_PASSWORD GKD_KEY_ALIAS GKD_KEY_PASSWORD PLAY_STORE_FILE GKD_GITHUB_COOKIE GITHUB_COOKIE GKD_SERVER_TOKEN; do
      [[ -z ${!key:-} ]] || { printf 'Unexpected release credential variable: %s\n' "$key"; exit 1; }
    done
    java -version 2>&1 | tee ci-reports/java.txt
    java -XshowSettings:properties -version 2>&1 | grep -Eq 'java.specification.version = 21$'
    sdkmanager --version | tee ci-reports/sdkmanager.txt
    sdkmanager --list > ci-reports/sdk-packages.txt
    # Fail before Gradle if the required upstream versions are unavailable.
    # Package repository now names API 37's base platform android-37.0.
    grep -Eq '^[[:space:]]*platforms;android-37\.0[[:space:]]*\|' ci-reports/sdk-packages.txt
    grep -Eq '^[[:space:]]*build-tools;37\.0\.0[[:space:]]*\|' ci-reports/sdk-packages.txt
    sdkmanager 'platforms;android-37.0' 'build-tools;37.0.0' 'platform-tools'
    : "${ANDROID_HOME:?setup-android must expose ANDROID_HOME}"
    [[ -f "$ANDROID_HOME/platforms/android-37.0/android.jar" ]]
    "$ANDROID_HOME/build-tools/37.0.0/aapt2" version | tee ci-reports/aapt2.txt
    bash ./gradlew --version | tee ci-reports/gradle.txt
    ;;
  overlay)
    overlay_dir=../overlays/gkd-app
    [[ -d "$overlay_dir" ]]
    # Only the approved new learning files may be layered over the pinned upstream.
    count=0
    while IFS= read -r -d '' file; do
      rel=${file#"$overlay_dir/"}
      case "$rel" in
        src/commonMain/kotlin/li/gkd/app/learning/*.kt|src/jvmTest/kotlin/li/gkd/app/learning/*.kt|src/jvmTest/kotlin/li/gkd/app/matching/learning/ObservationSessionTest.kt) ;;
        src/commonMain/kotlin/li/gkd/app/ui/learning/LearningPage.kt|src/commonMain/kotlin/li/gkd/app/ui/learning/LearningViewModel.kt|src/jvmTest/kotlin/li/gkd/app/ui/learning/LearningViewModelTest.kt) ;;
        *) printf 'Unexpected overlay: %s\n' "$rel" >&2; exit 1 ;;
      esac
      [[ ! -e "gkd-app/$rel" ]]
      mkdir -p "$(dirname "gkd-app/$rel")"
      cp -- "$file" "gkd-app/$rel"
      count=$((count + 1))
    done < <(find "$overlay_dir" -type f -print0)
    [[ $count -eq 28 ]]
    git apply --check ../patches/transport-test-dependency.patch
    git apply ../patches/transport-test-dependency.patch
    git apply --check --unidiff-zero ../patches/learning-ui-integration.patch
    git -c core.whitespace=trailing-space,space-before-tab,cr-at-eol apply --unidiff-zero --whitespace=error ../patches/learning-ui-integration.patch
    sha256sum ../patches/transport-test-dependency.patch ../patches/learning-ui-integration.patch > ci-reports/build-patch-sha256.txt
    (cd ../overlays; find gkd-app -type f -print0 | sort -z | xargs -0 sha256sum) > ci-reports/learning-overlay-sha256.txt
    ;;
  learning)
    bash ./gradlew --no-daemon --console=plain :gkd-app:compileKotlinJvm :gkd-app:compileTestKotlinJvm 2>&1 | tee ci-reports/learning-compile.txt
    bash ./gradlew --no-daemon --console=plain :gkd-app:jvmTest \
      --tests 'li.gkd.app.learning.*' \
      --tests 'li.gkd.app.ui.learning.LearningViewModelTest' \
      --tests 'li.gkd.app.ui.navigation.AppRouteSerializationTest' 2>&1 | tee ci-reports/learning-tests.txt
    ;;
  tasks)
    bash ./gradlew --no-daemon --console=plain :gkd-app:tasks --all > ci-reports/app-tasks.txt
    bash ./gradlew --no-daemon --console=plain :gkd-android:tasks --all > ci-reports/android-tasks.txt
    grep -Eq '^matchingRegression([[:space:]]|$)' ci-reports/app-tasks.txt
    grep -Eq '^validateStringResources([[:space:]]|$)' ci-reports/app-tasks.txt
    for task in lintGkdDebug assembleGkdDebug; do
      grep -Eq "^${task}([[:space:]]|$)" ci-reports/android-tasks.txt
    done
    ;;
  build)
    bash ./gradlew --no-daemon --console=plain :gkd-app:validateStringResources :gkd-app:matchingRegression :gkd-android:lintGkdDebug :gkd-android:assembleGkdDebug 2>&1 | tee ci-reports/build.txt
    ;;
  artifacts)
    shopt -s nullglob
    apks=(gkd-android/build/outputs/apk/gkd/debug/*.apk)
    [[ ${#apks[@]} -eq 1 && -s ${apks[0]} ]]
    : "${ANDROID_HOME:?missing SDK}"
    "$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --verbose --print-certs "${apks[0]}" > ci-reports/apk-signature.txt
    "$ANDROID_HOME/build-tools/37.0.0/aapt2" dump badging "${apks[0]}" > ci-reports/apk-badging.txt
    grep -Fq "package: name='li.songe.gkd.debug'" ci-reports/apk-badging.txt
    mkdir -p ci-artifacts
    cp -- "${apks[0]}" ci-artifacts/
    cp -- ci-reports/apk-signature.txt ci-reports/apk-badging.txt ci-artifacts/
    printf 'upstream=gkd-kit/gkd\ncommit=%s\nrun=%s\n' "$(git rev-parse HEAD)" "${GITHUB_RUN_ID:-local}" > ci-artifacts/PROVENANCE.txt
    (cd ci-artifacts; sha256sum -- *.apk PROVENANCE.txt apk-signature.txt apk-badging.txt > SHA256SUMS; sha256sum -c SHA256SUMS)
    ;;
  *) printf 'Unknown mode: %s\n' "$mode" >&2; exit 2 ;;
esac
