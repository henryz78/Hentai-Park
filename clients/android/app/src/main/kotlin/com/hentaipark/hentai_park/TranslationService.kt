package com.hentaipark.hentai_park

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.park_ffi.SourceService

internal object TranslationService {
    private val configLock = Mutex()
    private fun file(context: Context) = AtomicFile(File(context.filesDir, "park/translation_api.json"))

    private fun read(context: Context): JSONObject = try {
        file(context).openRead().bufferedReader().use { JSONObject(it.readText()) }
    } catch (_: FileNotFoundException) {
        JSONObject()
    }

    suspend fun config(context: Context): JSONObject = withContext(Dispatchers.IO) {
        configLock.withLock { read(context) }
    }

    private fun validate(base: String, model: String) {
        val uri = URI(base)
        require(base.length <= 2048 && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null)
        require(uri.scheme == "https" || (uri.scheme == "http" && uri.host in listOf("localhost", "127.0.0.1", "[::1]")))
        require(model.isNotBlank() && model.length <= 200)
    }

    fun sync(context: Context, service: SourceService) {
        val cfg = read(context)
        val enabled = cfg.optBoolean("enabled")
        if (!enabled) {
            service.configureCustomTranslation(false, "", "", "")
            return
        }
        val base = cfg.optString("baseUrl").trim().trimEnd('/')
        val model = cfg.optString("model").trim()
        val ref = cfg.optString("secretRef")
        val key = if (ref.startsWith("translate_api_") && base.startsWith("https://")) {
            runCatching {
                val backend = runBlocking { vault(context) }
                backend.read(backend.addPrefixToKey(ref))
            }.getOrNull().orEmpty()
        } else {
            ""
        }
        runCatching {
            validate(base, model)
            service.configureCustomTranslation(true, base, model, key)
        }.onFailure {
            service.configureCustomTranslation(false, "", "", "")
        }
    }

    suspend fun save(
        context: Context,
        enabled: Boolean,
        endpoint: String,
        model: String,
        typedKey: String,
        clearKey: Boolean,
    ) = withContext(Dispatchers.IO) {
        val base = endpoint.trim().trimEnd('/')
        val trimmedModel = model.trim()
        if (enabled || base.isNotEmpty() || trimmedModel.isNotEmpty()) {
            validate(base, trimmedModel)
        }
        require(typedKey.length <= 4096 && typedKey.none { it.code < 32 || it.code == 127 })
        configLock.withLock {
            val next = read(context)
            val old = next.optString("secretRef").takeIf { it.startsWith("translate_api_") }.orEmpty()
            var ref = old.takeIf { !clearKey && next.optString("baseUrl") == base }.orEmpty()
            require(!base.startsWith("http:") || (ref.isEmpty() && typedKey.isBlank()))
            val backend = if (typedKey.isNotBlank() || (old.isNotEmpty() && old != ref)) vault(context) else null
            if (typedKey.isNotBlank()) {
                ref = "translate_api_" + UUID.randomUUID()
                backend!!.write(backend.addPrefixToKey(ref), typedKey.trim())
            }
            next.put("enabled", enabled)
                .put("baseUrl", base)
                .put("model", trimmedModel)
                .put("secretRef", ref)
            val dest = file(context)
            try {
                val out = dest.startWrite()
                try {
                    out.write(next.toString().toByteArray())
                    dest.finishWrite(out)
                } catch (error: Exception) {
                    dest.failWrite(out)
                    throw error
                }
            } catch (error: Exception) {
                if (ref.isNotEmpty() && ref != old) backend?.delete(backend.addPrefixToKey(ref))
                throw error
            }
            if (old.isNotEmpty() && old != ref) backend?.delete(backend.addPrefixToKey(old))
        }
        sync(context, AndroidSources.get(context))
    }
}
