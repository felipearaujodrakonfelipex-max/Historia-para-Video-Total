# História para Vídeo Total — base de desenvolvimento 2.0

Protótipo inicial de um estúdio de histórias com interface em português e processamento no navegador.

## O que funciona nesta versão
- Interface adaptada para celular.
- Escrita de história e divisão de parágrafos em cenas.
- Cadastro local temporário de personagens (nome, descrição e cor).
- Pré-visualização de storyboard.
- Leitura do texto usando a síntese de voz disponível no navegador.
- Renderização experimental de vídeo **WebM** usando Canvas + MediaRecorder, sem API ou servidor de renderização.
- Cache offline via Service Worker quando servido por HTTPS/localhost.

## Limitações importantes
Esta entrega **não é ainda o produto final descrito no escopo**:
- A exportação atual é WebM, não MP4.
- Os personagens são representações gráficas simples, não animações completas.
- A síntese de voz é reprodução do navegador e não é incorporada ao arquivo de vídeo.
- Não há ainda editor de falas por personagem, música, efeitos, sincronização labial ou salvamento persistente de projetos.
- A compatibilidade e o desempenho precisam ser testados no Samsung Galaxy A25 5G com Android 16. Não alegamos testes que não foram realizados.

## Como executar
1. Extraia a pasta.
2. Abra `index.html` em um navegador moderno para testar a interface. Algumas funções offline/PWA exigem hospedagem local ou HTTPS.
3. Para instalar como aplicativo web, hospede os arquivos estáticos em um endereço HTTPS e use o menu do navegador **Adicionar à tela inicial**.

## Código aberto
Licença MIT. Não há chaves de API nem dependências externas de JavaScript.

## Próximas etapas técnicas
1. Persistência de projetos em IndexedDB.
2. Pipeline de renderização em blocos para histórias extensas, com recuperação após interrupção.
3. Áudio local por cena e mixagem com Web Audio.
4. Exportação MP4 via encoder compatível com Android ou empacotamento nativo.
5. Aplicativo Android nativo com MediaStore para salvar diretamente na galeria.
6. Testes de memória, temperatura, duração e recuperação no dispositivo-alvo.


## Evolução de desenvolvimento 2.0 (incremental)
Esta atualização preserva a MVP 1.0 e acrescenta:
- Persistência automática de roteiro, cenas, personagens e título em IndexedDB.
- Recuperação do último projeto salvo ao abrir novamente no mesmo navegador/aparelho.
- Importação e exportação de projeto JSON.
- Edição e exclusão de cenas.
- Linha do tempo selecionável.
- Salvamento automático após alterações.

### Ainda não é a versão TOTAL
Não declarar esta base como aplicativo final. MP4 com áudio incorporado, animação de personagens com rig, vozes por personagem incorporadas, fila de renderização retomável após reinício, MediaStore nativo, APK Android e testes físicos continuam pendentes. Um PWA não consegue prometer execução de renderização em segundo plano após o Android encerrar o navegador.


## Etapa de motor nativo Android (2.0-dev, avanço real)
Foi adicionado o diretório `android/`, com um projeto Android Gradle/Kotlin que abre a interface existente em WebView e expõe uma ponte JavaScript para renderização nativa.

### Implementado no código
- Worker persistente via WorkManager para renderização fora do ciclo de vida da Activity.
- Codificação H.264 usando MediaCodec com superfície de entrada.
- Contêiner MP4 usando MediaMuxer.
- Desenho de cenas no aparelho, com movimento procedural simples do avatar e indicador de progresso.
- Salvamento do MP4 em `Movies/HistoriaParaVideoTotal` via MediaStore.
- Consulta de progresso/resultado pelo ID do WorkManager a partir da interface.
- O renderizador processa todas as cenas recebidas, sem cortar a lista após uma quantidade fixa.

### Limitações ainda reais
- O MP4 gerado nesta etapa é **vídeo sem áudio**. Não alegar diálogos, TTS ou mixagem no MP4.
- O visual de personagem ainda é um avatar procedural simples; não é animação de corpo/rosto com rig.
- A retomada do Worker após morte do processo é gerenciada pelo WorkManager, mas a renderização não grava checkpoints por cena ainda; uma interrupção pode reiniciar o episódio.
- O Worker renderiza em tempo real para limitar pressão de memória e temperatura, portanto a duração de renderização pode ser longa.
- O APK não foi compilado nem executado em dispositivo nesta sessão. O código precisa de build/teste real no Galaxy A25 Android 16.

### Áudio local Android (desenvolvimento)

O motor Android agora contém um pipeline de síntese local TextToSpeech + AAC-LC.
Consulte `ROADMAP-TOTAL-2.0.md` para o formato de falas e as limitações. O MP4 só
terá áudio se o APK for compilado e o dispositivo tiver um mecanismo TTS funcional
com voz compatível. Esta etapa ainda não foi validada em aparelho físico.

## Integração de produção Android — etapa incremental

Esta atualização adiciona `story-parser.js`, que converte linhas `Personagem: fala` em falas identificadas automaticamente e o restante do parágrafo em narração; `EpisodeTimeline.kt`, compartilhado pelo vídeo e áudio; pipeline local TextToSpeech → PCM → AAC-LC; união H.264 + AAC com MediaMuxer; verificação de faixas com MediaExtractor; publicação via MediaStore; personagens procedurais simples com movimento; e recuperação de etapas completas usando arquivos persistentes associados ao ID do WorkManager.

**Limites desta etapa:** checkpoints são por etapa (vídeo/áudio/mux), não por cena; parser não interpreta qualquer prosa livre; vozes distintas dependem das vozes pt instaladas; personagens ainda são procedurais simples; não há lip-sync, música nem efeitos sonoros; o áudio PCM usa memória proporcional à duração e recusa episódios que ultrapassem o orçamento seguro calculado. O APK não foi compilado nem testado no Galaxy A25. Ver `ANDROID-BUILD.md` e `TESTES-ETAPA-MOTOR.md`.

## Compilar o APK sem computador próprio

O projeto inclui um workflow gratuito de compilação em nuvem: `.github/workflows/android-apk.yml`. Consulte `ANDROID-CLOUD-BUILD.md` para enviar o projeto ao GitHub pelo navegador do celular, iniciar **Android APK (Historia para Video Total 2.0)** na aba Actions e baixar o APK debug como artefato. O workflow prepara JDK 17, Gradle 8.11.1 e Android SDK Platform 35 automaticamente. Não requer chave de API nem assinatura paga.

A compilação em nuvem ainda precisa ser executada no repositório do projeto. Até o workflow concluir com sucesso, não existe APK comprovadamente compilado.
