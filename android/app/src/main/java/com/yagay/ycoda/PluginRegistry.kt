package com.yagay.ycoda

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

internal class PluginRegistry(private val context: Context) {
    private val directory = File(context.filesDir, "plugins")
    private val settings = context.getSharedPreferences("plugin-registry", Context.MODE_PRIVATE)

    data class Installed(val plugin: PluginPackage, val enabled: Boolean)
    data class Candidate(val plugin: PluginPackage, val archive: ByteArray?)
    @Volatile var loadFailures: Map<String, String> = emptyMap()
        private set

    fun sample(): Candidate = Candidate(PluginPackage.sample(context), null)

    fun inspect(input: InputStream): Candidate {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= 32 * 1024 * 1024) { "插件包超过 32 MB" }
            output.write(buffer, 0, count)
        }
        val bytes = output.toByteArray()
        val plugin = PluginPackage.read(bytes.inputStream())
        require(plugin.id != SAMPLE_ID) { "插件标识与内置试听示例重复" }
        return Candidate(plugin, bytes)
    }

    fun load(): List<Installed> {
        val failures = linkedMapOf<String, String>()
        val installed = directory.listFiles().orEmpty().asSequence()
            .filter { it.name.endsWith(".codaplugin") || it.name.endsWith(".codaplugin.bak") }
            .map { it.name.removeSuffix(".bak").removeSuffix(".codaplugin") }
            .distinct().sorted().mapNotNull { id ->
                try {
                    require(id.matches(Regex("[a-z0-9-]{1,64}")))
                    val plugin = archive(id).openRead().use(PluginPackage::read)
                    require(plugin.id == id)
                    Installed(plugin, settings.getBoolean("enabled-$id", true))
                } catch (failure: Exception) {
                    failures[id] = "插件包读取失败：" + failure.javaClass.simpleName
                    PluginDiagnostics.record(id, "", "archive.load", failure.javaClass.simpleName)
                    null
                }
            }.toList()
        loadFailures = failures
        if (!settings.contains("enabled-$SAMPLE_ID")) return installed
        return listOf(Installed(sample().plugin, settings.getBoolean("enabled-$SAMPLE_ID", false))) + installed
    }

    fun install(candidate: Candidate) {
        val id = candidate.plugin.id
        candidate.archive?.let { bytes ->
            check(directory.isDirectory || directory.mkdirs())
            val file = archive(id)
            val wasInstalled = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()
            if (wasInstalled) {
                val previous = file.openRead().use(PluginPackage::read)
                require(previous.signerFingerprint == null || previous.signerFingerprint == candidate.plugin.signerFingerprint) {
                    "更新包的作者签名与已安装插件不同"
                }
            }
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        }
        setEnabled(id, true)
    }

    fun canExport(id: String): Boolean = id != SAMPLE_ID

    /** Export the exact installed archive, not a reconstructed or re-signed package.
     * Account data, cookies, secrets and runtime storage are not part of this export. */
    fun exportArchive(id: String): ByteArray {
        require(id.matches(Regex("[a-z0-9-]{1,64}")) && canExport(id)) { "该插件不可导出" }
        val bytes = archive(id).openRead().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 32 * 1024 * 1024) { "插件包超过 32 MB" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        require(PluginPackage.read(bytes.inputStream()).id == id) { "插件标识不匹配" }
        return bytes
    }

    fun setEnabled(id: String, enabled: Boolean) {
        check(settings.edit().putBoolean("enabled-$id", enabled).commit())
    }

    private fun archive(id: String) = AtomicFile(File(directory, "$id.codaplugin"))

    private companion object {
        const val SAMPLE_ID = "sample-previews"
    }
}
