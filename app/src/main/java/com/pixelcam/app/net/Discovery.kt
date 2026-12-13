package com.pixelcam.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper

private const val SERVICE_TYPE = "_pixelcam._tcp."

/** Объявляет камеру в локальной сети (mDNS / DNS-SD). */
class CameraAdvertiser(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registration: NsdManager.RegistrationListener? = null

    fun start(name: String, port: Int) {
        stop()
        val info = NsdServiceInfo()
        info.serviceName = name
        info.serviceType = SERVICE_TYPE
        info.port = port
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            registration = listener
        } catch (e: RuntimeException) {
            // Без объявления камера всё равно доступна по IP-адресу.
        }
    }

    fun stop() {
        val listener = registration ?: return
        registration = null
        try {
            nsd.unregisterService(listener)
        } catch (e: IllegalArgumentException) {
            // регистрация не состоялась
        }
    }
}

data class DiscoveredCamera(val name: String, val host: String, val port: Int)

/** Ищет камеры. Все обратные вызовы приходят в главный поток. */
class CameraBrowser(context: Context, private val onChanged: (List<DiscoveredCamera>) -> Unit) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val cameras = LinkedHashMap<String, DiscoveredCamera>()

    // NsdManager умеет разрешать только один сервис за раз, поэтому нужна очередь.
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var discovery: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        stop()
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager?
        multicastLock = wifi?.createMulticastLock("pixelcam")?.apply {
            setReferenceCounted(false)
            acquire()
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val current = this
                main.post {
                    if (discovery !== current) return@post
                    queue.add(serviceInfo)
                    resolveNext()
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val current = this
                main.post {
                    if (discovery !== current) return@post
                    val name = serviceInfo.serviceName
                    queue.removeAll { it.serviceName == name }
                    if (cameras.remove(name) != null) publish()
                }
            }
        }
        try {
            discovery = listener
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: RuntimeException) {
            discovery = null
        }
    }

    fun stop() {
        val listener = discovery
        discovery = null
        if (listener != null) {
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (e: IllegalArgumentException) {
                // поиск не запускался
            }
        }
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
        queue.clear()
        cameras.clear()
        publish()
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving || discovery == null) return
        val next = queue.removeFirstOrNull() ?: return
        resolving = true
        val owner = discovery
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                main.post {
                    resolving = false
                    resolveNext()
                }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                main.post {
                    resolving = false
                    val host = serviceInfo.host?.hostAddress
                    if (owner === discovery && host != null) {
                        val name = serviceInfo.serviceName
                        cameras[name] = DiscoveredCamera(name, host, serviceInfo.port)
                        publish()
                    }
                    resolveNext()
                }
            }
        }
        try {
            nsd.resolveService(next, listener)
        } catch (e: RuntimeException) {
            resolving = false
        }
    }

    private fun publish() = onChanged(cameras.values.toList())
}
