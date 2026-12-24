package br.espelho

import java.io.InputStream
import java.net.InetAddress
import java.net.URLDecoder
import java.security.MessageDigest

// Lógica sem dependências do Android, para permitir testes na JVM.

class Request(val method: String, val path: String, val query: Map<String, String>, val cookies: Map<String, String>)

/** Lê a requisição inteira (linha e cabeçalhos). Retorna null se for inválida ou grande demais. */
fun readRequest(input: InputStream, limit: Int = 8192): Request? {
  val head = StringBuilder()
  while (!head.endsWith("\r\n\r\n")) {
    val c = input.read()
    if (c < 0 || head.length >= limit) return null
    head.append(c.toChar())
  }
  val lines = head.toString().split("\r\n")
  val first = lines[0].split(" ")
  if (first.size != 3 || !first[1].startsWith("/")) return null
  val query = mutableMapOf<String, String>()
  try {
    first[1].substringAfter('?', "").split("&").filter { it.isNotEmpty() }.forEach {
      query[URLDecoder.decode(it.substringBefore('='), "UTF-8")] =
        URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
    }
  } catch (e: IllegalArgumentException) {
    return null
  }
  val cookies = lines.drop(1).filter { it.startsWith("Cookie:", ignoreCase = true) }
    .flatMap { it.substringAfter(':').split(";") }
    .associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }
  return Request(first[0], first[1].substringBefore('?'), query, cookies)
}

fun sameSecret(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

/** Limita tentativas de PIN por endereço e no total. Sessões já autenticadas não são afetadas. */
class PinGuard(private val pin: String, private val now: () -> Long) {
  enum class Result { OK, WRONG, LOCKED }

  private class Tries(var count: Int = 0, var until: Long = 0)
  private val byClient = HashMap<String, Tries>()
  private val total = Tries()

  @Synchronized fun check(client: String, attempt: String): Result {
    val t = byClient.getOrPut(client) { Tries() }
    val time = now()
    if (time < t.until || time < total.until) return Result.LOCKED
    if (sameSecret(attempt, pin)) {
      t.count = 0
      return Result.OK
    }
    if (++t.count >= 5) { t.count = 0; t.until = time + 60_000 }
    if (++total.count >= 30) { total.count = 0; total.until = time + 300_000 }
    return Result.WRONG
  }
}

/** Aceita somente clientes de rede local. */
fun isLocalClient(a: InetAddress): Boolean =
  a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress ||
    (a.address.size == 16 && (a.address[0].toInt() and 0xFE) == 0xFC)
