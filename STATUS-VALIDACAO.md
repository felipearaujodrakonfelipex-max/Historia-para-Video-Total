# História para Vídeo Total 2.0 — relatório de validação e conclusão

Data da verificação: 2026-12-04

## Resultado objetivo

**APK: não compilado. MP4 do aplicativo: não produzido. Instalação: não executada. Galaxy A25: não testado.**

O ambiente tem Java 21, Kotlin compiler e FFmpeg/ffprobe, mas não tem Gradle, Android SDK, ADB ou SDK Manager. A tentativa de acessar os repositórios oficiais para obter Gradle/SDK falhou por DNS indisponível. FFmpeg não substitui a execução dos componentes Android `MediaCodec`, `TextToSpeech`, `MediaMuxer` e `MediaStore`.

## Tabela de validação

| Recurso | Implementação no projeto | Teste realizado nesta etapa | Resultado |
|---|---|---|---|
| Gradle Android | AGP 8.9.1, Kotlin 2.1.10, compileSdk/targetSdk 35 | Verificação dos arquivos Gradle; tentativa de preflight | Configuração inspecionada; build bloqueado por ausência de Gradle/SDK |
| Parser de história | `story-parser.js` | `node tools/test_story_parser.js` | PASSOU |
| Verificações estruturais | `tools/validate_project.py` | 12 verificações | 12/12 PASSARAM; são estáticas |
| Timeline Kotlin | `EpisodeTimeline.kt` | `bash tools/test_timeline_kotlin.sh` | PASSOU em compilação/teste isolado |
| H.264 | MediaCodec AVC | Inspeção do código | Não executado em Android |
| TTS local | TextToSpeech | Inspeção do código | Não executado; vozes instaladas desconhecidas |
| AAC | MediaCodec AAC-LC | Inspeção do código | Não executado em Android |
| MP4 combinado | MediaMuxer + MediaExtractor | Validador endurecido para MIME exato, amostras e duração | Código atualizado; não executado sem Android |
| Legendas e cenas | Timeline usada no render | Testes de parser/timeline | Lógica parcial validada; sincronismo audiovisual real não medido |
| Instalação | APK debug | ADB indisponível | Não executada |
| Reprodução do episódio | Fixture de duas cenas | Fixture validada estruturalmente | Não renderizada pelo aplicativo |
| Galaxy A25 5G | Perfil conservador 480p/24fps | Sem dispositivo conectado | Não testado |

## Verificações executadas

```text
node tools/test_story_parser.js       PASS
python3 tools/validate_project.py     PASS — 12/12
bash tools/test_timeline_kotlin.sh    PASS
```

O preflight do Android está em `tools/android_preflight.sh`. Ele verifica os requisitos antes de compilar e verifica a existência do APK após o build.

## O que falta para concluir

1. Disponibilizar um ambiente com JDK 17+, Gradle 8.11.1+, Android SDK Platform 35 e Build Tools.
2. Executar `bash tools/android_preflight.sh`.
3. Instalar `android/app/build/outputs/apk/debug/app-debug.apk` no Galaxy A25.
4. Executar o fixture `test-fixtures/audio-two-scene-episode.json` pelo botão de produção.
5. Reproduzir o MP4 e confirmar áudio audível, duas vozes portuguesas distintas, legendas e duração.
6. Registrar `MediaExtractor` com MIME `video/avc` e `audio/mp4a-latm` e comparar duração de ambas as faixas.

**Não marcar como concluído:** APK, MP4 de demonstração, instalação, áudio audível, vozes diferentes e validação no Galaxy A25. Nenhum desses resultados foi produzido nesta etapa.

## Etapa seguinte — compilação em nuvem preparada (2026-12-04)

Foi adicionada uma rota de compilação real em `.github/workflows/android-apk.yml`:

- JDK Temurin 17;
- Gradle 8.11.1 provisionado pelo `gradle/actions/setup-gradle`;
- Android SDK Platform 35, Build Tools 35.0.0 e Platform Tools provisionados por `android-actions/setup-android`;
- geração do Gradle Wrapper oficial dentro do runner;
- `:app:assembleDebug`, verificação da assinatura debug, metadados do APK e SHA-256;
- publicação do APK e relatório em artefato baixável do GitHub Actions.

Arquivos novos: `ANDROID-CLOUD-BUILD.md`, `tools/build_android.sh`, workflow e `android/gradle/wrapper/gradle-wrapper.properties`.

**Estado desta etapa:** workflow configurado e YAML analisado localmente; os testes independentes do Android foram executados novamente. O workflow remoto ainda não foi iniciado porque este ambiente não está conectado a um repositório GitHub do usuário e não pode publicar o projeto nem acionar Actions em nome dele. Por isso, **nenhum APK foi compilado nesta etapa**. Nenhum MP4 foi produzido pelo aplicativo. A compilação e validação no Galaxy A25 continuam pendentes.

O workflow não exige segredo, chave de API ou assinatura paga. Para runner padrão em repositório público, GitHub informa que o uso de Actions é gratuito; em repositórios privados aplicam-se as cotas do plano e pode haver cobrança acima delas. Consulte a documentação de cobrança do GitHub antes de escolher a visibilidade do repositório.
