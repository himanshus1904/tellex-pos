package com.tellex.pos

import com.tellex.pos.integrations.BodyType
import com.tellex.pos.integrations.ChannelState
import com.tellex.pos.integrations.Decision
import com.tellex.pos.integrations.HeaderKV
import com.tellex.pos.integrations.HttpEngine
import com.tellex.pos.integrations.HttpMethod
import com.tellex.pos.integrations.HttpProfile
import com.tellex.pos.integrations.HttpRequest
import com.tellex.pos.integrations.HttpResponse
import com.tellex.pos.integrations.HttpTransport
import com.tellex.pos.integrations.MessageText
import com.tellex.pos.integrations.MsgChannel
import com.tellex.pos.integrations.MsgEvent
import com.tellex.pos.integrations.OutboxPolicy
import com.tellex.pos.integrations.PhoneFormat
import com.tellex.pos.integrations.SendContext
import com.tellex.pos.integrations.SendOutcome
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.time.LocalDateTime
import java.time.ZoneId

class HttpProfileValidationTest {
    private val ok = HttpProfile(url = "https://sms.example.in/send?key={key}&to={to}&text={msg}&tid={template}")

    @Test fun acceptsTypicalProfiles() {
        assertEquals(emptyList<String>(), HttpEngine.validate(ok))
        val json = HttpProfile(HttpMethod.POST, "https://api.example.in/v1/messages", listOf(HeaderKV("Authorization", "Bearer {key}")), BodyType.JSON,
            """{"to":"{to}","type":"template","template":{"name":"{template}","language":{"code":"{lang}"},"components":[{"type":"body","parameters":[{"type":"text","text":"{var1}"},{"type":"text","text":"{var2}"}]}]}}""")
        assertEquals(emptyList<String>(), HttpEngine.validate(json))
        val form = HttpProfile(HttpMethod.POST, "https://api.example.in/send", emptyList(), BodyType.FORM, "apikey={key}&numbers={to}&message={msg}")
        assertEquals(emptyList<String>(), HttpEngine.validate(form))
    }

