# Build Android — História para Vídeo Total 2.0-dev

## Requisitos
- Android Studio recente (AGP 8.9.1 / Kotlin 2.1.10)
- JDK 17
- Android SDK Platform 35
- Dispositivo Android 16 (API 36) recomendado para validação

## Compilar
Na pasta `android/`:

```bash
gradle :app:assembleDebug
```

O APK de depuração será gerado em `android/app/build/outputs/apk/debug/app-debug.apk`.

Este pacote não inclui `gradlew` nem Android SDK. O ambiente em que esta atualização foi preparada também não tem Gradle instalado; por isso o APK não foi compilado.

## Pipeline integrado no código
1. A WebView carrega a interface local e `story-parser.js`.
2. Linhas no formato `Personagem: fala` são transformadas em diálogos; linhas restantes do parágrafo viram narração.
3. `EpisodeTimeline` calcula o início e a duração de cada cena, incluindo tempo estimado de fala e narração.
4. `VideoRenderWorker` desenha cenas e personagens procedurais e codifica H.264 com MediaCodec.
5. `AudioPipeline` solicita síntese local ao TextToSpeech, mistura PCM na timeline e codifica AAC-LC com MediaCodec.
6. `MediaMuxer` combina as faixas; `MediaExtractor` verifica a presença de áudio e vídeo.
7. `MediaStore` publica o MP4 em `Movies/HistoriaParaVideoTotal`.

## Recuperação
Os arquivos completos de vídeo e áudio de cada etapa ficam em `filesDir/episode-work/<work-id>/`. Ao reexecutar o mesmo Worker após encerramento do processo, etapas já concluídas e validadas podem ser reutilizadas. Isso é checkpoint por etapa (vídeo/áudio/mux), **não** checkpoint por cena. Se o processo for interrompido no meio da codificação de vídeo ou áudio, aquela etapa precisa recomeçar.

## Limitações
- O parser automático reconhece falas no formato `Nome: texto`; não interpreta com confiabilidade diálogos em prosa livre ou apenas entre aspas.
- Vozes diferentes dependem de haver mais de uma voz portuguesa instalada no mecanismo TTS. Se houver apenas uma, o aparelho repetirá a mesma voz.
- O renderizador usa personagens procedurais simples (cor, cabeça, tronco, membros e movimento básico), sem rig avançado, sincronização labial ou expressões detalhadas.
- Música de fundo e efeitos sonoros ainda não são integrados.
- O PCM da timeline é mantido em memória, com uma verificação de orçamento. Episódios muito longos podem exceder a memória segura disponível e serão recusados em vez de provocar alocação descontrolada.
- A saída do navegador continua sendo WebM; MP4 com áudio é o caminho do APK Android.

Nenhuma dessas funções é considerada validada em dispositivo até o APK ser compilado e o episódio de teste ser reproduzido no Android.

## Pré-verificação e validação mais estrita

Execute `bash tools/android_preflight.sh` na raiz do projeto. O script verifica Java, Gradle, ADB e SDK antes de iniciar `:app:assembleDebug`; se o APK for criado, confirma o arquivo e tenta verificar a assinatura com `apksigner`.

O Worker também foi endurecido: a validação do MP4 final agora exige os MIME types exatos `video/avc` e `audio/mp4a-latm`, verifica se cada faixa contém uma amostra legível e compara as durações declaradas (tolerância máxima de 1 segundo para priming/padding do AAC). Isso é uma validação implementada no código; só será executada quando o app rodar em Android.

## Resultado da tentativa neste ambiente (2026-12-04)

- Java: disponível, OpenJDK 21.0.12.
- Kotlin compiler: disponível.
- FFmpeg/ffprobe: disponíveis, mas não substituem os codecs e serviços Android usados pelo aplicativo.
- Gradle: ausente.
- Android SDK / `ANDROID_HOME` / `ANDROID_SDK_ROOT`: ausentes.
- ADB / SDK Manager: ausentes.
- A tentativa de alcançar os repositórios oficiais para baixar Gradle/SDK falhou por resolução DNS indisponível.
- `tools/android_preflight.sh`: deve encerrar com `PREFLIGHT_FAIL` neste ambiente; não há build APK executável aqui.

Não foi gerado APK nem MP4 pelo aplicativo nesta etapa. Para concluir a validação, é necessário executar o preflight e o build em um ambiente com Gradle 8.11.1+, JDK 17+, Android SDK Platform 35 e Build Tools instalados; depois instalar o APK no Galaxy A25 com ADB ou transferi-lo para o aparelho e executar o fixture de duas cenas.

## Compilação em nuvem

Para compilar sem instalar ferramentas no telefone, use `.github/workflows/android-apk.yml`. O passo a passo para publicar o código e baixar o artefato APK está em `ANDROID-CLOUD-BUILD.md`. O workflow instala JDK 17, Gradle 8.11.1 e Android SDK Platform 35/Build Tools 35.0.0, gera o Gradle Wrapper e executa `:app:assembleDebug`.
