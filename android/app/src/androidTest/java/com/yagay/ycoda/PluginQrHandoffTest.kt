package com.yagay.ycoda

import org.junit.Assert.*
import org.junit.Test

class PluginQrHandoffTest {
    @Test fun selectsKnownAppsAndChannels() {
        assertEquals("com.tencent.mm", PluginQrHandoff.target("qq", "wechat")?.packageName)
        assertEquals("com.tencent.mobileqq", PluginQrHandoff.target("qq", "qq")?.packageName)
        assertEquals("com.netease.cloudmusic", PluginQrHandoff.target("netease", null)?.packageName)
        assertEquals("com.kugou.android", PluginQrHandoff.target("kugou", null)?.packageName)
        assertEquals("cn.wenyu.bodian", PluginQrHandoff.target("bodian", null)?.packageName)
        assertEquals("com.luna.music", PluginQrHandoff.target("qishui", null)?.packageName)
        assertNull(PluginQrHandoff.target("unknown", "wechat"))
    }
}
