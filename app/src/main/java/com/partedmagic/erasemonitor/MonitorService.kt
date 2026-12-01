// Copyright 2026 Patrick J. Verner
// SPDX-License-Identifier: Apache-2.0

package com.partedmagic.erasemonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

object Notifier {
    const val CH_MONITOR = "monitoring"
    const val CH_ALERTS = "alerts"

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CH_MONITOR, "Background monitoring",
                NotificationManager.IMPORTANCE_MIN
            ).apply { description = "Quiet notice shown while monitoring runs" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CH_ALERTS, "Erase alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "Drive failures, stalled sessions, completions" }
        )
    }

    private fun tapIntent(ctx: Context, sessionId: String?): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (sessionId != null) putExtra("session_id", sessionId)
        }
        return PendingIntent.getActivity(
            ctx, sessionId?.hashCode() ?: 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun foreground(ctx: Context, text: String): Notification =
        NotificationCompat.Builder(ctx, CH_MONITOR)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(tapIntent(ctx, null))
            .build()

    fun alert(ctx: Context, id: Int, title: String, text: String, sessionId: String?) {
        val n = NotificationCompat.Builder(ctx, CH_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(tapIntent(ctx, sessionId))
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(id, n)
    }
}

/**
 * Foreground service: polls /api/sessions every POLL_SECONDS, diffs against
 * the last notified state, and raises alerts for new drive failures, newly
 * stalled sessions, and sessions that end, worded as the report server's
 * own alerts.  State persists in Prefs so a service restart does not
 * replay old alerts.
 */
class MonitorService : Service() {

    companion object {
        const val POLL_SECONDS = 30L
        private const val FG_ID = 1
        private const val STOPPED_ID = 2

        fun start(ctx: Context) {
            val i = Intent(ctx, MonitorService::class.java)
            ctx.startForegroundService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MonitorService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var nextNoteId = 100
    private var polling = false
    private var fgText = "Connecting…"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(FG_ID, Notifier.foreground(this, fgText))
        } catch (e: IllegalStateException) {
            // Android 12 and later refuse a foreground service started from
            // the background (a restart after the system ended the app).
            // Monitoring starts again the next time the app is opened.
            stopSelf()
            return START_NOT_STICKY
        }
        // Running again: the notice that it had stopped no longer holds.
        getSystemService(NotificationManager::class.java).cancel(STOPPED_ID)
        if (!polling) {
            polling = true
            scope.launch { pollLoop() }
        }
        return START_STICKY
    }

    /**
     * Android 15 and later let a data sync service run about six hours in
     * a day, counted again from each time the app is opened, and end the
     * app if the service does not stop when told.  Stop, say so, and let
     * the next opening of the app start monitoring again.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Notifier.alert(
            this, STOPPED_ID, "Background monitoring stopped",
            "Android limits how long it can run in the background. Open the " +
                "app to start it again.",
            null
        )
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            val srv = Prefs.server(this)
            if (srv.base.isEmpty()) {
                updateForeground("No report server is set")
            } else {
                try {
                    val sessions = Api.sessions(srv)
                    diffAndNotify(sessions)
                    val live = sessions.count { it.live }
                    val stalled = sessions.count { it.status == "stalled" }
                    updateForeground(
                        buildString {
                            append("$live erasing")
                            if (stalled > 0) append(" · $stalled STALLED")
                            append(" · ${sessions.size} total")
                        }
                    )
                } catch (e: CancellationException) {
                    throw e                 // the service is stopping
                } catch (e: Exception) {
                    updateForeground("Cannot read the report server. Open the app to see why.")
                }
            }
            delay(POLL_SECONDS * 1000)
        }
    }

    private fun updateForeground(text: String) {
        fgText = text
        getSystemService(NotificationManager::class.java)
            .notify(FG_ID, Notifier.foreground(this, text))
    }

    private fun alert(title: String, text: String, sessionId: String) =
        Notifier.alert(this, nextNoteId++, title, text, sessionId)

    /**
     * Persisted shape: { "<sid>": {"status": "...", "failed": ["/dev/sdb"],
     * "final": true } }
     *
     * The first poll after monitoring is turned on in Settings only takes
     * note of what the server already holds: a server keeps its whole
     * history, and every old session would otherwise alert at once.  After
     * that, alerts come from changes only, also across a restart of the
     * service, so what ended while Android had stopped it still alerts.
     */
    private fun diffAndNotify(sessions: List<Session>) {
        val prev = JSONObject(Prefs.lastState(this))
        val baseline = !Prefs.hasLastState(this)
        val next = JSONObject()
        val wantFail = Prefs.alertFailures(this)
        val wantStall = Prefs.alertStalled(this)
        val wantDone = Prefs.alertComplete(this)

        for (s in sessions) {
            val old = prev.optJSONObject(s.id) ?: JSONObject()
            val oldFailed = mutableSetOf<String>()
            old.optJSONArray("failed")?.let { a ->
                for (i in 0 until a.length()) oldFailed.add(a.optString(i))
            }
            val oldStatus = old.optString("status", "")
            val oldFinal = old.optBoolean("final", false)
            val bad = s.failedDevs
            val liveFailed = s.done.filterValues { !it }.keys

            if (!baseline && !oldFinal) {
                // A drive the erase reported as failed, while it runs.
                if (wantFail) {
                    for (dev in (liveFailed - oldFailed).sorted()) {
                        alert(
                            "Drive FAILED - ${s.machineLabel}",
                            "$dev failed to erase (session ${s.id}).",
                            s.id
                        )
                    }
                }

                if (wantStall && s.status == "stalled" && oldStatus != "stalled") {
                    alert(
                        "Session STALLED - ${s.machineLabel}",
                        "No word from the erasing computer (session ${s.id}). " +
                            "${s.nDone}/${s.nTotal} drive(s) had completed; what " +
                            "it sent so far is safe on the server.",
                        s.id
                    )
                }

                // The session ended.  A passed drive of an Erase Station run
                // does not alert: its bay said so, and a busy station would
                // send hundreds a day.  Failures always do.
                if (s.isFinal && oldStatus != s.status) {
                    val quietStation = s.station && bad.isEmpty()
                    if (wantDone && !quietStation) {
                        val (title, text) = ending(s, bad)
                        alert(title, text, s.id)
                    } else if (wantFail) {
                        // Results other than a pass (Erase Incomplete, Erase
                        // Abandoned) that no alert has named yet.
                        for (dev in (bad - liveFailed - oldFailed).sorted()) {
                            alert(
                                "Drive FAILED - ${s.machineLabel}",
                                "$dev did not pass: ${s.results[dev] ?: "failed"} " +
                                    "(session ${s.id}).",
                                s.id
                            )
                        }
                    }
                }
            }

            next.put(s.id, JSONObject().apply {
                put("status", s.status)
                put("failed", JSONArray(bad.sorted()))
                put("final", s.isFinal || oldFinal)
            })
        }
        Prefs.setLastState(this, next.toString())
    }

    /** The alert for a session that ended, as the report server words it. */
    private fun ending(s: Session, bad: Set<String>): Pair<String, String> {
        val m = s.machineLabel
        return when {
            s.status == "refused" -> "Erase REFUSED - $m" to
                "No drive was erased: the unattended run refused its policy " +
                "(session ${s.id}). The reasons are on the session page."
            s.status == "aborted" -> "Erase ABORTED - $m" to
                "No drive was erased: the run was aborted at the console " +
                "(session ${s.id})."
            s.status == "destruction" -> "Destruction certificate - $m" to
                "A physical destruction certificate was received " +
                "(session ${s.id})."
            bad.isNotEmpty() -> "Finished with FAILURES - $m" to
                "${bad.size} of ${s.nTotal} drive(s) did not pass: " +
                bad.sorted().joinToString(", ") + " (session ${s.id})."
            else -> "Erase complete - $m" to
                "All ${s.nTotal} drive(s) passed (session ${s.id})."
        }
    }
}
