# Relatório de auditoria — 2.1 → 2.1.1

**Estado:** código corrigido, **ainda não compilado**. Não há APK nesta entrega, porque o ambiente não tem compilador Kotlin, Gradle, Android SDK nem internet.

## Problemas encontrados e corrigidos
| Gravidade | Problema | Correção |
|---|---|---|
| Alta | Compartilhar endereço nunca funcionava (testava texto começando com "http") | Endereço guardado à parte |
| Alta | Quadro sem preenchimento na última linha ou exceção na captura podia derrubar o app; `Image` não fechava em caso de erro | Buffer ajustado, `finally`, erros registrados |
| Alta | Requisição lida só até a 1ª linha antes de fechar (respostas podiam se perder) | Lê todos os cabeçalhos, envia `Content-Length` |
| Alta | Sucesso exibido mesmo quando o serviço ou a porta 8080 falhavam | Estado e erro informados à tela |
| Alta | Threads ilimitadas; conexões abertas após parar | Pool limitado; sockets fechados ao encerrar |
| Alta | Sem PIN válido, `stopSelf` antes de `startForeground` causaria falha | `startForeground` primeiro |
| Média | Leitor de imagem fechado pela thread principal durante codificação | Liberação na thread de vídeo |
| Média | Erro de leitura do áudio gerava laço com CPU alta | Encerra o laço e libera o gravador |
| Média | Comando desconhecido em `/key` baixava o volume | Resposta 400 |
| Média | PIN na URL; atraso global permitia travar o servidor | Cookie de sessão, limite de tentativas, só rede local |
| Média | Toque e texto falhavam em silêncio | Mensagens no navegador |
| Média | Sem reconexão no navegador | Verificação a cada 2 s e recarga do vídeo |
| Média | Áudio com atraso acumulado | Fila descarta o mais antigo; reprodução via Web Audio |
| Baixa | Android 14 permitia compartilhar um só app, desalinhando o toque | Solicita a tela inteira |
| Baixa | Tela do app desatualizada ao voltar; botões cortados em paisagem | Atualização em `onResume`; rolagem |
| Baixa | Sem limite de quadros; rotação dependia só de `onConfigurationChanged` | Máx. ~20 qps; `DisplayListener` |

Os `catch` vazios foram removidos. A falha de áudio não interrompe o vídeo, mas fica registrada no Logcat.

## Arquivos
- Modificados: `CastService.kt`, `MainActivity.kt`, `TouchService.kt`, `AndroidManifest.xml`, `res/xml/touch.xml`, `app/build.gradle`, `.github/workflows/apk.yml`, `README.md`.
- Novos: `Net.kt`, `assets/index.html`, `assets/login.html`, `res/values/strings.xml`, `NetTest.kt`, `RELATORIO.md`.

## Testes executados
- Página `index.html` em Chromium contra um **servidor simulado** em Python: 14/14 (vídeo como imagem única, teclas, texto, qualidade, toque, pedido de áudio, mensagem de erro, reconexão, sem erros de JavaScript).
- Sintaxe dos XML e do YAML: válida.
- Kotlin: apenas revisão manual.

## Pendentes (nenhum executado)
| Teste | Como verificar |
|---|---|
| 1–2. Compilação e erros Kotlin | Rodar o workflow |
| Testes `NetTest` | `gradle testDebugUnitTest` |
| 3–4. Início, fim, autorização | Iniciar/parar 10 vezes; parar pela notificação |
| 5–6. Dois aparelhos, vídeo, áudio, controle | Login com PIN, todos os botões, ouvir som |
| 7. Rotação | Girar durante a transmissão e tocar nos cantos |
| 8. Reconexão | Desligar o Wi-Fi do navegador por 15 s |
| 9. Permissões negadas | Negar tela, áudio, notificação e acessibilidade |
| 10. Memória e consumo | 30 min com o Memory Profiler do Android Studio |

## Ponto em aberto
`targetSdk` continua 34. Para publicar na Play Store ou mirar versões mais novas, será preciso subir o alvo e revisar telas de borda a borda e a permissão de rede local.
