#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_DIR="$ROOT/android"
missing=0

if command -v java >/dev/null 2>&1; then
  JAVA_VERSION="$(java -version 2>&1 | awk -F '"' '/version/ {print $2; exit}')"
  JAVA_MAJOR="${JAVA_VERSION%%.*}"
  if [[ "$JAVA_MAJOR" == 1 ]]; then JAVA_MAJOR="$(echo "$JAVA_VERSION" | cut -d. -f2)"; fi
  if [[ -n "$JAVA_MAJOR" && "$JAVA_MAJOR" -ge 17 ]]; then
    printf 'OK   Java               %s\n' "$JAVA_VERSION"
  else
    printf 'FALTA Java               JDK 17+ necessário (encontrado: %s)\n' "${JAVA_VERSION:-desconhecido}"
    missing=1
  fi
else
  echo 'FALTA Java               Java não encontrado'
  missing=1
fi

if [[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME" ]]; then SDK="$ANDROID_HOME"
elif [[ -n "${ANDROID_SDK_ROOT:-}" && -d "$ANDROID_SDK_ROOT" ]]; then SDK="$ANDROID_SDK_ROOT"
else SDK=''; fi
if [[ -n "$SDK" && -d "$SDK/platforms/android-35" ]]; then
  printf 'OK   Android SDK         %s\n' "$SDK"
else
  echo 'FALTA Android SDK       Android SDK Platform 35 não configurado'
  missing=1
fi
if [[ -n "$SDK" && -d "$SDK/build-tools/35.0.0" ]]; then
  echo 'OK   Build Tools         35.0.0'
else
  echo 'FALTA Build Tools       35.0.0 não instalado'
  missing=1
fi
if command -v gradle >/dev/null 2>&1; then
  printf 'OK   Gradle              %s\n' "$(gradle --version | awk '/^Gradle / {print $2; exit}')"
elif [[ -x "$ANDROID_DIR/gradlew" && -s "$ANDROID_DIR/gradle/wrapper/gradle-wrapper.jar" ]]; then
  echo 'OK   Gradle              Wrapper disponível'
else
  echo 'FALTA Gradle             Instale Gradle 8.11.1 ou gere o Gradle Wrapper'
  missing=1
fi
if command -v adb >/dev/null 2>&1; then echo 'INFO ADB                disponível (opcional para compilar)'
else echo 'INFO ADB                ausente (não impede a compilação; necessário para instalação via cabo)'; fi

if [[ "$missing" -ne 0 ]]; then
  echo 'PREFLIGHT_FAIL: use o workflow .github/workflows/android-apk.yml para provisionar as ferramentas na nuvem.'
  exit 2
fi
bash "$ROOT/tools/build_android.sh"
