# História para Vídeo Total 2.0 — estado real da etapa de produção

| Recurso | Implementação no projeto | Teste realizado | Resultado honesto |
|---|---|---|---|
| História inteira → cenas | `story-parser.js`: parágrafos/cenas automáticos | `tools/test_story_parser.js` | **PASSOU no parser**; exige fala no formato `Nome: texto` |
| Identificação de personagens | Extrai nomes de falantes e cria elenco procedural | Teste do parser com Felipe e Naruto | **PASSOU no parser**; não compreende qualquer prosa livre |
| Diálogos e narração | Linhas de falas são estruturadas; texto restante vira narração | Teste do parser | **PASSOU no parser** |
| Vozes locais | `TextToSpeech`, lista de vozes portuguesas e atribuição por personagem | Inspeção estática; sem Android para executar TTS | **Implementado no código, não executado**; duas vozes dependem de duas vozes instaladas |
| AAC | `MediaCodec` com AAC-LC | Inspeção estática | **Implementado no código, não executado** |
| H.264 | `MediaCodec` AVC com Surface | Inspeção estática | **Implementado no código, não executado** |
| Sincronização | `EpisodeTimeline.kt` alimenta render de vídeo e posicionamento das falas | Compilação isolada e teste Kotlin com stubs JSON | **PASSOU para a lógica de timeline**; sincronização audiovisual real não medida |
| MP4 com duas faixas | `MediaMuxer` combina vídeo e AAC; `MediaExtractor` confere tracks | Inspeção estática | **Implementado no código, MP4 real ainda não gerado** |
| Personagens animados | Até três figuras procedurais, movimento de membros/corpo, leve câmera e paletas por cena | Inspeção estática | **Implementado no código**; não é animação avançada nem lip-sync |
| Checkpoints | Arquivos persistentes para etapas completas de vídeo, áudio e mux | Inspeção estática | **Checkpoint por etapa**; não salva cada cena individualmente |
| Exportação para galeria | `MediaStore` em `Movies/HistoriaParaVideoTotal` | Inspeção estática | **Implementado no código, não executado** |
| Teste de episódio | Fixture JSON com duas cenas, dois personagens, falas e narração | Validação estrutural | **Fixture validada**, mas não foi renderizada pelo APK |
| APK | Projeto Gradle Android preparado | Verificação de ferramentas | **Não compilado** |
| Galaxy A25 5G | Otimizações conservadoras: 480p padrão, 24 fps, orçamento de memória | Nenhum teste físico | **Não testado no aparelho** |

## Bloqueios que impedem declarar conclusão

1. Este ambiente não tem Gradle, wrapper Gradle nem Android SDK; não foi possível compilar APK.
2. Sem execução Android, não há MP4 de produção do aplicativo para reproduzir ou inspecionar.
3. O áudio PCM é montado em memória; há limite de segurança calculado pela memória disponível. Episódios muito longos podem ser recusados.
4. Checkpoints são por etapa completa, não por cena. Interrupção durante uma etapa pode exigir refazer essa etapa.
5. Não há música/efeitos sonoros nem sincronização labial.

**Conclusão:** o projeto avançou em integração e testes automatizados de lógica, mas ainda não pode ser chamado de criador de episódios completo e validado. A próxima validação obrigatória é compilar o APK, executar o fixture no Android, reproduzir o MP4 e confirmar H.264/AAC, vozes e sincronização no aparelho-alvo.
