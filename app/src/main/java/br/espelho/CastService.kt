package br.espelho

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class CastService : Service() {
  companion object {
    const val PORT = 8080
    private const val TAG = "Espelhamento"
    private const val STOP = "br.espelho.STOP"
    private const val MAX_STREAMS = 8
    private const val FRAME_MS = 50L

    // Estado observado pela tela principal.
    @Volatile var activePin: String? = null
    @Volatile var starting = false
    @Volatile var lastError: String? = null
    @Volatile var listener: (() -> Unit)? = null

    fun notifyUi() {
      Handler(Looper.getMainLooper()).post { listener?.invoke() }
    }
  }

  @Volatile private var on = true
  @Volatile private var frame: ByteArray? = null
  @Volatile private var level = 1
  private var pin = ""
  private var token = ""
  private lateinit var guard: PinGuard

  private var server: ServerSocket? = null
  private val serverLock = Any()
  private val clients: MutableSet<Socket> = ConcurrentHashMap.newKeySet<Socket>()
  private val pool = ThreadPoolExecutor(0, 24, 30, TimeUnit.SECONDS, SynchronousQueue<Runnable>())
  private val streams = AtomicInteger()

  private var projection: MediaProjection? = null
  private var projectionCallback: MediaProjection.Callback? = null
  private var display: VirtualDisplay? = null
  private var worker: Handler? = null
  private var displayListener: DisplayManager.DisplayListener? = null

  // Acessados somente na thread de vídeo.
  private var reader: ImageReader? = null
  private var padded: Bitmap? = null
  private var scratch: ByteBuffer? = null
  private var lastEncode = 0L
  private var encodePending = false

  private var recorder: AudioRecord? = null
  @Volatile private var audioActive = false
  private val listeners = CopyOnWriteArrayList<LinkedBlockingQueue<ByteArray>>()

  override fun onBind(i: Intent?): IBinder? = null

  override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
    if (i == null || i.action == STOP) {
      stopSelf()
      return START_NOT_STICKY
    }
    if (projection != null) return START_NOT_STICKY
    try {
      // startForeground vem antes de qualquer retorno: o Android exige.
      foreground()
      val requestedPin = i.getStringExtra("pin")
      @Suppress("DEPRECATION")
      val data = i.getParcelableExtra<Intent>("data")
      if (requestedPin.isNullOrBlank() || data == null) {
        fail("Dados de autorização ausentes. Tente novamente.")
        return START_NOT_STICKY
      }
      pin = requestedPin
      token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
      guard = PinGuard(pin) { SystemClock.elapsedRealtime() }
      val mp = getSystemService(MediaProjectionManager::class.java)
        .getMediaProjection(i.getIntExtra("res", 0), data)
      if (mp == null) {
        fail("O Android não liberou a captura de tela.")
        return START_NOT_STICKY
      }
      projection = mp
      val callback = object : MediaProjection.Callback() {
        override fun onStop() { stopSelf() }
      }
      projectionCallback = callback
      mp.registerCallback(callback, Handler(Looper.getMainLooper()))
      video(mp)
      if (Build.VERSION.SDK_INT >= 29 &&
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
        try {
          audio(mp)
        } catch (e: Exception) {
          Log.w(TAG, "Áudio indisponível; seguindo só com vídeo", e)
        }
      }
      serve()
    } catch (e: Exception) {
      Log.e(TAG, "Falha ao iniciar", e)
      fail("Não foi possível iniciar: ${e.localizedMessage ?: e.javaClass.simpleName}")
    }
    return START_NOT_STICKY
  }

  private fun fail(message: String) {
    lastError = message
    starting = false
    notifyUi()
    stopSelf()
  }

  private fun foreground() {
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel("c", "Espelhamento", NotificationManager.IMPORTANCE_LOW))
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    val stop = PendingIntent.getService(this, 1, Intent(this, CastService::class.java).setAction(STOP),
      PendingIntent.FLAG_IMMUTABLE)
    val icon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
    val note = Notification.Builder(this, "c")
      .setSmallIcon(android.R.drawable.ic_menu_share)
      .setContentTitle("Espelhando a tela")
      .setContentText("A tela deste aparelho está sendo transmitida.")
      .setContentIntent(open)
      .addAction(Notification.Action.Builder(icon, "Parar", stop).build())
      .setOngoing(true)
      .build()
    if (Build.VERSION.SDK_INT >= 29) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    else startForeground(1, note)
  }

  // ---------- vídeo ----------

  private fun screenSize(): Point {
    val p = Point()
    @Suppress("DEPRECATION")
    getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
    return p
  }

  private fun video(mp: MediaProjection) {
    val handlerThread = HandlerThread("video").apply { start() }
    val handler = Handler(handlerThread.looper)
    worker = handler
    // Criado uma única vez por sessão (exigência do Android 14). Depois só redimensiona.
    display = mp.createVirtualDisplay("espelho", 540, 960, resources.displayMetrics.densityDpi,
      DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null)
    val changes = object : DisplayManager.DisplayListener {
      override fun onDisplayAdded(displayId: Int) {}
      override fun onDisplayRemoved(displayId: Int) {}
      override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY) resize(false)
      }
    }
    displayListener = changes
    getSystemService(DisplayManager::class.java).registerDisplayListener(changes, handler)
    handler.post { resize(true) }
  }

  // roda sempre na thread de vídeo
  private fun resize(force: Boolean) {
    val d = display ?: return
    if (!on) return
    try {
      val p = screenSize()
      val k = minOf(1f, intArrayOf(960, 1280, 1920)[level].toFloat() / maxOf(p.x, p.y))
      val w = maxOf(2, (p.x * k).toInt() / 2 * 2)
      val h = maxOf(2, (p.y * k).toInt() / 2 * 2)
      val old = reader
      if (!force && old != null && old.width == w && old.height == h) return
      val next = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
      next.setOnImageAvailableListener({ r -> schedule(r) }, worker)
      d.surface = null
      d.resize(w, h, resources.displayMetrics.densityDpi)
      d.surface = next.surface
      reader = next
      old?.setOnImageAvailableListener(null, null)
      old?.close()
    } catch (e: Exception) {
      Log.e(TAG, "Falha ao redimensionar a captura", e)
      fail("A captura de tela falhou ao mudar de tamanho.")
    }
  }

  // Limita a taxa de quadros sem perder o último quadro de uma tela que ficou parada.
  private fun schedule(r: ImageReader) {
    if (encodePending) return
    val wait = lastEncode + FRAME_MS - SystemClock.uptimeMillis()
    if (wait <= 0) {
      encode(r)
    } else {
      encodePending = true
      worker?.postDelayed({
        encodePending = false
        reader?.let { encode(it) }
      }, wait)
    }
  }

  private fun encode(r: ImageReader) {
    if (!on || r !== reader) return
    try {
      val img = r.acquireLatestImage() ?: return
      val bitmap: Bitmap
      try {
        val plane = img.planes[0]
        val strideWidth = plane.rowStride / plane.pixelStride
        val target: Bitmap = padded?.takeIf { it.width == strideWidth && it.height == img.height }
          ?: Bitmap.createBitmap(strideWidth, img.height, Bitmap.Config.ARGB_8888).also {
            padded?.recycle()
            padded = it
          }
        var source: ByteBuffer = plane.buffer
        // Em alguns aparelhos a última linha vem sem o preenchimento.
        if (source.remaining() < target.byteCount) {
          val copy: ByteBuffer = scratch?.takeIf { it.capacity() == target.byteCount }
            ?: ByteBuffer.allocateDirect(target.byteCount).also { scratch = it }
          copy.clear()
          copy.put(source)
          copy.rewind()
          source = copy
        }
        target.copyPixelsFromBuffer(source)
        bitmap = target
      } finally {
        img.close()
      }
      val cropped = Bitmap.createBitmap(bitmap, 0, 0, r.width, r.height)
      val out = ByteArrayOutputStream()
      cropped.compress(Bitmap.CompressFormat.JPEG, intArrayOf(45, 60, 80)[level], out)
      if (cropped !== bitmap) cropped.recycle()
      frame = out.toByteArray()
      lastEncode = SystemClock.uptimeMillis()
    } catch (e: Exception) {
      Log.w(TAG, "Quadro descartado", e)
    }
  }

  // ---------- áudio ----------

  @TargetApi(29)
  @SuppressLint("MissingPermission")
  private fun audio(mp: MediaProjection) {
    val config = AudioPlaybackCaptureConfiguration.Builder(mp)
      .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
      .addMatchingUsage(AudioAttributes.USAGE_GAME)
      .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
      .build()
    val rec = AudioRecord.Builder()
      .setAudioPlaybackCaptureConfig(config)
      .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
      .setBufferSizeInBytes(32768)
      .build()
    try {
      rec.startRecording()
    } catch (e: IllegalStateException) {
      rec.release()
      throw e
    }
    recorder = rec
    audioActive = true
    thread(name = "audio") {
      val buffer = ByteArray(4096)
      try {
        while (on) {
          val n = rec.read(buffer, 0, buffer.size)
          if (n < 0) {
            Log.w(TAG, "Leitura de áudio encerrada: $n")
            break
          }
          if (n == 0) continue
          val chunk = buffer.copyOf(n)
          listeners.forEach { q ->
            // Cliente lento: descarta o áudio mais antigo para não acumular atraso.
            while (q.size >= 20) q.poll()
            q.offer(chunk)
          }
        }
      } finally {
        audioActive = false
        synchronized(rec) { rec.release() }
      }
    }
  }

  // ---------- servidor HTTP ----------

  private fun serve() = thread(name = "http") {
    try {
      val socket = ServerSocket()
      synchronized(serverLock) {
        if (!on) {
          socket.close()
          return@thread
        }
        socket.reuseAddress = true
        server = socket
        socket.bind(InetSocketAddress(PORT))
      }
      activePin = pin
      starting = false
      notifyUi()
      while (on) accept(socket.accept())
    } catch (e: IOException) {
      if (on) {
        Log.e(TAG, "Servidor HTTP falhou", e)
        Handler(Looper.getMainLooper()).post {
          fail("Servidor indisponível. A porta $PORT pode estar em uso por outro aplicativo.")
        }
      }
    }
  }

  private fun accept(client: Socket) {
    clients.add(client)
    try {
      pool.execute {
        try {
          client.use { handle(it) }
        } catch (e: IOException) {
          Log.d(TAG, "Cliente desconectado: ${e.message}")
        } catch (e: InterruptedException) {
          Thread.currentThread().interrupt()
        } catch (e: Exception) {
          Log.w(TAG, "Erro ao atender requisição", e)
        } finally {
          clients.remove(client)
        }
      }
    } catch (e: RejectedExecutionException) {
      Log.w(TAG, "Conexões demais; cliente recusado")
      clients.remove(client)
      client.close()
    }
  }

  private fun reply(o: OutputStream, status: String, type: String, body: ByteArray, extra: String = "") {
    o.write(("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
      "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n" +
      "X-Frame-Options: DENY\r\n${extra}Connection: close\r\n\r\n").toByteArray())
    o.write(body)
    o.flush()
  }

  private fun text(o: OutputStream, status: String, message: String = "") =
    reply(o, status, "text/plain; charset=utf-8", message.toByteArray())

  private fun asset(name: String): ByteArray = assets.open(name).use { it.readBytes() }

  private fun streamHead(o: OutputStream, type: String) =
    o.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nCache-Control: no-store\r\n" +
      "Connection: close\r\n\r\n").toByteArray())

  private fun handle(s: Socket) {
    s.soTimeout = 5000
    val o = s.getOutputStream()
    if (!isLocalClient(s.inetAddress)) return text(o, "403 Forbidden", "Somente rede local.")
    val req = readRequest(s.getInputStream()) ?: return text(o, "400 Bad Request")
    if (req.method != "GET") return text(o, "405 Method Not Allowed")

    var authorized = sameSecret(req.cookies["s"] ?: "", token)
    val attempt = req.query["p"]
    if (!authorized && attempt != null) {
      when (guard.check(s.inetAddress.hostAddress ?: "?", attempt)) {
        PinGuard.Result.OK -> authorized = true
        PinGuard.Result.LOCKED -> return text(o, "429 Too Many Requests", "Muitas tentativas. Aguarde alguns minutos.")
        PinGuard.Result.WRONG -> {}
      }
    }
    if (!authorized) {
      if (req.path == "/") return reply(o, "401 Unauthorized", "text/html; charset=utf-8", asset("login.html"))
      return text(o, "401 Unauthorized", "PIN necessário.")
    }
    // Troca o PIN da URL por um cookie de sessão, para não ficar no histórico.
    if (req.path == "/" && attempt != null) {
      return reply(o, "303 See Other", "text/plain", ByteArray(0),
        "Location: /\r\nSet-Cookie: s=$token; Path=/; HttpOnly; SameSite=Strict\r\n")
    }
    route(req, o)
  }

  private fun route(req: Request, o: OutputStream) {
    fun num(k: String): Float? = req.query[k]?.toFloatOrNull()?.takeIf { it.isFinite() }
    val noAccess = "Ative o controle por toque na acessibilidade do celular."
    when (req.path) {
      "/" -> reply(o, "200 OK", "text/html; charset=utf-8", asset("index.html"))
      "/status" -> reply(o, "200 OK", "application/json",
        "{\"audio\":$audioActive,\"touch\":${TouchService.me != null},\"quality\":$level}".toByteArray())
      "/video" -> limited(o) { stream(o) }
      "/audio" -> if (audioActive) limited(o) { sound(o) } else text(o, "503 Service Unavailable", "Sem áudio.")
      "/shot" -> {
        val f = frame
        if (f == null) text(o, "503 Service Unavailable", "Ainda não há imagem.")
        else reply(o, "200 OK", "image/jpeg", f, "Content-Disposition: attachment; filename=\"tela.jpg\"\r\n")
      }
      "/touch" -> {
        val x = num("x")
        val y = num("y")
        val a = num("a")
        val b = num("b")
        val t = num("t")
        val touch = TouchService.me
        if (x == null || y == null || a == null || b == null || t == null) text(o, "400 Bad Request")
        else if (touch == null) text(o, "503 Service Unavailable", noAccess)
        else if (touch.gesture(x, y, a, b, t.toLong())) text(o, "200 OK")
        else text(o, "409 Conflict", "O Android recusou o gesto.")
      }
      "/key" -> key(req.query["k"], o, noAccess)
      "/text" -> {
        val value = req.query["s"]
        val touch = TouchService.me
        if (value == null) text(o, "400 Bad Request")
        else if (touch == null) text(o, "503 Service Unavailable", noAccess)
        else if (touch.type(value)) text(o, "200 OK")
        else text(o, "409 Conflict", "Toque em um campo de texto no celular e envie novamente.")
      }
      "/quality" -> {
        val q = num("q")?.toInt()
        if (q == null || q !in 0..2) {
          text(o, "400 Bad Request")
        } else {
          level = q
          worker?.post { resize(true) }
          text(o, "200 OK")
        }
      }
      else -> text(o, "404 Not Found")
    }
  }

  private fun key(k: String?, o: OutputStream, noAccess: String) {
    if (k == "up" || k == "down") {
      try {
        getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_MUSIC,
          if (k == "up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        text(o, "200 OK")
      } catch (e: SecurityException) {
        Log.w(TAG, "Volume bloqueado", e)
        text(o, "409 Conflict", "O Android bloqueou a mudança de volume (Não perturbe).")
      }
      return
    }
    val action = when (k) {
      "back" -> AccessibilityService.GLOBAL_ACTION_BACK
      "home" -> AccessibilityService.GLOBAL_ACTION_HOME
      "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
      "notif" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
      "lock" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
      else -> return text(o, "400 Bad Request")
    }
    val touch = TouchService.me
    if (touch == null) text(o, "503 Service Unavailable", noAccess)
    else if (touch.performGlobalAction(action)) text(o, "200 OK")
    else text(o, "409 Conflict", "Ação não suportada neste Android.")
  }

  private fun limited(o: OutputStream, block: () -> Unit) {
    try {
      if (streams.incrementAndGet() > MAX_STREAMS) text(o, "503 Service Unavailable", "Espectadores demais.")
      else block()
    } finally {
      streams.decrementAndGet()
    }
  }

  private fun stream(o: OutputStream) {
    streamHead(o, "multipart/x-mixed-replace; boundary=f")
    var last: ByteArray? = null
    var idle = 0
    while (on) {
      val f = frame
      if (f != null && (f !== last || ++idle > 20)) {
        o.write("--f\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.size}\r\n\r\n".toByteArray())
        o.write(f)
        o.write("\r\n".toByteArray())
        o.flush()
        last = f
        idle = 0
      }
      Thread.sleep(FRAME_MS)
    }
  }

  private fun sound(o: OutputStream) {
    streamHead(o, "audio/wav")
    val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    h.put("RIFF".toByteArray()).putInt(Int.MAX_VALUE).put("WAVEfmt ".toByteArray()).putInt(16)
    h.putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
    h.put("data".toByteArray()).putInt(Int.MAX_VALUE - 36)
    o.write(h.array())
    val q = LinkedBlockingQueue<ByteArray>()
    listeners.add(q)
    try {
      while (on && audioActive) q.poll(1, TimeUnit.SECONDS)?.let { o.write(it) }
    } finally {
      listeners.remove(q)
    }
  }

  // ---------- encerramento ----------

  override fun onDestroy() {
    synchronized(serverLock) {
      on = false
      closeLogged("servidor") { server?.close() }
      server = null
    }
    activePin = null
    starting = false
    clients.forEach { closeLogged("cliente") { it.close() } }
    clients.clear()
    pool.shutdownNow()
    listeners.clear()
    recorder?.let { rec ->
      synchronized(rec) {
        if (rec.state == AudioRecord.STATE_INITIALIZED) closeLogged("áudio") { rec.stop() }
      }
    }
    recorder = null
    displayListener?.let { getSystemService(DisplayManager::class.java).unregisterDisplayListener(it) }
    displayListener = null
    projectionCallback?.let { projection?.unregisterCallback(it) }
    // Libera o vídeo na própria thread, para não fechar o leitor durante a codificação.
    worker?.let { handler ->
      handler.post {
        closeLogged("tela virtual") { display?.release() }
        display = null
        closeLogged("leitor") { reader?.close() }
        reader = null
        padded?.recycle()
        padded = null
        scratch = null
        frame = null
        handler.looper.quitSafely()
      }
    }
    closeLogged("projeção") { projection?.stop() }
    projection = null
    notifyUi()
    super.onDestroy()
  }

  private fun closeLogged(what: String, block: () -> Unit) {
    try {
      block()
    } catch (e: Exception) {
      Log.w(TAG, "Falha ao fechar $what", e)
    }
  }
}