    @Test fun rejectsUnsafeOrBrokenProfiles() {
        assertTrue(HttpEngine.validate(ok.copy(url = "http://sms.example.in/send?to={to}&m={msg}")).any { "https" in it })
        assertTrue(HttpEngine.validate(ok.copy(url = "https://{user}.example.in/send?to={to}&m={msg}")).any { "server name" in it })
        assertTrue(HttpEngine.validate(ok.copy(url = "https://sms.example.in/send?m={msg}")).any { "{to}" in it })
        assertTrue(HttpEngine.validate(ok.copy(url = "https://sms.example.in/send?to={to}")).any { "{msg}" in it })
        assertTrue(HttpEngine.validate(ok.copy(url = "https://sms.example.in/send?to={mobile}&m={msg}")).any { "{mobile}" in it })
        assertTrue(HttpEngine.validate(ok.copy(headers = listOf(HeaderKV("X Bad", "1")))).any { "Header name" in it })
        assertTrue(HttpEngine.validate(ok.copy(headers = listOf(HeaderKV("Host", "evil")))).any { "automatically" in it })
        assertTrue(HttpEngine.validate(ok.copy(bodyType = BodyType.JSON, body = "{}")).any { "GET" in it })
        assertTrue(HttpEngine.validate(HttpProfile(HttpMethod.POST, "https://a.in/x", bodyType = BodyType.JSON, body = """{"to":{to},"m":"{msg}"""")).any { "JSON" in it })
        assertTrue(HttpEngine.validate(ok.copy(balanceUrl = "https://a.in/bal?to={to}")).any { "Balance" in it })
        assertTrue(HttpEngine.validate(HttpProfile(url = "")).isNotEmpty())
    }
}

class HttpRequestBuildTest {
    private val ctx = SendContext(apiKey = "SECRET-KEY-123", senderId = "TELLEX", entityId = "1201", templateId = "1107", to = "9876543210",
        message = "Bill #12 & total: ₹450.00\nThanks", params = listOf("Rahul", "450.00"))

    @Test fun urlValuesAreEncodedAndCannotAddParameters() {
        val r = HttpEngine.buildSend(HttpProfile(url = "https://sms.example.in/send?key={key}&to={to}&text={msg}"), ctx.copy(message = "a&to=9999999999#x"))
        val q = URI(r.url).rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        assertEquals(setOf("key", "to", "text"), q.keys)
        assertEquals("9876543210", q["to"])
        assertEquals("a&to=9999999999#x", q["text"])
        assertNull(r.body)
    }

    @Test fun jsonValuesAreEscapedAndCannotAddFields() {
        val p = HttpProfile(HttpMethod.POST, "https://a.in/m", bodyType = BodyType.JSON, body = """{"to":"{to}","text":"{msg}","p":["{var1}","{var2}"]}""", phoneFormat = PhoneFormat.WITH_91)
        val r = HttpEngine.buildSend(p, ctx.copy(message = "x\",\"admin\":true,\"y\":\"\n\\"))
        val o = Json.parseToJsonElement(String(r.body!!)).jsonObject
        assertEquals(setOf("to", "text", "p"), o.keys)
        assertEquals("919876543210", o["to"]!!.jsonPrimitive.content)
        assertEquals("x\",\"admin\":true,\"y\":\"\n\\", o["text"]!!.jsonPrimitive.content)
        assertTrue(r.contentType!!.startsWith("application/json"))
    }

    @Test fun formValuesAreEncoded() {
        val p = HttpProfile(HttpMethod.POST, "https://a.in/m", bodyType = BodyType.FORM, body = "to={to}&message={msg}")
        val r = HttpEngine.buildSend(p, ctx)
        val f = String(r.body!!).split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        assertEquals(ctx.message, f["message"])
        assertEquals(2, f.size)
    }

    @Test fun headerValuesCannotInjectNewLines() {
        val p = HttpProfile(url = "https://a.in/m?to={to}&m={msg}", headers = listOf(HeaderKV("X-Sender", "{sender}")))
        val r = HttpEngine.buildSend(p, ctx.copy(senderId = "AB\r\nX-Evil: 1"))
        assertFalse(r.headers.single().value.contains('\n') || r.headers.single().value.contains('\r'))
    }

    @Test fun phoneNumbers() {
        assertEquals("9876543210", HttpEngine.normalizeIndianMobile("+91 98765 43210"))
        assertEquals("9876543210", HttpEngine.normalizeIndianMobile("09876543210"))
        assertEquals("9876543210", HttpEngine.normalizeIndianMobile("919876543210"))
        assertNull(HttpEngine.normalizeIndianMobile("0141-2345678"))
        assertNull(HttpEngine.normalizeIndianMobile("5876543210"))
        assertNull(HttpEngine.normalizeIndianMobile(""))
        assertEquals("+919876543210", HttpEngine.formatPhone("9876543210", PhoneFormat.PLUS_91))
    }
}

class ReplyClassificationTest {
    private val p = HttpProfile(url = "https://a.in/m?to={to}&m={msg}", messageIdField = "data.0.id")
    private val secrets = listOf("SECRET-KEY-123")

    @Test fun outcomes() {
        assertEquals(SendOutcome.Sent("m-9"), HttpEngine.classify(p, HttpResponse(200, """{"data":[{"id":"m-9"}]}"""), secrets))
        assertEquals(SendOutcome.Sent(""), HttpEngine.classify(p, HttpResponse(202, "queued"), secrets))
        assertTrue(HttpEngine.classify(p.copy(failureContains = "error"), HttpResponse(200, """{"status":"ERROR","msg":"low balance"}"""), secrets) is SendOutcome.Rejected)
        assertTrue(HttpEngine.classify(p.copy(successContains = "success"), HttpResponse(200, """{"status":"fail"}"""), secrets) is SendOutcome.Rejected)
        assertTrue(HttpEngine.classify(p, HttpResponse(429, ""), secrets) is SendOutcome.Retry)
        assertTrue(HttpEngine.classify(p, HttpResponse(503, ""), secrets) is SendOutcome.Retry)
        assertTrue(HttpEngine.classify(p, HttpResponse(401, "bad key"), secrets) is SendOutcome.Rejected)
        assertTrue(HttpEngine.classify(p, HttpResponse(302, ""), secrets) is SendOutcome.Rejected)
    }

    @Test fun keyNeverAppearsInErrors() {
        val o = HttpEngine.classify(p, HttpResponse(400, "invalid key SECRET-KEY-123 for user"), secrets) as SendOutcome.Rejected
        assertFalse(o.reason.contains("SECRET-KEY-123"))
        assertTrue(o.reason.contains("•••"))
    }

    @Test fun networkFailureIsRetriedAndRedacted() = runTest {
        val t = HttpTransport { throw java.net.SocketTimeoutException("timeout to https://a.in/m?key=SECRET-KEY-123") }
        val o = HttpEngine.send(t, p, SendContext(apiKey = "SECRET-KEY-123", to = "9876543210", message = "hi"))
        assertTrue(o is SendOutcome.Retry)
        assertFalse((o as SendOutcome.Retry).reason.contains("SECRET-KEY-123"))
    }

    @Test fun sendPassesTheBuiltRequest() = runTest {
        var seen: HttpRequest? = null
        val t = HttpTransport { r -> seen = r; HttpResponse(200, """{"data":[{"id":"x1"}]}""") }
        val o = HttpEngine.send(t, p, SendContext(apiKey = "k", to = "9876543210", message = "hi there"))
        assertEquals(SendOutcome.Sent("x1"), o)
        assertTrue(seen!!.url.contains("m=hi%20there"))
    }

    @Test fun balance() = runTest {
        val bp = p.copy(balanceUrl = "https://a.in/bal?key={key}", balanceField = "credits")
        val ok = HttpEngine.balance({ HttpResponse(200, """{"credits":5120}""") }, bp, SendContext(apiKey = "k", to = "", message = ""))
        assertEquals(HttpEngine.BalanceResult.Ok("5120"), ok)
        assertNull(HttpEngine.balance({ HttpResponse(200, "") }, p, SendContext(apiKey = "k", to = "", message = "")))
        assertTrue(HttpEngine.balance({ HttpResponse(401, "") }, bp, SendContext(apiKey = "k", to = "", message = "")) is HttpEngine.BalanceResult.Failed)
    }

    @Test fun jsonPaths() {
        assertEquals("7", HttpEngine.jsonField("""{"a":{"b":[1,{"c":7}]}}""", "a.b.1.c"))
        assertNull(HttpEngine.jsonField("""{"a":1}""", "a.b"))
        assertNull(HttpEngine.jsonField("not json", "a"))
        assertNull(HttpEngine.jsonField("""{"a":null}""", "a"))
    }
}

class MessageTextTest {
    private val vars = mapOf("customer" to "Rahul\nKumar", "restaurant" to "A Very Long Restaurant Name Private Limited", "bill" to "12", "amount" to "450.00")

    @Test fun smsValuesAreCleanedAndCutForDlt() {
        val t = MessageText.render("Dear {customer}, {restaurant} bill {bill} Rs {amount}", vars, MsgChannel.SMS)
        assertEquals("Dear Rahul Kumar, A Very Long Restaurant Name Pr bill 12 Rs 450.00", t)
        val w = MessageText.render("{restaurant}", vars, MsgChannel.WHATSAPP)
        assertEquals("A Very Long Restaurant Name Private Limited", w)
    }

    @Test fun unknownNamesAreFound() {
        assertEquals(setOf("total"), MessageText.unknownVars(MsgEvent.BILL_PAID, "Hi {customer}, total {total}"))
        assertTrue(MsgEvent.entries.all { e -> MessageText.unknownVars(e, e.defaultText).isEmpty() })
    }

    @Test fun params() {
        assertEquals(listOf("Rahul Kumar", "450.00", "-"), MessageText.params(listOf("customer", "amount", "missing"), vars))
        assertEquals(listOf("a", "b"), MessageText.parseParams(" a, ,b ,"))
    }
}

class OutboxPolicyTest {
    private val now = 1_000_000L
    private fun st(c: MsgChannel, ready: Boolean = true, healthy: Boolean = true, tpl: Boolean = true, optIn: Boolean = false) = ChannelState(c, ready, healthy, tpl, optIn)
    private val all = MsgChannel.entries.associateWith { st(it) }
    private val order = listOf(MsgChannel.WHATSAPP, MsgChannel.RCS, MsgChannel.SMS)

    private fun decide(states: Map<MsgChannel, ChannelState> = all, tried: Set<MsgChannel> = emptySet(), consent: Boolean = true, hour: Int = 12, expires: Long = now + 60_000, ord: List<MsgChannel> = order) =
        OutboxPolicy.decide(now, expires, consent, tried, ord, states, hour, "last")

    @Test fun firstReadyChannelInOrder() = assertEquals(Decision.Send(MsgChannel.WHATSAPP), decide())

    @Test fun expired() = assertTrue(decide(expires = now) is Decision.Expire)

    @Test fun whatsappNeedsConsentElseFallsBack() {
        val s = all + (MsgChannel.WHATSAPP to st(MsgChannel.WHATSAPP, optIn = true))
        assertEquals(Decision.Send(MsgChannel.RCS), decide(s, consent = false))
        assertEquals(Decision.Send(MsgChannel.WHATSAPP), decide(s, consent = true))
    }

    @Test fun rcsOnlyInDaytime() {
        assertEquals(Decision.Send(MsgChannel.SMS), decide(tried = setOf(MsgChannel.WHATSAPP), hour = 23))
        val onlyRcs = decide(ord = listOf(MsgChannel.RCS), hour = 23)
        assertTrue(onlyRcs is Decision.Wait)
    }

    @Test fun brokenConnectionWaitsInsteadOfFailing() {
        val s = mapOf(MsgChannel.SMS to st(MsgChannel.SMS, healthy = false))
        val d = decide(s, ord = listOf(MsgChannel.SMS), expires = now + 3_600_000)
        assertTrue(d is Decision.Wait)
        assertEquals(now + OutboxPolicy.WAIT_MS, (d as Decision.Wait).until)
        val near = decide(s, ord = listOf(MsgChannel.SMS), expires = now + 1000) as Decision.Wait
        assertEquals(now + 1000, near.until)
    }

    @Test fun uncheckedConnectionHoldsMessages() {
        val s = mapOf(MsgChannel.SMS to ChannelState(MsgChannel.SMS, ready = true, healthy = true, hasTemplate = true, requiresOptIn = false, unchecked = true))
        val d = decide(s, ord = listOf(MsgChannel.SMS), expires = now + 3_600_000)
        assertTrue(d is Decision.Wait && "not checked" in d.reason)
        // a working channel later in the order is still used straight away
        val s2 = s + (MsgChannel.WHATSAPP to st(MsgChannel.WHATSAPP))
        assertEquals(Decision.Send(MsgChannel.WHATSAPP), decide(s2, ord = listOf(MsgChannel.SMS, MsgChannel.WHATSAPP)))
    }

    @Test fun notSetUpIsSkipped() {
        val s = mapOf(MsgChannel.SMS to st(MsgChannel.SMS, ready = false))
        assertTrue(decide(s, ord = listOf(MsgChannel.SMS)) is Decision.Skip)
        assertTrue(decide(mapOf(MsgChannel.SMS to st(MsgChannel.SMS, tpl = false)), ord = listOf(MsgChannel.SMS)) is Decision.Skip)
        assertTrue(decide(all, ord = emptyList()) is Decision.Skip)
    }

    @Test fun everyChannelRejectedFails() {
        assertTrue(decide(tried = order.toSet()) is Decision.Fail)
    }

    @Test fun backoffGrowsAndCaps() {
        assertEquals(30_000L, OutboxPolicy.backoff(1))
        assertEquals(300_000L, OutboxPolicy.backoff(4))
        assertEquals(1_800_000L, OutboxPolicy.backoff(50))
        assertEquals(30_000L, OutboxPolicy.backoff(0))
    }

    @Test fun feedbackNeverAtNight() {
        val z = ZoneId.of("Asia/Kolkata")
        fun at(h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, 3, h, m).atZone(z).toInstant().toEpochMilli()
        assertEquals(LocalDateTime.of(2026, 12, 4, 9, 0).atZone(z).toInstant().toEpochMilli(), OutboxPolicy.politeTime(at(22, 30), z))
        assertEquals(at(9), OutboxPolicy.politeTime(at(7), z))
        assertEquals(at(15), OutboxPolicy.politeTime(at(15), z))
    }

    @Test fun channelListParsing() {
        assertEquals(listOf(MsgChannel.SMS, MsgChannel.WHATSAPP), OutboxPolicy.parseChannels("SMS, WHATSAPP,SMS,FAX"))
    }
}
