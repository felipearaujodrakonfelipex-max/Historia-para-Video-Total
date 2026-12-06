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
- No APK Android: WorkManager, MediaCodec H.264, TextToSpeech local, AAC-LC, MediaMuxer e publicação MP4 pela MediaStore.
- Service Worker com cache offline do parser e dos arquivos web.

## Limitações reais

Esta versão ainda não é o produto TOTAL final:
- Os personagens do motor Android são figuras procedurais simples (até três por cena), não animações avançadas com rig.
- Não há sincronização labial, música de fundo nem efeitos sonoros.
- As vozes dependem dos pacotes pt-BR instalados no Android; a disponibilidade de várias vozes não é garantida.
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

Os testes de parser/timeline e as verificações estruturais não substituem a execução de MediaCodec, TextToSpeech e MediaMuxer em um aparelho Android.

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

## Gerenciador de modelos e áudio (APK Android)

A aba **Modelos e áudio** permite iniciar downloads sob demanda dos arquivos de estilo visual e do modelo Kokoro-82M Universal CPU/GPU (`kokoro_int8_fp16.litertlm`, aproximadamente 295 MB). O Kokoro é distribuído como um único pacote `.litertlm` que já inclui o modelo acústico, vocoder, vozes e recursos de texto; não há ZIP nem arquivos de voz adicionais para extrair. Os downloads são executados pelo WorkManager, exibem progresso, verificam o espaço livre e guardam o arquivo final em `filesDir/models` (armazenamento privado do aplicativo). Arquivos parciais ficam separados até a conclusão; o usuário pode remover cada arquivo pela própria interface. Nenhum modelo é baixado automaticamente e os pesos não são mantidos permanentemente na RAM.

**Limitações desta etapa:** o gerenciador baixa e armazena os arquivos; ele ainda não integra os checkpoints Stable Diffusion ao motor de geração visual nem o LiteRT-LM Kokoro ao `AudioPipeline`. O renderizador continua usando o TTS nativo do Android até a integração e validação desses motores. O arquivo Kokoro configurado é a variante universal CPU/GPU, e não a variante exclusiva Google Tensor G5. A compatibilidade de execução e o desempenho ainda precisam ser validados no Exynos 1280 do Galaxy A25.

Os checkpoints visuais ocupam vários gigabytes. A instalação é manual, um arquivo por vez, e será bloqueada se o armazenamento não tiver espaço suficiente. Os arquivos ficam no espaço privado do app e são removidos se o aplicativo for desinstalado.
