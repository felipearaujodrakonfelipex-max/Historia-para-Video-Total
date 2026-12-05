# Compilar o APK na nuvem

O workflow `.github/workflows/android-apk.yml`, executado pelo GitHub Actions, provisiona JDK 17, Gradle 8.11.1, Android SDK Platform 35 e Build Tools 35.0.0. Não precisa instalar SDK no celular nem configurar chave de API.

## Pelo celular

1. Abra o repositório no GitHub.
2. Entre na aba **Actions**.
3. Escolha **Android APK (Historia para Video Total 2.0)**.
4. Toque em **Run workflow** e confirme na branch `main`.
5. Abra a execução mais recente e espere o job terminar.
6. Se estiver verde, abra **Artifacts** e baixe o pacote do APK debug.
7. Extraia e instale `app-debug.apk` no Android.

## Verificações do workflow

- Sintaxe JavaScript.
- Testes do parser e da timeline Kotlin.
- Validação estática de integração.
- Comparação dos arquivos web da raiz com os assets do APK.
- Compilação `:app:assembleDebug`.
- Verificação da assinatura, metadados e classes DEX.
- Upload do APK e dos logs.

## Atenção

O workflow compila o APK, mas não executa o aplicativo no Galaxy A25. Depois de instalar, renderize a fixture de teste, reproduza o MP4 e confirme as faixas H.264/AAC, vozes, legendas e salvamento na Galeria.

O APK debug é assinado com chave de desenvolvimento. Não é uma versão de lançamento comercial. O workflow não usa chave de API nem serviço de renderização pago.
