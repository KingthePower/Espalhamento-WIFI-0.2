package br.espelho

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

class CastService : Service() {
  @Volatile private var frame: ByteArray? = null
  @Volatile private var on = true
  private var pin = ""
  private var server: ServerSocket? = null
  private var projection: MediaProjection? = null
  private val listeners = CopyOnWriteArrayList<LinkedBlockingQueue<ByteArray>>()

  override fun onBind(i: Intent?): IBinder? = null

  override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
    if (i == null || projection != null) return START_NOT_STICKY
    pin = i.getStringExtra("pin")!!
    getSystemService(NotificationManager::class.java)
      .createNotificationChannel(NotificationChannel("c", "Espelhamento", NotificationManager.IMPORTANCE_LOW))
    startForeground(1, Notification.Builder(this, "c").setSmallIcon(android.R.drawable.ic_menu_share)
      .setContentTitle("Espelhando a tela").build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    @Suppress("DEPRECATION")
    val data = i.getParcelableExtra<Intent>("data")!!
    val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("res", 0), data)!!
    projection = mp
    mp.registerCallback(object : MediaProjection.Callback() { override fun onStop() = stopSelf() }, Handler(Looper.getMainLooper()))
    video(mp)
    audio(mp)
    serve()
    return START_NOT_STICKY
  }

  private fun video(mp: MediaProjection) {
    val m = resources.displayMetrics
    val w = 540
    val h = (w * m.heightPixels / m.widthPixels) / 2 * 2
    val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
    val t = HandlerThread("video").apply { start() }
    reader.setOnImageAvailableListener({ r ->
      val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
      val p = img.planes[0]
      val full = Bitmap.createBitmap(p.rowStride / p.pixelStride, h, Bitmap.Config.ARGB_8888)
      full.copyPixelsFromBuffer(p.buffer)
      img.close()
      val out = ByteArrayOutputStream()
      Bitmap.createBitmap(full, 0, 0, w, h).compress(Bitmap.CompressFormat.JPEG, 55, out)
      frame = out.toByteArray()
    }, Handler(t.looper))
    mp.createVirtualDisplay("espelho", w, h, m.densityDpi,
      DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null)
  }

  @SuppressLint("MissingPermission")
  private fun audio(mp: MediaProjection) {
    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != 0) return
    val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
      .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
      .addMatchingUsage(AudioAttributes.USAGE_GAME)
      .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
    val rec = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
      .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
      .setBufferSizeInBytes(32768).build()
    rec.startRecording()
    thread {
      val buf = ByteArray(4096)
      while (on) {
        val n = rec.read(buf, 0, buf.size)
        if (n > 0) listeners.forEach { if (it.size < 20) it.offer(buf.copyOf(n)) }
      }
      rec.release()
    }
  }

  private fun serve() = thread {
    try {
      server = ServerSocket(8080)
      while (on) { val s = server!!.accept(); thread { handle(s) } }
    } catch (_: Exception) {}
  }

  private fun handle(s: Socket) {
    try {
      s.use {
        s.soTimeout = 5000
        val line = s.getInputStream().bufferedReader().readLine() ?: return
        val url = android.net.Uri.parse(line.split(" ")[1])
        val o = s.getOutputStream()
        fun head(type: String) = o.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        if (url.getQueryParameter("p") != pin) {
          Thread.sleep(1000)
          o.write("HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray()); return
        }
        fun num(k: String) = url.getQueryParameter(k)?.toFloatOrNull() ?: 0f
        when (url.path) {
          "/video" -> { head("multipart/x-mixed-replace; boundary=f"); stream(o) }
          "/audio" -> { head("audio/wav"); sound(o) }
          "/touch" -> {
            TouchService.me?.gesture(num("x"), num("y"), num("a"), num("b"), num("t").toLong())
            head("text/plain")
          }
          "/key" -> {
            val k = when (url.getQueryParameter("k")) {
              "home" -> AccessibilityService.GLOBAL_ACTION_HOME
              "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
              else -> AccessibilityService.GLOBAL_ACTION_BACK
            }
            TouchService.me?.performGlobalAction(k)
            head("text/plain")
          }
          else -> { head("text/html; charset=utf-8"); o.write(page().toByteArray()) }
        }
      }
    } catch (_: Exception) {}
  }

  private fun stream(o: OutputStream) {
    var last: ByteArray? = null
    var idle = 0
    while (on) {
      val f = frame
      if (f != null && (f !== last || ++idle > 20)) {
        o.write("--f\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.size}\r\n\r\n".toByteArray())
        o.write(f); o.write("\r\n".toByteArray()); o.flush()
        last = f; idle = 0
      }
      Thread.sleep(50)
    }
  }

  private fun sound(o: OutputStream) {
    val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    h.put("RIFF".toByteArray()).putInt(Int.MAX_VALUE).put("WAVEfmt ".toByteArray()).putInt(16)
    h.putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
    h.put("data".toByteArray()).putInt(Int.MAX_VALUE - 36)
    o.write(h.array())
    val q = LinkedBlockingQueue<ByteArray>()
    listeners.add(q)
    try { while (on) o.write(q.take()) } finally { listeners.remove(q) }
  }

  private fun page() = """<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<body style="margin:0;background:#000;text-align:center">
<div><button onclick="k('back')">Voltar</button> <button onclick="k('home')">Início</button>
<button onclick="k('recents')">Recentes</button> <button onclick="som()">🔊 Som</button>
<button onclick="document.documentElement.requestFullscreen()">Tela cheia</button></div>
<img id=v src="/video?p=$pin" draggable=false style="max-width:100vw;max-height:90vh;touch-action:none">
<audio id=a></audio><script>
let s;
const P='p=$pin',pos=e=>{const r=v.getBoundingClientRect();return[(e.clientX-r.left)/r.width,(e.clientY-r.top)/r.height]};
v.onpointerdown=e=>{v.setPointerCapture(e.pointerId);s=[...pos(e),Date.now()]};
v.onpointerup=e=>{if(!s)return;const[a,b]=pos(e);fetch('/touch?'+P+'&x='+s[0]+'&y='+s[1]+'&a='+a+'&b='+b+'&t='+(Date.now()-s[2]));s=null};
function k(n){fetch('/key?'+P+'&k='+n)}
function som(){a.src='/audio?'+P+'&n='+Date.now();a.play()}
</script>"""

  override fun onDestroy() {
    on = false
    server?.close()
    projection?.stop()
    super.onDestroy()
  }
}
