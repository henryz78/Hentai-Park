package com.hentaipark.hentai_park

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import uniffi.park_ffi.SystemProxyResolver

internal object AndroidSystemProxy : SystemProxyResolver {
    override fun resolve(origin: String): String? = try {
        val route = ProxySelector.getDefault()?.select(URI(origin))?.firstOrNull()
        when (route?.type()) {
            Proxy.Type.DIRECT -> ""
            Proxy.Type.HTTP -> {
                val address = route.address() as InetSocketAddress
                URI("http", null, address.hostString, address.port, "/", null, null).toASCIIString()
            }
            else -> null
        }
    } catch (_: Exception) {
        null
    }
}
