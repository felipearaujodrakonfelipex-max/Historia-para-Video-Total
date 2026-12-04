# Compilar o APK na nuvem — sem instalar Android SDK no aparelho

## Solução preparada

O projeto inclui o workflow `.github/workflows/android-apk.yml`. Ele provisiona, em um runner Ubuntu:

- Eclipse Temurin JDK 17;
- Gradle 8.11.1;
- Android SDK Command-line Tools;
- Android SDK Platform 35;
- Android Build Tools 35.0.0 e Platform Tools;
- Gradle Wrapper oficial, gerado durante o job;
- assinatura debug automática criada pelo Android Gradle Plugin.

O projeto usa Android Gradle Plugin 8.9.1, Kotlin Android 2.1.10, `compileSdk 35`, `minSdk 26` e `targetSdk 35`. Não são necessárias chaves de API, certificado de assinatura comercial ou assinatura paga. O APK debug recebe uma chave de depuração criada pelo próprio build.

## Como obter o APK usando somente o celular

1. Crie um repositório no GitHub e envie o conteúdo deste ZIP para a branch `main` (a criação e o envio dos arquivos são ações feitas pelo proprietário da conta).
2. Abra a aba **Actions** do repositório.
3. Selecione **Android APK (Historia para Video Total 2.0)**.
4. Toque em **Run workflow** e confirme.
5. Aguarde o job **Compile APK debug** terminar.
6. Abra a execução concluída e procure **Artifacts**.
7. Baixe `Historia-para-Video-Total-2.0-APK-debug-...zip`. Dentro dele estarão `app-debug.apk`, `BUILD-REPORT.txt` e `apk-badging.txt`.

Também há build automático em push para `main`/`master` quando arquivos Android ou da interface mudarem.

## Custos e limites

O workflow não usa serviços pagos externos nem segredos. O GitHub Actions possui cotas e limites de minutos que variam conforme o tipo de repositório e plano. Em repositório público, runners padrão do GitHub Actions são disponibilizados sem cobrança de minutos de execução; repositórios privados usam a cota aplicável da conta. Confira a página de cobrança/uso da própria conta antes de execuções repetidas.

## Compilar em um ambiente que já tenha as ferramentas

Com JDK 17+, Android SDK Platform 35, Build Tools 35.0.0 e Gradle 8.11.1 no PATH:

```bash
bash tools/build_android.sh
```

O script gera o Gradle Wrapper oficial se ainda não existir e executa `:app:assembleDebug`.

## Limites desta automação

- O workflow compila e assina o APK debug e entrega o artefato; ele não instala o APK no Galaxy A25.
- O runner de build não é o Galaxy A25. Uma compilação bem-sucedida não prova que as vozes portuguesas instaladas no telefone, MediaCodec, exportação MediaStore, desempenho térmico ou sincronização do episódio funcionam naquele aparelho.
- O workflow atual executa os testes de parser e timeline e verifica a assinatura do APK. Ele **não afirma** produzir o MP4 de demonstração. O episódio precisa ser renderizado e reproduzido no Android para validar áudio audível e sincronização real.
- O Gradle Wrapper é gerado dentro do runner a cada execução porque este pacote de desenvolvimento não contém o `gradle-wrapper.jar` oficial. O APK e o relatório são publicados como artefatos do workflow. Para versionar o Wrapper no repositório, após a primeira compilação bem-sucedida, adicione os arquivos gerados em `android/gradlew`, `android/gradlew.bat` e `android/gradle/wrapper/` ao repositório.

## Reprodutibilidade

As versões de JDK, Gradle, AGP, Kotlin, compileSdk e Build Tools estão fixadas. O workflow registra data UTC, versões, tamanho, SHA-256, metadados de pacote e verificação de assinatura. Os artefatos do Actions são temporários e têm retenção configurada; preserve o APK e o relatório se quiser arquivá-los.

## Logs e verificação reforçada

A execução do workflow também guarda `wrapper-generation.log` e `gradle-build.log`, inclusive quando a compilação falha. Em caso de sucesso, verifica a assinatura com `apksigner`, consulta os metadados do APK com `aapt`, inspeciona as classes DEX com `apkanalyzer`, confirma o asset `assets/www/index.html` e registra SHA-256. Isso comprova que o APK contém o pacote nativo compilado e a interface web, mas não substitui a instalação e a produção de um episódio no telefone.
