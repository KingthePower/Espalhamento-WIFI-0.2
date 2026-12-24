package br.espelho

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.*
import java.net.NetworkInterface

class MainActivity : Activity() {
  private lateinit var info: TextView

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
    fun button(t: String, f: () -> Unit) = box.addView(Button(this).apply { text = t; setOnClickListener { f() } })
    button("INICIAR ESPELHAMENTO") {
      requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1)
    }
    button("ATIVAR CONTROLE POR TOQUE") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    button("PARAR") { stopService(Intent(this, CastService::class.java)); info.text = "Parado" }
    info = TextView(this).apply { textSize = 18f; setTextIsSelectable(true) }
    box.addView(info)
    setContentView(box)
  }

  override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
    val m = getSystemService(MediaProjectionManager::class.java)
    startActivityForResult(m.createScreenCaptureIntent(), 2)
  }

  override fun onActivityResult(req: Int, res: Int, data: Intent?) {
    if (req != 2 || res != RESULT_OK || data == null) return
    val pin = (100000 + java.security.SecureRandom().nextInt(900000)).toString()
    startForegroundService(Intent(this, CastService::class.java)
      .putExtra("res", res).putExtra("data", data).putExtra("pin", pin))
    val ips = NetworkInterface.getNetworkInterfaces().toList()
      .filter { it.isUp && !it.isLoopback }
      .flatMap { it.inetAddresses.toList() }
      .filter { it is java.net.Inet4Address }
    info.text = "No outro aparelho, abra no navegador:\n\n" +
      ips.joinToString("\n") { "http://${it.hostAddress}:8080/?p=$pin" }
  }
}
