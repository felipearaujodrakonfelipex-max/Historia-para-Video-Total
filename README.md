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

## Instalação de modelos e motores locais (APK Android)

Na primeira abertura, o APK pergunta se o usuário deseja baixar os modelos do episódio. A fila é persistida, baixa um modelo por vez e usa somente Wi-Fi (WorkManager com rede não tarifada). Se faltar espaço, a instalação pausa sem apagar projetos, roteiros, cenas ou personagens. Os arquivos ficam no armazenamento privado do app e downloads incompletos podem ser retomados.

- Áudio: Piper Miro High pt-BR, composto por `pt_BR-miro-high.onnx` e `pt_BR-miro-high.onnx.json`. O SHA-256 do modelo ONNX é verificado antes da instalação. O `AudioPipeline` usa Piper JNI + ONNX Runtime + eSpeak NG e converte o WAV float do Piper para PCM/AAC no MP4.
- Imagem: os três checkpoints CetusMix, MajicMIX e Dreamlike continuam sendo arquivos de modelo. **O motor Android de geração de imagens ainda não está conectado ao renderizador**; baixar esses checkpoints não gera imagens por si só. O renderizador atual ainda desenha os fundos procedurais enquanto essa integração não for concluída.

O build do APK busca `piper-tts-apps/piper-kotlin`, inicializa os submódulos nativos, prepara ONNX Runtime/eSpeak NG e inclui os dados de pronúncia no APK. O build ainda precisa ser aprovado no GitHub Actions e testado fisicamente no Galaxy A25 antes de considerar o áudio validado.

**Licenças de terceiros:** o motor Piper Kotlin usa GPL-3.0-or-later. O modelo Piper Miro High é CC BY-NC-SA 4.0 (uso não comercial; atribuição e compartilhamento pela mesma licença). Consulte as licenças dos checkpoints visuais nos respectivos repositórios antes de redistribuir modelos ou APKs que os incluam.
