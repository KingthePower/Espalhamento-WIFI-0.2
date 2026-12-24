# Espelhamento 2.1.1

Android 8+ (API 26), compileSdk/targetSdk 34, Kotlin.

## Gerar o APK
- **GitHub:** envie o projeto (com a pasta `.github`) a um repositório, abra **Actions > APK > Run workflow** e baixe o artefato `Espelhamento-apk`.
- **Android Studio / terminal:** JDK 17, SDK 34, Gradle 8.7: `gradle assembleDebug`. Saída: `app/build/outputs/apk/debug/app-debug.apk`.
- Testes de unidade: `gradle testDebugUnitTest`.

## Instalar e usar
1. Copie o APK para o celular e permita instalar de "fontes desconhecidas" (ou `adb install -r app-debug.apk`). Se houver uma versão anterior assinada com outra chave, desinstale-a antes.
2. Abra o app, toque em **INICIAR ESPELHAMENTO** e autorize a tela.
3. Controle por toque: **ATIVAR CONTROLE POR TOQUE** > Espelhamento. No Android 13+, se a opção estiver bloqueada: Informações do app > menu ⋮ > **Permitir configurações restritas**.
4. No outro aparelho, na mesma rede Wi-Fi, abra o endereço mostrado e digite o PIN.
5. Encerre com **PARAR** no app ou **Parar** na notificação.

## Limitações
- HTTP sem criptografia: o PIN, a imagem e o texto podem ser lidos por quem intercepta a rede. Use só em rede confiável.
- Só clientes com IP de rede local são aceitos (VPNs com faixa 100.64/10 são recusadas).
- Áudio exige Android 10+, e apps podem bloquear a captura. Telas protegidas aparecem pretas.
- Versões recentes do Android podem encerrar a captura quando a tela é bloqueada.
- O envio de texto substitui o conteúdo do campo focado.
- PIN: 5 erros bloqueiam o aparelho por 1 min; 30 erros no total bloqueiam novos logins por 5 min.
