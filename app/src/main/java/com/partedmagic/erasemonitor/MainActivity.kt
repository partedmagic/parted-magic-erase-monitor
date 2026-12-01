// Copyright 2026 Patrick J. Verner
// SPDX-License-Identifier: Apache-2.0

package com.partedmagic.erasemonitor

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.partedmagic.erasemonitor.ui.PMTheme
import com.partedmagic.erasemonitor.ui.SessionDetail
import com.partedmagic.erasemonitor.ui.SessionList
import com.partedmagic.erasemonitor.ui.Settings
import com.partedmagic.erasemonitor.ui.TxtDim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** The session an alert's tap asked for, until the screen opens it. */
    private var deepLink by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notifier.ensureChannels(this)
        if (Build.VERSION.SDK_INT >= 33) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Files fetched for viewing last time are not kept.
        File(cacheDir, "files").deleteRecursively()
        // An alert's tap opens its session once, not again on a turn of the
        // phone, which recreates the screen from the same intent.
        if (savedInstanceState == null) deepLink = intent.getStringExtra("session_id")
        setContent { PMTheme { App() } }
    }

    override fun onResume() {
        super.onResume()
        // Background monitoring that Android stopped (its time limit, or the
        // app ended while in the background) starts again with the app.
        if (Prefs.monitoring(this)) MonitorService.start(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // An alert tapped while the app was already open.
        intent.getStringExtra("session_id")?.let { deepLink = it }
    }

    @Composable
    private fun App() {
        // Kept across a turn of the phone or a change of text size.
        var screen by rememberSaveable { mutableStateOf(if (Prefs.serverRaw(this).isBlank()) "settings" else "list") }
        var openSession by rememberSaveable { mutableStateOf<String?>(null) }

        var sessions by remember { mutableStateOf<List<Session>?>(null) }
        var listError by remember { mutableStateOf<String?>(null) }
        var detail by remember { mutableStateOf<Session?>(null) }
        var detailError by remember { mutableStateOf<String?>(null) }
        var refreshTick by remember { mutableIntStateOf(0) }

        // settings state
        var server by remember { mutableStateOf(Prefs.serverRaw(this)) }
        var token by remember { mutableStateOf(Prefs.token(this)) }
        var monitoring by remember { mutableStateOf(Prefs.monitoring(this)) }
        var aFail by remember { mutableStateOf(Prefs.alertFailures(this)) }
        var aStall by remember { mutableStateOf(Prefs.alertStalled(this)) }
        var aDone by remember { mutableStateOf(Prefs.alertComplete(this)) }

        // servers found on the network
        var found by remember { mutableStateOf(listOf<FoundServer>()) }
        var searching by remember { mutableStateOf(false) }
        var searched by remember { mutableStateOf(false) }
        var findRun by remember { mutableIntStateOf(0) }

        LaunchedEffect(deepLink) {
            val sid = deepLink ?: return@LaunchedEffect
            deepLink = null
            if (Prefs.serverRaw(this@MainActivity).isNotBlank()) {
                openSession = sid
                detail = null
                detailError = null
                screen = "detail"
            }
        }

        // Poll the list while it is on screen.
        LaunchedEffect(screen, refreshTick) {
            if (screen != "list") return@LaunchedEffect
            while (true) {
                try {
                    sessions = Api.sessions(Prefs.server(this@MainActivity))
                    listError = null
                } catch (e: CancellationException) {
                    throw e                 // the screen changed: no message
                } catch (e: Exception) {
                    listError = e.message ?: "Cannot read the report server."
                }
                delay(5000)
            }
        }

        // Poll the open session while its detail is on screen.
        LaunchedEffect(screen, openSession, refreshTick) {
            val sid = openSession
            if (screen != "detail" || sid == null) return@LaunchedEffect
            while (true) {
                try {
                    detail = Api.session(Prefs.server(this@MainActivity), sid)
                    detailError = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    detailError = e.message ?: "Cannot load session $sid."
                }
                delay(5000)
            }
        }

        // Look for report servers while Settings are open: at once when no
        // server is set yet, and whenever Find is tapped.
        LaunchedEffect(screen, findRun) {
            if (screen != "settings") return@LaunchedEffect
            if (findRun == 0 && server.isNotBlank()) return@LaunchedEffect
            found = emptyList()
            searching = true
            val d = Discovery(this@MainActivity) { f ->
                if (found.none { it.address == f.address }) {
                    found = found + f
                    // Found by itself: the first server to answer is used
                    // when none is set; another can be picked from the list.
                    if (server.isBlank()) {
                        server = f.address
                        Prefs.setServer(this@MainActivity, f.address)
                    }
                }
            }
            d.start()
            try {
                delay(8000)
            } finally {
                d.stop()
                searching = false
                searched = true
            }
        }

        BackHandler(enabled = screen != "list") {
            if (screen == "detail") {
                openSession = null; detail = null; detailError = null
            }
            screen = "list"
        }

        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            TopBar(
                screen = screen,
                onBack = {
                    if (screen == "detail") {
                        openSession = null; detail = null; detailError = null
                    }
                    screen = "list"
                },
                onSettings = { screen = "settings" },
                onRefresh = { refreshTick++ },
            )
            when (screen) {
                "list" -> SessionList(sessions, listError) { s ->
                    openSession = s.id
                    detail = s          // instant paint; poller refreshes it
                    screen = "detail"
                }
                "detail" -> SessionDetail(detail, detailError) { name ->
                    val sid = openSession ?: return@SessionDetail
                    openFile(sid, name)
                }
                "settings" -> Settings(
                    server = server,
                    onServer = { server = it; Prefs.setServer(this@MainActivity, it) },
                    token = token,
                    onToken = { token = it; Prefs.setToken(this@MainActivity, it) },
                    found = found,
                    searching = searching,
                    searched = searched,
                    onFind = { findRun++ },
                    monitoring = monitoring,
                    onMonitoring = {
                        monitoring = it
                        Prefs.setMonitoring(this@MainActivity, it)
                        if (it) {
                            // Alerts start from what the server holds now.
                            Prefs.clearLastState(this@MainActivity)
                            MonitorService.start(this@MainActivity)
                        } else {
                            MonitorService.stop(this@MainActivity)
                        }
                    },
                    alertFail = aFail,
                    onAlertFail = { aFail = it; Prefs.setAlertFailures(this@MainActivity, it) },
                    alertStall = aStall,
                    onAlertStall = { aStall = it; Prefs.setAlertStalled(this@MainActivity, it) },
                    alertDone = aDone,
                    onAlertDone = { aDone = it; Prefs.setAlertComplete(this@MainActivity, it) },
                )
            }
        }
    }

    /**
     * Fetches a session's file with the token and pin in Settings, then
     * hands it to an app on the phone that shows that kind of file.
     */
    private fun openFile(sid: String, name: String) {
        Toast.makeText(this, "Opening $name…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val file = try {
                Api.download(this@MainActivity, Prefs.server(this@MainActivity), sid, name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    e.message ?: "Cannot fetch $name.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            val ext = file.extension.lowercase()
            val type = when (ext) {
                "pdf" -> "application/pdf"
                "csv" -> "text/csv"
                "txt", "log", "json" -> "text/plain"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
            }
            val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
            val view = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(view)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(
                    this@MainActivity,
                    "No app on this phone opens .$ext files.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    @Composable
    private fun TopBar(
        screen: String,
        onBack: () -> Unit,
        onSettings: () -> Unit,
        onRefresh: () -> Unit,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            if (screen != "list") {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back", tint = TxtDim,
                    )
                }
            }
            Column(Modifier.weight(1f).padding(start = if (screen == "list") 12.dp else 0.dp)) {
                Text(
                    when (screen) {
                        "settings" -> "Settings"
                        "detail" -> "Session"
                        else -> getString(R.string.app_name)
                    },
                    fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                )
                if (screen == "list") {
                    Text("Live erase sessions", color = TxtDim, fontSize = 12.sp)
                }
            }
            if (screen == "list") {
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Refresh", tint = TxtDim)
                }
                IconButton(onClick = onSettings) {
                    Icon(Icons.Filled.Settings, contentDescription = "Settings", tint = TxtDim)
                }
            }
        }
    }
}
