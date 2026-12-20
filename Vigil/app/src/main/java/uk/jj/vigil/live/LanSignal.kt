// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.live

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uk.jj.vigil.core.LanCodec
import uk.jj.vigil.core.SignalAnswer
import uk.jj.vigil.core.SignalOffer
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

private const val TAG = "VigilLan"
private const val SOCKET_TIMEOUT_MS = 8_000

private fun serviceName(cameraId: String) = "Vigil-" + cameraId.take(12)

/**
 * The camera's end of the same-Wi-Fi shortcut: a small listener, announced on the local network,
 * that accepts a signed link request and returns the camera's signed reply.
 */
class LanServer(
    context: Context,
    private val cameraId: String,
    private val key: String,
    private val accept: suspend (SignalOffer) -> SignalAnswer?,
) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: ServerSocket? = null
    private var registration: NsdManager.RegistrationListener? = null

    fun start() {
        if (server != null) return
        try {
            val socket = ServerSocket(0)
            server = socket
            scope.launch { listen(socket) }
            announce(socket.localPort)
        } catch (t: Throwable) {
            Log.w(TAG, "Same-Wi-Fi listener could not start", t)
            stop()
        }
    }

    fun stop() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        runCatching { server?.close() }
        server = null
        scope.cancel()
    }

    private suspend fun listen(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                break
            }
            scope.launch { serve(client) }
        }
    }

    private suspend fun serve(client: Socket) {
        client.use { c ->
            try {
                c.soTimeout = SOCKET_TIMEOUT_MS
                LanCodec.serve(DataInputStream(c.getInputStream()), DataOutputStream(c.getOutputStream()), key, cameraId) { session, sdp ->
                    accept(SignalOffer(session, sdp, System.currentTimeMillis()))?.sdp
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Same-Wi-Fi request failed", t)
            }
        }
    }

    private fun announce(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = serviceName(cameraId)
            serviceType = LanCodec.SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "Could not announce on the local network ($code)")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }
        registration = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { registration = null }
    }
}

/** The viewer's end: looks for the camera on the local network and, if it is there, links through it. */
class LanClient(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    /**
     * @return the camera's reply, or null if the camera is not on this network (or did not accept).
     * Never throws: a failure here just means the slower route through Drive is used instead.
     */
    suspend fun exchange(cameraId: String, key: String, offer: SignalOffer, findTimeoutMs: Long = 2_000): SignalAnswer? {
        val address = withTimeoutOrNull(findTimeoutMs) { find(cameraId) } ?: return null
        return withContext(Dispatchers.IO) {
            try {
                Socket().use { socket ->
                    socket.connect(address, 3_000)
                    socket.soTimeout = SOCKET_TIMEOUT_MS
                    LanCodec.ask(
                        DataInputStream(socket.getInputStream()), DataOutputStream(socket.getOutputStream()),
                        key, cameraId, offer.session, offer.sdp,
                    )?.let { SignalAnswer(offer.session, it) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Same-Wi-Fi link failed", t)
                null
            }
        }
    }

    @Suppress("DEPRECATION") // resolveService is the form available on every Android version we support.
    private suspend fun find(cameraId: String): InetSocketAddress? {
        val wanted = serviceName(cameraId)
        val found = CompletableDeferred<InetSocketAddress?>()
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) { found.complete(null) }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                // Android may add " (2)" to a name if it clashes; match on the start.
                if (!info.serviceName.startsWith(wanted)) return
                runCatching {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, code: Int) = Unit
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val host: InetAddress = resolved.host ?: return
                            found.complete(InetSocketAddress(host, resolved.port))
                        }
                    })
                }
            }
        }
        return try {
            nsd.discoverServices(LanCodec.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
            found.await()
        } catch (t: IllegalArgumentException) {
            null
        } finally {
            runCatching { nsd.stopServiceDiscovery(discovery) }
        }
    }
}
