# Plano técnico para a versão TOTAL 2.0

## Decisão de arquitetura
Manter a interface web existente como camada de edição, mas não usar o navegador como único motor final. Para os requisitos de Android 16, a versão de produção precisa de um invólucro/app nativo Kotlin (ARM64) com:
- Room para projetos, cenas, falas e estado da fila.
- WorkManager para fila persistente e retomada após reinicialização (com restrições de bateria/rede adequadas).
- MediaCodec/MediaMuxer para codificação e muxagem MP4 H.264 + AAC.
- MediaStore para salvar o resultado na galeria.
- Foreground service durante renderização longa, respeitando as políticas do Android.
- OpenGL ES ou Canvas/Compose para composição de cenas; assets 2D/rigs armazenados localmente.
- TextToSpeech Android como opção de voz offline, sujeito aos pacotes de voz instalados.
- AudioTrack/AudioRecord ou pipeline PCM próprio para mixagem, ducking e sincronização.

## Pipeline de episódio
1. Parse do roteiro em cenas e blocos de diálogo.
2. Resolver personagens, fundos, ações, expressões e falas.
3. Gerar uma timeline com timestamps absolutos.
4. Renderizar cada cena em segmentos temporários curtos.
5. Persistir checksum, duração e estado de cada segmento.
6. Após falha/reinício, validar segmentos já concluídos e continuar os pendentes.
7. Muxar vídeo e áudio para MP4.
8. Verificar duração, streams, tamanho e leitura do arquivo final.
9. Publicar via MediaStore.

## Critérios de aceitação no Galaxy A25 5G
- Teste em Android 16 real, ARM64/Exynos 1280.
- Episódio com 100+ cenas e teste prolongado.
- Reinício forçado em diferentes pontos da fila e retomada sem duplicar segmentos.
- Conferir sincronização A/V no início, meio e fim.
- Verificar uso de RAM, temperatura, armazenamento livre e throttling.
- Validar MP4 em player Android independente e na Galeria.
- Não marcar requisito como concluído sem log e resultado do aparelho real.

## Limites honestos desta entrega
O ambiente de criação deste pacote não fornece um dispositivo Android 16 conectado nem uma cadeia de build Android configurada. Portanto não há APK compilado nem alegação de teste físico. A base web não substitui o motor nativo acima.


## Etapa implementada nesta atualização
- Projeto Android nativo Kotlin em `android/`.
- Integração da interface web existente via WebView/JavaScript bridge.
- Pipeline inicial MP4 H.264 (vídeo-only) com MediaCodec + MediaMuxer.
- Trabalho de renderização persistente via WorkManager.
- Publicação do arquivo na Galeria via MediaStore.
- O motor Android é chamado automaticamente pelo botão Renderizar quando executado no APK; navegador comum mantém fallback WebM.

## Testes desta etapa
- Revisão estática dos arquivos Kotlin, Gradle, Manifest e integração JavaScript.
- Não foi possível executar build Gradle/Android nem teste físico: este ambiente não possui SDK/Gradle wrapper configurado ou Galaxy A25 conectado.
- Nenhum resultado de compatibilidade Android 16 é declarado até build e teste no aparelho.

## Integração de áudio local — implementação de desenvolvimento

Foi adicionado `AudioPipeline.kt` ao motor Android. O pipeline usa o mecanismo
TextToSpeech instalado no Android, sintetiza falas em WAV PCM, posiciona o áudio
na linha do tempo, codifica PCM em AAC-LC com MediaCodec e combina a faixa AAC
com o vídeo H.264 usando MediaExtractor/MediaMuxer.

Formato de roteiro aceito pelo motor:

- `scenes[i].dialogues`: lista de `{ character, text, startMs }` relativa ao início
  da cena. A voz é procurada no personagem cujo `name` corresponde a `character`;
  o campo `voice` deve conter o nome de uma voz instalada no Android.
- `scenes[i].narration`: texto opcional de narração da cena.
- Se uma cena não tiver `dialogues`, seu campo `text` é narrado como fallback.
- `narration`: lista opcional de `{ text, startMs, voiceName }` relativa ao episódio.
- `startMs` é relativo ao início da cena para diálogos e ao episódio para a lista
  global de narração.

A lista de vozes em português disponíveis pode ser consultada pela ponte Android
`getVoices()`. O campo `voice` do personagem escolhe uma voz pelo nome retornado.
A disponibilidade e qualidade do português dependem do mecanismo e dos pacotes TTS
instalados no aparelho. Não há download nem API obrigatórios implementados.

### Limitações ainda abertas

- A interface permite selecionar uma voz instalada para o personagem, mas ainda
  não oferece editor visual para criar/editar falas com timestamps; o formato acima
  pode ser incluído em projetos JSON.
- A renderização visual ainda usa um avatar procedural único, sem rig, lipsync ou
  animação individual por personagem.
- Efeitos sonoros e música de fundo ainda não são misturados; o pipeline atual gera
  fala/narração e silêncio no restante da timeline.
- A duração permanece baseada em `secondsPerScene`; falas maiores que o espaço da
  cena podem ser cortadas. Não há cálculo automático de duração por fala.
- Checkpoints por cena e retomada do ponto exato ainda não foram implementados.
- O arquivo de exemplo em `test-fixtures/` é um roteiro de teste, não um MP4 de
  produção. A geração/inspeção real depende de compilação e execução em Android.
