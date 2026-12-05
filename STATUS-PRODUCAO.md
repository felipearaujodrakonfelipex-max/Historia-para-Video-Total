# História para Vídeo Total 2.0 — estado real do projeto

Atualizado em 2026-12-05.

| Área | Estado no código | Validação necessária |
|---|---|---|
| Parser | Segmentos ordenados, nomes completos, divisão de falas longas e compatibilidade com projetos antigos | Testes Node e comparação com assets Android |
| Timeline | Usa segmentos ordenados e mantém formato legado | Teste Kotlin isolado; conferir sincronismo real no APK |
| Áudio | TextToSpeech local, divisão pelo limite da API, WAV PCM validado, mixagem PCM e AAC-LC | Executar em Android com vozes pt-BR instaladas |
| Vídeo | MediaCodec AVC, superfície liberada no finally, legendas baseadas nos segmentos | Executar em Android e reproduzir o MP4 |
| Mux MP4 | MediaExtractor + MediaMuxer, amostras intercaladas por timestamp | Gerar e reproduzir MP4 real |
| Exportação | MediaStore com IS_PENDING durante a cópia | Conferir na Galeria do aparelho |
| Roteiros grandes | Payload persistido em arquivo privado; WorkManager recebe apenas caminho | Testar histórias acima de 10 KB e perto do limite configurado |
| WebView | Navegação limitada aos assets locais; acesso universal entre arquivos desativado | Teste de navegação no APK |
| Projetos locais | IDs individuais, autosave serializado e seletor de projetos | Testar fechamento, reabertura, importação e projetos múltiplos |
| Service Worker | Parser incluído no cache; fallback HTML apenas para navegação | Testar offline em navegador HTTPS |
| APK | Workflow de build na nuvem e verificações automatizadas | Aguardar conclusão da execução atual do GitHub Actions |
| Galaxy A25 | Não há teste físico nesta revisão | Instalar, renderizar, reproduzir e medir memória/temperatura |

## Limitações que permanecem

- Personagens são avatares procedurais simples; não há rig avançado ou lip-sync.
- Música e efeitos sonoros ainda não fazem parte do pipeline.
- A duração total de áudio ainda é limitada pelo orçamento de memória disponível para o PCM.
- Vozes e qualidade pt-BR dependem do mecanismo TTS instalado.
- Os testes automatizados não simulam MediaCodec, TextToSpeech ou MediaStore reais.

**Não declarar o projeto concluído** antes de uma execução bem-sucedida do workflow, instalação do APK e reprodução de um episódio real no Android.
