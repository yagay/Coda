package com.yagay.ycoda

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class QrSessionTest {
    @Test fun loginPreservesJavaScriptStateAcrossPolls() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manifest = JSONObject("""{"id":"qr-test","sources":[{"id":"qr-test","requires":["auth@1"]}]}""")
        val script = """
            module.exports.activate = coda => {
                let key;
                let checks = 0;
                coda.sources.register({id:'qr-test',capabilities:{'auth@1':{
                    async createQr(channel) { key = 'state-' + channel; return {key,url:'https://example.com/qr'}; },
                    async checkLogin(input) {
                        if (input !== key) return {status:'expired'};
                        if (++checks === 1) return {status:'scanned'};
                        return {status:'confirmed',credentials:{test:'ok'}};
                    }
                }}});
            };
        """.trimIndent()
        val plugin = PluginPackage(manifest, script, JSONObject())
        val events = mutableListOf<String>()
        val result = PluginHost(context, plugin).loginQrSession("qr-test", "qq",
            onEvent = { events.add(it.getString("type")); Unit },
            awaitPoll = {})
        assertEquals(listOf("created", "scanned"), events)
        assertEquals("confirmed", result.getString("status"))
        assertEquals("ok", result.getJSONObject("credentials").getString("test"))
    }
}
