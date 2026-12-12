package com.yagay.ycoda

internal object QuickJs {
    init {
        System.loadLibrary("ycoda_quickjs")
    }

    fun evaluate(script: String, bridge: Bridge, timeoutMs: Int): String =
        evaluateNative(script.encodeToByteArray(), bridge, timeoutMs).decodeToString()

    private external fun evaluateNative(script: ByteArray, bridge: Bridge, timeoutMs: Int): ByteArray

    class Bridge(private val dispatch: (String) -> String) {
        @Suppress("unused") // Called by JNI.
        fun call(request: ByteArray): ByteArray = dispatch(request.decodeToString()).encodeToByteArray()
    }
}
