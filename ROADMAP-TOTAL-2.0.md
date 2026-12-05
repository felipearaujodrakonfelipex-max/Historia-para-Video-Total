# Roteiro técnico — História para Vídeo Total 2.0

## Arquitetura atual

- Interface web local para escrever, organizar e editar cenas.
- Parser que produz segmentos ordenados de narração e diálogo.
- IndexedDB para vários projetos locais.
- APK Android em Kotlin com WebView restrita aos assets locais.
- WorkManager para renderização persistente.
- MediaCodec para H.264 e AAC-LC.
- MediaExtractor/MediaMuxer para montar o MP4.
- MediaStore para publicação na Galeria.

## Correções incorporadas nesta revisão

- Áudio e legendas leem a mesma sequência ordenada de segmentos.
- Timeline considera segmentos e mantém compatibilidade com cenas antigas.
- Falas longas são divididas abaixo do limite de entrada do TextToSpeech.
- WAV valida cabeçalho, limites de chunks RIFF, canais e taxa de amostragem.
- MP4 intercala amostras de áudio/vídeo por timestamp.
- Surface do encoder é liberada mesmo em falha.
- Exportação MediaStore usa IS_PENDING até terminar a cópia.
- Payload grande é salvo em arquivo privado em vez de ser enviado dentro de WorkManager Data.
- WebView bloqueia navegação externa e reduz acesso entre arquivos.
- Projetos têm IDs distintos e podem ser reabertos pelo seletor.
- Service Worker cacheia o parser e não devolve index.html para requisições de scripts.
- Scripts de build selecionam o SDK disponível corretamente.

## Trabalho restante

1. Concluir build automatizado no commit atual.
2. Executar o APK no Galaxy A25 Android 16.
3. Testar vozes pt-BR reais, duração e sincronização A/V.
4. Reduzir o uso de memória do PCM para suportar episódios mais longos.
5. Implementar música, efeitos e sincronização labial.
6. Evoluir personagens procedurais para rigs/animações por personagem.
7. Criar checkpoints por cena, não apenas por etapa.
8. Medir memória, temperatura, armazenamento e estabilidade em episódios longos.

## Critérios de aceitação

Não declarar concluído sem APK compilado no commit atual, renderização real, MP4 reproduzível com faixas H.264/AAC, teste de retomada e validação no dispositivo-alvo.
