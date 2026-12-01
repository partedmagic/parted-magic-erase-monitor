// Copyright 2026 Patrick J. Verner
// SPDX-License-Identifier: Apache-2.0

package com.partedmagic.erasemonitor

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * The report server as Settings name it.
 *
 * base   scheme://host:port, or "" when none is set
 * pin    lowercase hex written after the address's '#', or ""
 * token  the station token, sent as X-PM-Token, or ""
 */
data class Server(val base: String, val pin: String, val token: String)

/**
 * Takes apart the address the operator typed (or picked from the servers
 * found on the network) the way erase, clone, VisParted and rescue take
 * pmreport=: a pin after '#' means HTTPS even when the address says
 * http:// or has no scheme; otherwise http:// unless it says https://; any
 * path is dropped; port 8341 unless one is given; [IPv6] literals kept.
 */
object Address {
    fun parse(raw: String): Pair<String, String> {
        var t = raw.trim()
        // As the server window prints it for stations: pmreport=ADDRESS
        if (t.startsWith("pmreport=", ignoreCase = true)) t = t.substring(9).trim()
        if (t.isEmpty()) return "" to ""
        var pin = ""
        val hash = t.indexOf('#')
        if (hash >= 0) {
            pin = t.substring(hash + 1).replace(Regex("[\\s:]"), "").lowercase()
            if (pin.startsWith("sha256=")) pin = pin.substring(7)
            t = t.substring(0, hash).trim()
            t = when {
                t.startsWith("http://", ignoreCase = true) -> "https://" + t.substring(7)
                t.isNotEmpty() && !t.contains("://") -> "https://$t"
                else -> t
            }
        }
        if (!t.startsWith("http://", true) && !t.startsWith("https://", true)) {
            t = "http://$t"
        }
        val scheme = t.substringBefore("//").lowercase() + "//"
        var rest = t.substringAfter("//").substringBefore("/").substringBefore("?")
        if (rest.isEmpty()) return "" to ""
        rest = if (rest.startsWith("[")) {
            if (rest.contains("]:")) rest else "$rest:8341"
        } else {
            if (rest.contains(":")) rest else "$rest:8341"
        }
        return (scheme + rest) to pin
    }
}

/** Minimal HTTP client for the report server's read-only JSON API. */
object Api {

    /** What went wrong, in words for the screen. */
    class ApiException(message: String) : Exception(message)

    private fun sha256Hex(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b)
            .joinToString("") { "%02x".format(it) }

    private val pinShape = Regex("[0-9a-f]{32,64}")

    /** The server sent a certificate other than the pinned one. */
    private class PinMismatch(val got: String) : CertificateException("pin mismatch")

    /**
     * Accepts one certificate: the one whose SHA-256 starts with the pin,
     * as the erase stations check it.  The pin comes from the server's own
     * window or its announcement on the network, so the certificate the
     * server made for itself is trusted and no other is.
     */
    private class PinTrust(private val pin: String) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("this app does not take client certificates")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull()
                ?: throw CertificateException("the server sent no certificate")
            val got = sha256Hex(leaf.encoded)
            if (!got.startsWith(pin)) throw PinMismatch(got)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    /**
     * With a pin, the certificate is what is checked, not the host name in
     * it (the address may be an IP or another name for the same computer):
     * the connection is accepted when its certificate is the pinned one.
     */
    private class PinHost(private val pin: String) : HostnameVerifier {
        override fun verify(hostname: String?, session: SSLSession?): Boolean {
            val leaf = try {
                session?.peerCertificates?.firstOrNull()
            } catch (e: SSLException) {
                null
            } ?: return false
            return sha256Hex(leaf.encoded).startsWith(pin)
        }
    }

    private val pinnedFactories = HashMap<String, SSLSocketFactory>()

