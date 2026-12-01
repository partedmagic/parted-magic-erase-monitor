// Copyright 2026 Patrick J. Verner
// SPDX-License-Identifier: Apache-2.0

package com.partedmagic.erasemonitor

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.Executor

/** A report server that answered on this network. */
data class FoundServer(val name: String, val address: String)

/**
 * Looks for report servers on the network this phone is on.  A report
 * server announces itself as _erase-report._tcp (mDNS) with
 * app=pmagic-report-server in its TXT record and, on HTTPS, tls=1 and its
 * certificate's pin: the same answer erase stations use to find one by
 * themselves.  The address handed back carries the #PIN, so nobody has to
 * type one on a phone.
 */
class Discovery(ctx: Context, private val onFound: (FoundServer) -> Unit) {

    companion object {
        const val SERVICE = "_erase-report._tcp"
    }

    private val nsd = ctx.applicationContext.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val onMain = Executor { main.post(it) }
    private var listener: NsdManager.DiscoveryListener? = null
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var stopped = true

    fun start() {
        if (listener != null) return
        stopped = false
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                main.post { if (listener === this) listener = null }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (!stopped) {
                        pending.addLast(info)
                        next()
                    }
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        listener = l
        try {
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: RuntimeException) {
            listener = null
        }
    }

    fun stop() {
        stopped = true
        pending.clear()
        val l = listener ?: return
        listener = null
        try {
            nsd.stopServiceDiscovery(l)
        } catch (e: RuntimeException) {
        }
    }

    /** One resolve at a time: older Android versions refuse a second. */
    private fun next() {
        if (resolving || stopped) return
        val info = pending.removeFirstOrNull() ?: return
        resolving = true
        if (Build.VERSION.SDK_INT >= 34) resolveNew(info) else resolveOld(info)
    }

    private fun done() {
        main.post {
            resolving = false
            next()
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveOld(info: NsdServiceInfo) {
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) = done()
                override fun onServiceResolved(si: NsdServiceInfo) {
                    report(si, si.host)
                    done()
                }
            })
        } catch (e: RuntimeException) {
            done()
        }
    }

    @RequiresApi(34)
    private fun resolveNew(info: NsdServiceInfo) {
        val cb = object : NsdManager.ServiceInfoCallback {
            var got = false
            var over = false

            fun finish() {
                if (!over) {
                    over = true
                    done()
                }
            }

            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = finish()

            override fun onServiceUpdated(si: NsdServiceInfo) {
                if (got) return
                val addr = si.hostAddresses.firstOrNull { it is Inet4Address }
                    ?: si.hostAddresses.firstOrNull() ?: return
                got = true
                report(si, addr)
                try {
                    nsd.unregisterServiceInfoCallback(this)
                } catch (e: RuntimeException) {
                    finish()
                }
            }

            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() = finish()
        }
        try {
            nsd.registerServiceInfoCallback(info, onMain, cb)
        } catch (e: RuntimeException) {
            cb.finish()
            return
        }
        // A server that announced itself but never answers the address
        // question must not hold up the others.
        main.postDelayed({
            if (!cb.got) {
                try {
                    nsd.unregisterServiceInfoCallback(cb)
                } catch (e: RuntimeException) {
                    cb.finish()
                }
            }
        }, 5000)
    }

    private fun report(si: NsdServiceInfo, addr: InetAddress?) {
        addr ?: return
        val txt = si.attributes
        fun a(k: String): String = txt[k]?.let { String(it, Charsets.UTF_8) } ?: ""
        if (a("app") != "pmagic-report-server") return
        val ip = addr.hostAddress ?: return
        val host = if (addr is Inet6Address) "[${ip.substringBefore('%')}]" else ip
        val tls = a("tls") == "1"
        val pin = a("pin")
        val port = si.port
        val address = (if (tls) "https://" else "http://") + host +
            (if (port > 0 && port != 8341) ":$port" else "") +
            (if (tls && pin.isNotEmpty()) "#$pin" else "")
        val found = FoundServer(si.serviceName ?: host, address)
        main.post { if (!stopped) onFound(found) }
    }
}
