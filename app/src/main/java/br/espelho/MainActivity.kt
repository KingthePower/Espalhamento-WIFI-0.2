package br.espelho

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.security.SecureRandom

class MainActivity : Activity() {
  private lateinit var info: TextView
  private val permissionRequest = 1
  private val captureRequest = 2
  private var shareText: String? = null
  private var notice = "Pronto para iniciar."

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val box = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(48, 72, 48, 48)
    }
    info = TextView(this).apply {
      textSize = 17f
      setTextIsSelectable(true)
    }
    fun button(label: String, action: () -> Unit) {
      box.addView(Button(this).apply {
        text = label
        setOnClickListener { action() }
      })
    }

    button("INICIAR ESPELHAMENTO") { beginStartup() }
    button("ATIVAR CONTROLE POR TOQUE") {
      try {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
      } catch (e: ActivityNotFoundException) {
        Log.w("Espelhamento", "Tela de acessibilidade ausente", e)
        toast("Abra Configurações > Acessibilidade manualmente.")
      }
    }
    button("PARAR") {
      notice = "Espelhamento parado."
      CastService.lastError = null
      stopService(Intent(this, CastService::class.java))
      CastService.starting = false
      CastService.activePin = null
      refresh()
    }
    button("COMPARTILHAR ENDEREÇO") {
      val value = shareText
      if (value == null) {
        toast("Inicie o espelhamento primeiro.")
      } else {
        val share = Intent(Intent.ACTION_SEND).apply {
          type = "text/plain"
          putExtra(Intent.EXTRA_TEXT, value)
        }
        startActivity(Intent.createChooser(share, "Compartilhar endereço"))
      }
    }
    box.addView(info)
    setContentView(ScrollView(this).apply { addView(box) })
  }

  override fun onResume() {
    super.onResume()
    CastService.listener = { refresh() }
    refresh()
  }

  override fun onPause() {
    CastService.listener = null
    super.onPause()
  }

  private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

  private fun beginStartup() {
    if (CastService.activePin != null || CastService.starting) {
      refresh()
      return
    }
    val missing = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= 29 &&
      checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      missing.add(Manifest.permission.RECORD_AUDIO)
    }
    if (Build.VERSION.SDK_INT >= 33 &&
      checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      missing.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), permissionRequest)
    else requestScreenCapture()
  }

  override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    if (requestCode != permissionRequest) return
    // Áudio e notificações são opcionais para a transmissão de vídeo.
    if (Build.VERSION.SDK_INT >= 29 &&
      checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      toast("Sem permissão de áudio: a transmissão será sem som.")
    }
    requestScreenCapture()
  }

  private fun requestScreenCapture() {
    val manager = getSystemService(MediaProjectionManager::class.java)
    // No Android 14+, pede a tela inteira: o controle por toque depende disso.
    val intent = if (Build.VERSION.SDK_INT >= 34) {
      manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
    } else {
      manager.createScreenCaptureIntent()
    }
    try {
      startActivityForResult(intent, captureRequest)
    } catch (e: ActivityNotFoundException) {
      Log.w("Espelhamento", "Captura de tela indisponível", e)
      notice = "Este aparelho não permite captura de tela."
      refresh()
    }
  }

  @Deprecated("Deprecated in Android API; kept for compatibility with the minimum SDK.")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode != captureRequest) return
    if (resultCode != RESULT_OK || data == null) {
      notice = "Captura cancelada. Autorize o compartilhamento da tela para continuar."
      refresh()
      return
    }
    val pin = (100000 + SecureRandom().nextInt(900000)).toString()
    val intent = Intent(this, CastService::class.java)
      .putExtra("res", resultCode)
      .putExtra("data", data)
      .putExtra("pin", pin)
    CastService.lastError = null
    CastService.starting = true
    try {
      startForegroundService(intent)
    } catch (e: Exception) {
      Log.e("Espelhamento", "Serviço não iniciou", e)
      CastService.starting = false
      CastService.lastError = "Não foi possível iniciar: ${e.localizedMessage ?: "erro desconhecido"}"
    }
    notice = "Espelhamento encerrado."
    refresh()
  }

  private fun addresses(): List<String> = try {
    NetworkInterface.getNetworkInterfaces().toList()
      .filter { it.isUp && !it.isLoopback }
      .sortedByDescending { it.name.startsWith("wlan") }
      .flatMap { it.inetAddresses.toList() }
      .filterIsInstance<Inet4Address>()
      .filter { it.isSiteLocalAddress }
      .mapNotNull { it.hostAddress }
      .distinct()
  } catch (e: SocketException) {
    Log.w("Espelhamento", "Não foi possível listar a rede", e)
    emptyList()
  }

  private fun refresh() {
    val pin = CastService.activePin
    shareText = null
    info.text = when {
      pin != null -> {
        val found = addresses()
        if (found.isEmpty()) {
          "Transmitindo, mas sem endereço de rede local. Conecte o Wi-Fi e volte a este app.\n\nPIN: $pin"
        } else {
          val links = found.joinToString("\n") { "http://$it:${CastService.PORT}" }
          shareText = "$links\nPIN: $pin"
          "No outro aparelho, na mesma rede Wi-Fi, abra no navegador:\n\n$links\n\nPIN de acesso: $pin"
        }
      }
      CastService.starting -> "Iniciando…"
      else -> CastService.lastError ?: notice
    }
  }
}
