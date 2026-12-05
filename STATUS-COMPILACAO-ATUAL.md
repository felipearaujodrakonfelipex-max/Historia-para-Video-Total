# História para Vídeo Total 2.0 — estado da compilação

Atualizado em 2026-12-05.

## Repositório

- Branch: `main`
- Workflow: `.github/workflows/android-apk.yml`
- Build: Android Gradle Plugin 8.9.1, Kotlin 2.1.10, Gradle 8.11.1, JDK 17, Android SDK Platform 35 e Build Tools 35.0.0.
- Min SDK: 26. Target SDK: 35.
- APK esperado: `android/app/build/outputs/apk/debug/app-debug.apk`.

## O que o workflow faz

1. Faz checkout do commit.
2. Configura JDK 17 e Gradle 8.11.1.
3. Instala Android SDK Platform 35 e Build Tools 35.0.0.
4. Executa verificações JavaScript, parser, validação estrutural e timeline Kotlin.
5. Gera o Gradle Wrapper no runner e compila `:app:assembleDebug`.
6. Verifica assinatura, metadados do APK e classes nativas.
7. Publica o APK e os logs como artefatos.

## Estado atual

A execução mais recente deve ser consultada em [GitHub Actions](https://github.com/felipearaujodrakonfelipex-max/Historia-para-Video-Total/actions). Não use um resultado de commit anterior para afirmar que o commit atual foi compilado.

Se a execução mais recente estiver em andamento ou falhar, o APK atualizado ainda não está comprovado. Se passar, baixe o artefato da própria execução e instale no aparelho para validar TTS, codecs e MediaStore.

## Limite importante

O repositório não versiona o binário `gradle-wrapper.jar`; o workflow gera o wrapper no runner. O APK debug usa assinatura de desenvolvimento automática. Não é uma versão de lançamento assinada comercialmente.