    private fun pinnedFactory(pin: String): SSLSocketFactory = synchronized(pinnedFactories) {
        pinnedFactories.getOrPut(pin) {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(PinTrust(pin)), null)
            ctx.socketFactory
        }
    }

    private fun open(srv: Server, path: String): HttpURLConnection {
        if (srv.pin.isNotEmpty() && !pinShape.matches(srv.pin)) {
            throw ApiException(
                "The PIN after # in the server address must be 32 to 64 hex " +
                    "digits, as the server window shows it."
            )
        }
        val conn = URL(srv.base + path).openConnection() as HttpURLConnection
        if (conn is HttpsURLConnection && srv.pin.isNotEmpty()) {
            conn.sslSocketFactory = pinnedFactory(srv.pin)
            conn.hostnameVerifier = PinHost(srv.pin)
        }
        conn.connectTimeout = 4000
        conn.readTimeout = 6000
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = false
        if (srv.token.isNotEmpty()) conn.setRequestProperty("X-PM-Token", srv.token)
        return conn
    }

    /** The reason a connection failed, in words for the screen. */
    private fun explain(srv: Server, e: Throwable): ApiException {
        var c: Throwable? = e
        while (c != null) {
            if (c is ApiException) return c
            if (c is PinMismatch) {
                return ApiException(
                    "The report server's certificate is not the one the PIN in " +
                        "Settings names (it has ${c.got.take(32)}). Copy the " +
                        "address with its PIN from the server window again."
                )
            }
            c = c.cause
        }
        val https = srv.base.startsWith("https://")
        return when {
            e is MalformedURLException -> ApiException(
                "The address in Settings is not one this phone can use. " +
                    "Type it as the server window shows it."
            )
            e is SSLException && https && srv.pin.isEmpty() -> ApiException(
                "The report server uses HTTPS with a certificate of its own. " +
                    "Use the address with the #PIN the server window shows, " +
                    "or pick the server under Find."
            )
            e is UnknownHostException -> ApiException(
                "This phone cannot find ${srv.base}. Check the address in Settings."
            )
            e is ConnectException || e is NoRouteToHostException ||
                e is SocketTimeoutException -> ApiException(
                "Cannot reach the report server at ${srv.base}. " +
                    "Is this phone on the shop network?"
            )
            !https -> ApiException(
                "The report server at ${srv.base} did not answer. If it uses " +
                    "HTTPS, use the address with the #PIN the server window shows."
            )
            else -> ApiException("The secure connection to ${srv.base} failed.")
        }
    }

    private suspend fun <T> fetch(
        srv: Server,
        path: String,
        notFound: String,
        read: (InputStream) -> T,
    ): T = withContext(Dispatchers.IO) {
        if (srv.base.isEmpty()) throw ApiException("No report server is set. Open Settings.")
        try {
            val conn = open(srv, path)
            try {
                when (val code = conn.responseCode) {
                    200 -> conn.inputStream.use(read)
                    401 -> throw ApiException(
                        if (srv.token.isEmpty())
                            "The report server asks for a sign-in. Enter its " +
                                "station token in Settings."
                        else
                            "The report server did not take the station token " +
                                "in Settings."
                    )
                    404 -> throw ApiException(notFound)
                    else -> throw ApiException("The report server answered HTTP $code.")
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw explain(srv, e)
        }
    }

    private suspend fun text(srv: Server, path: String, notFound: String): String =
        fetch(srv, path, notFound) { it.bufferedReader().readText() }

    private fun <T> parsed(srv: Server, body: () -> T): T = try {
        body()
    } catch (e: JSONException) {
        throw ApiException(
            "${srv.base} answered, but not as a report server. Check the " +
                "address and port in Settings."
        )
    }

    suspend fun sessions(srv: Server): List<Session> {
        val body = text(
            srv, "/api/sessions",
            "${srv.base} answered, but not as a report server. Check the " +
                "address and port in Settings."
        )
        return parsed(srv) { Parse.sessions(body) }
    }

    suspend fun session(srv: Server, id: String): Session {
        val body = text(
            srv, "/api/session/$id",
            "The report server no longer has session $id."
        )
        return parsed(srv) { Parse.session(JSONObject(body)) }
    }

    /**
     * Fetches one of a session's files (a certificate, a log) into the
     * app's cache, with the token and the pin, so it opens on a server
     * with sign-in or HTTPS as well.
     */
    suspend fun download(ctx: Context, srv: Server, sessionId: String, name: String): File {
        val dir = File(ctx.cacheDir, "files/$sessionId")
        val safe = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "file" }
        val out = File(dir, safe)
        val path = "/files/$sessionId/" +
            URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        fetch(srv, path, "The report server does not have $name.") { input ->
            dir.mkdirs()
            val tmp = File(dir, "$safe.part")
            tmp.outputStream().use { input.copyTo(it) }
            if (!tmp.renameTo(out)) {
                tmp.delete()
                throw IOException("could not keep $safe")
            }
        }
        return out
    }
}

/** Settings, persisted in SharedPreferences. */
object Prefs {
    private const val FILE = "pm_report_monitor"

    private fun sp(ctx: Context) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun serverRaw(ctx: Context): String = sp(ctx).getString("server", "") ?: ""
    fun setServer(ctx: Context, v: String) =
        sp(ctx).edit().putString("server", v.trim()).apply()

    fun token(ctx: Context): String = sp(ctx).getString("token", "") ?: ""
    fun setToken(ctx: Context, v: String) =
        sp(ctx).edit().putString("token", v.trim()).apply()

    /** The server to ask, from the address and token in Settings. */
    fun server(ctx: Context): Server {
        val (base, pin) = Address.parse(serverRaw(ctx))
        return Server(base, pin, token(ctx))
    }

    fun monitoring(ctx: Context): Boolean = sp(ctx).getBoolean("monitoring", false)
    fun setMonitoring(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("monitoring", v).apply()

    fun alertFailures(ctx: Context): Boolean = sp(ctx).getBoolean("alert_fail", true)
    fun setAlertFailures(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("alert_fail", v).apply()

    fun alertStalled(ctx: Context): Boolean = sp(ctx).getBoolean("alert_stall", true)
    fun setAlertStalled(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("alert_stall", v).apply()

    fun alertComplete(ctx: Context): Boolean = sp(ctx).getBoolean("alert_done", true)
    fun setAlertComplete(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("alert_done", v).apply()

    /** Last notified state, so restarts do not re-fire old alerts. */
    fun lastState(ctx: Context): String = sp(ctx).getString("last_state", "{}") ?: "{}"
    fun setLastState(ctx: Context, v: String) =
        sp(ctx).edit().putString("last_state", v).apply()

    /** False until monitoring has taken its first look at the server. */
    fun hasLastState(ctx: Context): Boolean = sp(ctx).contains("last_state")

    /** Monitoring turned on in Settings: its next look is a first look. */
    fun clearLastState(ctx: Context) =
        sp(ctx).edit().remove("last_state").apply()
}
