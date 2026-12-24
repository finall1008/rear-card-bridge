package dev.finall.rearcardbridge.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeProviderOutboxTest {
    @Test
    fun extractsAndUnescapesXmlOutboxSlice() {
        val xmlSlice = """<string name="bridge_outbox">{&quot;batch&quot;:&quot;b1-1&quot;,&quot;text&quot;:&quot;a &amp; b &lt;c&gt; &apos;d&apos; &#10;&#x41;&quot;,&quot;raw&quot;:&quot;&amp;quot;&quot;}</string>"""
        val extracted = BridgeProvider.extractBridgeOutbox(xmlSlice)
        assertEquals(
            """{"batch":"b1-1","text":"a & b <c> 'd' ${"\n"}A","raw":"&quot;"}""",
            extracted,
        )
    }

    @Test
    fun passesThroughRawJsonAndDecodesPreStrippedXmlSlice() {
        val rawJson = """{"batch":"b2","text":"&amp;","requests":[]}"""
        assertEquals(rawJson, BridgeProvider.extractBridgeOutbox(rawJson, fromXml = false))
        val mamlStripped = """{"batch":"b3","text":"a &amp; b &lt;tag&gt; &amp;quot;"}"""
        assertEquals(
            """{"batch":"b3","text":"a & b <tag> &quot;"}""",
            BridgeProvider.extractBridgeOutbox(mamlStripped, fromXml = true),
        )
        assertEquals("", BridgeProvider.extractBridgeOutbox(""))
        assertEquals("", BridgeProvider.extractBridgeOutbox("""<string name="bridge_outbox"></string>"""))
        assertEquals("", BridgeProvider.extractBridgeOutbox("""<string name="other">{&quot;batch&quot;:&quot;x&quot;}</string>"""))
    }
}
