# Testes e verificações — integração de produção 2.0-dev

Data: 2026-12-04

## Testes executados neste ambiente

| Teste | Resultado | O que comprova |
|---|---|---|
| `node --check app.js` | PASSOU | Sintaxe JavaScript da interface |
| `node --check story-parser.js` | PASSOU | Sintaxe do parser automático |
| `node tools/test_story_parser.js` | PASSOU | Duas cenas, dois personagens, falas, narração e horários no parser real |
| `./tools/test_timeline_kotlin.sh` | PASSOU | Compila e executa `EpisodeTimeline.kt` com stubs de JSON; verifica offsets e duração estimada |
| `python3 tools/validate_project.py` | PASSOU | 12 verificações estruturais de integração no código-fonte |
| Sincronização WebView assets | PASSOU | HTML, CSS, JS, parser e manifest copiados para `android/assets/www` |
| Integridade do ZIP | PASSOU após empacotamento | `unzip -t` sem erros |

## Não executados / não comprovados

- Compilação Gradle/APK: não executada; não há Gradle, wrapper Gradle nem Android SDK neste ambiente.
- TextToSpeech Android: não executado; vozes disponíveis e qualidade pt-BR não verificadas.
- MediaCodec AAC/H.264 e MediaMuxer: não executados no Android.
- MP4 de produção: nenhum MP4 foi gerado pelo aplicativo nesta sessão; não há reprodução real nem inspeção de faixas de um arquivo produzido pelo APK.
- Duas vozes distintas: não comprovadas; dependem das vozes portuguesas instaladas no Android.
- Duração/sincronização audiovisual: timeline tem teste Kotlin isolado, mas sincronização real de mídia não foi medida.
- Recuperação: checkpoints por etapa foram implementados no código, mas não foram testados com encerramento forçado/reinicialização.
- Galaxy A25 5G / Android 16 / Exynos 1280: não testado fisicamente.

## Interpretação correta
Os testes aprovados são testes de parser, timeline isolada e verificações estáticas. Eles não substituem um build Android nem uma produção real de MP4 no dispositivo. Não declarar o motor de produção como concluído até executar o APK e reproduzir/inspecionar o arquivo final.
