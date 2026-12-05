# Testes — motor e integração 2.0

Atualizado em 2026-12-05.

## Testes automatizados locais

```bash
node --check app.js
node --check story-parser.js
node --check sw.js
node tools/test_story_parser.js
python3 tools/validate_project.py
bash tools/test_timeline_kotlin.sh
```

### O que cobrem

- Parser: cenas, falas, narração, ordem, nomes completos e texto longo.
- Timeline Kotlin: compatibilidade com formato legado, segmentos ordenados, offsets contínuos e divisão de falas.
- Validação Python: presença e integração estática de áudio, vídeo, WebView, WorkManager, MediaStore, assets e workflow.
- Workflow: sincronização dos arquivos web, testes e compilação Android.

## O que não é simulado

Os testes isolados não executam:
- TextToSpeech real nem pacotes de voz;
- MediaCodec H.264/AAC;
- MediaMuxer/MediaExtractor no aparelho;
- publicação e abertura MediaStore;
- comportamento térmico ou consumo de memória no Galaxy A25.

## Validação física obrigatória

1. Instalar APK debug gerado pelo workflow mais recente.
2. Renderizar `test-fixtures/audio-two-scene-episode.json`.
3. Confirmar duas cenas, diálogos e narração na ordem.
4. Reproduzir o MP4 em player independente.
5. Conferir faixas `video/avc` e `audio/mp4a-latm`.
6. Conferir legendas, vozes, duração e item na Galeria.
7. Testar episódio maior e observar memória/temperatura.

Não confundir PASS de teste estático com validação real de áudio/vídeo.
