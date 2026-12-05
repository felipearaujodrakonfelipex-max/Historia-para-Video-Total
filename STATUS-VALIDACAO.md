# Relatório de validação — História para Vídeo Total 2.0

Data: 2026-12-05.

## Escopo

Foram revisados parser, interface, persistência local, Service Worker, ponte WebView, envio de payload ao WorkManager, timeline, TTS, WAV, AAC, H.264, mux MP4, publicação MediaStore, Gradle, scripts e workflow.

## Testes automatizados

Execute na raiz:

```bash
node --check app.js
node --check story-parser.js
node --check sw.js
node tools/test_story_parser.js
python3 tools/validate_project.py
bash tools/test_timeline_kotlin.sh
```

- O teste Node cobre ordem dos segmentos, timestamps, nomes completos e divisão de texto longo.
- O teste Kotlin compila a timeline real com stubs JSON e verifica offsets, duração e divisão de falas.
- A validação Python verifica integrações estáticas; ela não executa APIs Android.
- O workflow remoto executa também verificações de sincronização entre os assets web e os arquivos da raiz, além de compilar o APK.

## Estado da validação Android

A última rodada de commits está sendo validada pelo GitHub Actions. Consulte [Actions](https://github.com/felipearaujodrakonfelipex-max/Historia-para-Video-Total/actions) para ver o resultado da execução mais recente.

Uma execução de CI aprovada confirma compilação e verificações do pacote, mas não confirma:
- TTS audível ou vozes distintas no Galaxy A25;
- sincronização real entre fala, legenda e imagem;
- reprodução do MP4 em players independentes;
- estabilidade térmica e uso de memória em episódios longos;
- salvamento correto na Galeria após uso prolongado.

## Critério para declarar pronto

1. Workflow termina com sucesso no commit atual.
2. APK debug é baixado e instalado.
3. Fixture de duas cenas é renderizada no aparelho.
4. MP4 reproduz áudio e vídeo, com faixas H.264/AAC válidas.
5. Legendas acompanham a ordem das falas e narração.
6. Arquivo aparece na Galeria e abre por sua URI MediaStore.
7. Um episódio longo é testado sem travamento ou corrupção.

Até esses passos serem executados, o status é **código revisado e em validação**, não produto final certificado.
