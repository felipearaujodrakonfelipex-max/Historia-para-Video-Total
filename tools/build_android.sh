#!/usr/bin/env bash
# Reproduz a sequência usada pelo GitHub Actions. Não instala ferramentas sem consentimento.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_DIR="$ROOT/android"
GRADLE_VERSION="8.11.1"

command -v java >/dev/null 2>&1 || { echo 'ERRO: Java 17+ não encontrado.'; exit 2; }
JAVA_VERSION="$(java -version 2>&1 | awk -F '"' '/version/ {print $2; exit}')"
JAVA_MAJOR="${JAVA_VERSION%%.*}"
if [[ "$JAVA_MAJOR" == 1 ]]; then JAVA_MAJOR="$(echo "$JAVA_VERSION" | cut -d. -f2)"; fi
if [[ -z "$JAVA_MAJOR" || "$JAVA_MAJOR" -lt 17 ]]; then
  echo "ERRO: JDK 17+ necessário; encontrado: ${JAVA_VERSION:-desconhecido}"; exit 2
fi

if [[ -z "${ANDROID_HOME:-}" && -z "${ANDROID_SDK_ROOT:-}" ]]; then
  echo 'ERRO: Android SDK ausente. Use o workflow .github/workflows/android-apk.yml para provisioná-lo na nuvem.'
  exit 2
fi
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT}}"
[[ -d "$SDK/platforms/android-35" ]] || { echo 'ERRO: Android SDK Platform 35 não instalado.'; exit 2; }

cd "$ANDROID_DIR"
if [[ ! -x ./gradlew || ! -s gradle/wrapper/gradle-wrapper.jar ]]; then
  command -v gradle >/dev/null 2>&1 || { echo 'ERRO: Gradle não encontrado para gerar o Wrapper. No GitHub Actions ele é provisionado automaticamente.'; exit 2; }
  gradle --no-daemon wrapper --gradle-version "$GRADLE_VERSION" --distribution-type bin
fi
./gradlew --no-daemon --stacktrace clean :app:assembleDebug
APK='app/build/outputs/apk/debug/app-debug.apk'
test -s "$APK"
if command -v apksigner >/dev/null 2>&1; then apksigner verify --verbose "$APK"; fi
printf 'BUILD_OK: %s/%s (%s bytes)\n' "$ANDROID_DIR" "$APK" "$(wc -c < "$APK")"
