package br.espelho

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NetTest {
  private fun parse(s: String) = readRequest(s.byteInputStream())

  @Test fun parsesQueryAndCookie() {
    val r = parse("GET /text?s=a%20b%26c HTTP/1.1\r\nHost: x\r\nCookie: s=abc\r\n\r\n")!!
    assertEquals("/text", r.path)
    assertEquals("a b&c", r.query["s"])
    assertEquals("abc", r.cookies["s"])
  }

  @Test fun rejectsBadRequests() {
    assertNull(parse("lixo\r\n\r\n"))
    assertNull(parse("GET /?p=%zz HTTP/1.1\r\n\r\n"))
    assertNull(parse("GET /" + "a".repeat(9000) + " HTTP/1.1\r\n\r\n"))
    assertNull(parse("GET / HTTP/1.1\r\n"))
  }

  @Test fun locksAfterFiveWrongPins() {
    var time = 0L
    val g = PinGuard("123456") { time }
    repeat(5) { assertEquals(PinGuard.Result.WRONG, g.check("a", "000000")) }
    assertEquals(PinGuard.Result.LOCKED, g.check("a", "123456"))
    assertEquals(PinGuard.Result.OK, g.check("b", "123456"))
    time = 60_000
    assertEquals(PinGuard.Result.OK, g.check("a", "123456"))
  }

  @Test fun locksEveryoneAfterThirtyFailures() {
    val g = PinGuard("123456") { 0L }
    repeat(30) { g.check("c$it", "000000") }
    assertEquals(PinGuard.Result.LOCKED, g.check("novo", "123456"))
  }

  @Test fun onlyLocalClients() {
    assertTrue(isLocalClient(InetAddress.getByName("192.168.1.5")))
    assertTrue(isLocalClient(InetAddress.getByName("fd00::1")))
    assertFalse(isLocalClient(InetAddress.getByName("8.8.8.8")))
  }
}
