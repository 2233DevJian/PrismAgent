package dev.prism.agent.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Linux musl cannot call Android's DNS service. Resolve the subscription endpoints on the
 * active Android network so split VPN DNS and Private DNS also apply inside the guest. */
internal class GuestDns(context: Context, private val etc: File) : AutoCloseable {
    private val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val worker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "prism-android-dns").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private var registered = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = enqueue()
        override fun onLost(network: Network) = enqueue()
    }
    private fun enqueue() {
        if (!closed) runCatching { worker.execute { refreshDnsSafely(::refresh) } }
    }
    fun start() {
        val active = checkNotNull(connectivity.activeNetwork) { "手机当前没有可用网络，请联网后再登录或运行任务。" }
        val settings = connectivity.getLinkProperties(active)
        replaceFile(File(etc, "resolv.conf")) { it.writeText(resolverSettings(settings)) }
        replaceFile(File(etc, "hosts")) { it.writeText(LOCALHOST) }
        val first = worker.submit(::refresh)
        connectivity.registerDefaultNetworkCallback(callback)
        registered = true
        // A failed or captive network can take a long time to resolve. The local app-server and
        // cancellation must stay available while the platform lookup finishes in the background.
        if (settings == null || settings.isPrivateDnsActive || settings.dnsServers.isEmpty()) awaitInitialDnsRefresh(first)
        worker.scheduleWithFixedDelay({ refreshDnsSafely(::refresh) }, 90, 90, TimeUnit.SECONDS)
    }
    private fun resolverSettings(properties: LinkProperties?) = buildString {
        if (properties != null && !properties.isPrivateDnsActive) {
            properties.dnsServers.forEach { append("nameserver ").append(it.hostAddress).append('\n') }
        }
        if (isEmpty()) append("nameserver 127.0.0.1\n")
        append("options timeout:2 attempts:2\n")
    }
    private fun refresh() {
        if (closed) return
        val network = connectivity.activeNetwork
        val properties = network?.let(connectivity::getLinkProperties)
        val resolver = resolverSettings(properties)
        val hosts = buildString {
            append(LOCALHOST)
            if (network != null) for (host in subscriptionHosts) {
                if (closed) return
                runCatching { network.getAllByName(host) }.getOrNull()?.forEach { address ->
                    address.hostAddress?.let { append(it).append(' ').append(host).append('\n') }
                }
            }
        }
        synchronized(this) {
            if (closed || network != connectivity.activeNetwork) return
            replaceFile(File(etc, "resolv.conf")) { it.writeText(resolver) }
            replaceFile(File(etc, "hosts")) { it.writeText(hosts) }
        }
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        if (registered) runCatching { connectivity.unregisterNetworkCallback(callback) }
        worker.shutdownNow()
    }

    companion object {
        const val LOCALHOST = "127.0.0.1 localhost\n::1 localhost ip6-localhost\n"
        private val subscriptionHosts = listOf("chatgpt.com", "auth.openai.com", "api.openai.com", "chat.openai.com")
    }
}

internal fun awaitInitialDnsRefresh(first: Future<*>) {
    try {
        first.get(3, TimeUnit.SECONDS)
    } catch (_: TimeoutException) {
        // The lookup continues on the active Android network.
    } catch (e: ExecutionException) {
        val cause = e.cause
        if (cause is Error) throw cause
        // resolv.conf and hosts already exist. The next callback or periodic refresh retries.
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw e
    }
}

internal fun refreshDnsSafely(refresh: () -> Unit) {
    try {
        refresh()
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    } catch (_: Exception) {
        // A transient platform or file error must not cancel the fixed-delay schedule.
    }
}
