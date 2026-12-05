# Build Android — História para Vídeo Total 2.0

## Configuração

- JDK 17
- Gradle 8.11.1
- Android Gradle Plugin 8.9.1
- Kotlin 2.1.10
- Android SDK Platform 35
- Build Tools 35.0.0
- minSdk 26 / targetSdk 35

## Build na nuvem

Use o workflow `.github/workflows/android-apk.yml` pela aba Actions. O guia está em [ANDROID-CLOUD-BUILD.md](ANDROID-CLOUD-BUILD.md).

## Build em ambiente com ferramentas instaladas

Na raiz do repositório:

```bash
bash tools/android_preflight.sh
```

O script valida JDK, SDK Platform 35, Build Tools e Gradle antes de executar o build. O APK debug deve aparecer em:

```
android/app/build/outputs/apk/debug/app-debug.apk
```

## Pipeline Android

1. WebView carrega os assets locais.
2. Parser produz segmentos ordenados.
3. MainActivity salva o payload em arquivo privado e agenda WorkManager com apenas o caminho.
4. VideoRenderWorker gera H.264.
5. AudioPipeline sintetiza fala com TextToSpeech, divide textos longos, valida WAV, monta PCM e codifica AAC-LC.
6. MediaExtractor/MediaMuxer unem as faixas.
7. O validador exige H.264/AAC, amostras legíveis e diferença de duração dentro da tolerância.
8. MediaStore publica o arquivo somente depois da cópia.

## Limitações

- Personagens ainda são figuras procedurais simples.
- Sem música, efeitos ou lip-sync.
- PCM usa memória proporcional à duração; episódios muito longos podem ser recusados pelo orçamento de segurança.
- A disponibilidade de vozes depende do mecanismo TTS instalado.
- O código precisa de teste físico no Galaxy A25; build remoto não comprova a execução de codecs.
