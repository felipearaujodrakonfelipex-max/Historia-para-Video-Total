# História para Vídeo Total 2.0

Projeto de código aberto para escrever histórias, organizá-las em cenas e produzir um vídeo localmente. A interface principal é web e o projeto inclui um motor Android nativo em Kotlin.

## Recursos implementados

- Interface em português, adaptada para celular.
- Parser de histórias em parágrafos/cenas e falas no formato `Personagem: texto`.
- Segmentos ordenados de narração e diálogo, com timestamps estimados.
- Elenco com nome, cor e seleção de voz local.
- Edição de cenas, linha do tempo e pré-visualização.
- Salvamento de vários projetos locais em IndexedDB, com seletor para reabri-los.
- Importação/exportação de projetos JSON.
- Renderização alternativa WebM por Canvas + MediaRecorder no navegador.
- No APK Android: WorkManager, MediaCodec H.264, motor Piper nativo, AAC-LC, MediaMuxer e publicação MP4 pela MediaStore.
- Service Worker com cache offline do parser e dos arquivos web.

## Limitações reais

Esta versão ainda não é o produto TOTAL final:
- Os personagens do motor Android são figuras procedurais simples (até três por cena), não animações avançadas com rig.
- Não há sincronização labial, música de fundo nem efeitos sonoros.
- O perfil Piper Miro High é uma voz pt-BR única; o modelo não fornece múltiplos timbres independentes para cada personagem.
- O PCM de áudio é mantido em memória com verificação de orçamento. Episódios muito longos podem ser recusados para evitar falta de memória.
- O renderizador web gera WebM e não incorpora a faixa TTS Android.
- O APK precisa ser instalado e testado no aparelho-alvo. Uma compilação bem-sucedida não prova desempenho, sincronização ou compatibilidade de todas as vozes no Galaxy A25.

## Executar a interface web

Sirva a pasta por HTTPS ou localhost para habilitar corretamente o Service Worker/PWA. Abrir o arquivo HTML diretamente pode limitar recursos do navegador.

## Compilar o APK na nuvem

O workflow está em `.github/workflows/android-apk.yml`. Abra a aba **Actions**, escolha **Android APK (Historia para Video Total 2.0)** e execute **Run workflow**. O workflow prepara JDK 17, Gradle 8.11.1 e Android SDK 35, executa os testes, compila o APK debug e publica o artefato. Consulte [ANDROID-CLOUD-BUILD.md](ANDROID-CLOUD-BUILD.md).

## Testes locais disponíveis

```bash
node --check app.js
node --check story-parser.js
node --check sw.js
node tools/test_story_parser.js
python3 tools/validate_project.py
bash tools/test_timeline_kotlin.sh
```

Os testes de parser/timeline e as verificações estruturais não substituem a execução de Piper, MediaCodec e MediaMuxer em um aparelho Android.

## Estrutura principal

- `app.js`, `story-parser.js`, `index.html`, `styles.css`: interface e parser.
- `android/app/src/main/java/org/historiavideototal/`: motor Android.
- `android/app/src/main/assets/www/`: cópias sincronizadas dos arquivos web usados pelo APK.
- `tools/`: testes, validação estática e scripts de build.
- `.github/workflows/android-apk.yml`: compilação automatizada.
- `test-fixtures/`: roteiro estrutural para testes.

O ZIP legado incluído no repositório é um snapshot anterior; use os arquivos da branch `main` para obter as correções atuais.

## Licença

MIT. Não há chave de API nem serviço de renderização pago obrigatório.

## Modelos locais e geração automática (APK Android)

O APK foi ampliado para preparar e utilizar modelos locais no próprio aparelho, sem exigir conta, chave de API ou servidor de geração.

### Modelos visuais

O aplicativo oferece três estilos selecionáveis:

- **Anime:** CetusMix V2 FP16 (`Cetus-Mix-v2-fp16.safetensors`).
- **Realista:** MajicMIX Realistic V5 FP16 (`majicmixRealistic_v5.safetensors`).
- **Dreamcore:** Dreamlike Diffusion 1.0 FP16 (`dreamlike-diffusion-1.0.safetensors`).

Quando o modelo visual escolhido ainda não está instalado, o fluxo Android cria uma tarefa de download e coloca a renderização na fila para começar depois da instalação. O download exige rede Wi-Fi não tarifada, mostra o progresso, valida os arquivos e mantém arquivos parciais para permitir retomada. Os modelos são guardados no armazenamento privado do aplicativo.

O motor nativo baseado em **stable-diffusion.cpp**, integrado ao Android por JNI, prepara as imagens das cenas a partir do checkpoint selecionado. O renderizador Android utiliza as imagens geradas como parte da composição do vídeo. A geração real, o desempenho e a compatibilidade de cada checkpoint ainda precisam ser confirmados em execução no aparelho; a existência do código e uma compilação bem-sucedida, isoladamente, não comprovam esses testes.

### Voz em português brasileiro

- **Piper Miro High pt-BR**, com os arquivos `pt_BR-miro-high.onnx` e `pt_BR-miro-high.onnx.json`.
- O download e a instalação do modelo de voz são locais. O arquivo ONNX tem verificação SHA-256.
- O `AudioPipeline` integra o Piper ao fluxo Android e prepara o áudio para a faixa AAC do MP4.
- Miro High é uma voz pt-BR única; não representa vários timbres independentes para cada personagem.

### Fila de renderização e acompanhamento

- WorkManager coordena o download do modelo e a tarefa de renderização dependente.
- A interface Android consulta o estado e o progresso das tarefas.
- O vídeo usa o pipeline nativo Android com MediaCodec H.264, MediaMuxer e MediaStore.
- A seleção e a instalação de modelos não devem apagar projetos, roteiros, cenas ou personagens existentes.

### Estado da validação

As alterações mais recentes também corrigem problemas encontrados na compilação Kotlin: importação de `ByteBuffer`, consulta de estado do WorkManager e chamadas suspensas de progresso/notificação no worker de download. A compilação do APK após essas correções ainda precisa terminar com sucesso no GitHub Actions. Depois disso, é necessário instalar e testar o APK no aparelho para validar download, inferência dos modelos, áudio e exportação MP4.

O workflow prepara Piper e stable-diffusion.cpp e compila o APK debug. Consulte [ANDROID-CLOUD-BUILD.md](ANDROID-CLOUD-BUILD.md).

**Licenças de terceiros:** verifique as licenças do Piper Kotlin, do modelo Piper Miro High e de cada checkpoint visual nos respectivos repositórios antes de redistribuir modelos ou APKs que os incluam.
