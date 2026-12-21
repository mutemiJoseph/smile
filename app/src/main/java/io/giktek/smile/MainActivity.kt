package io.giktek.smile

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Hardware-key events for the camera screen. The Activity receives keys; the
 * screen decides what they mean (shutter, zoom, or pass through to volume).
 */
object CameraKeys {
    /** +1 volume up, -1 volume down. */
    val events = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 4)
    /** Set by the camera screen from the user's Volume Buttons setting. */
    @Volatile var intercept = true
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { Root() } }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val code = event.keyCode
        if (CameraKeys.intercept &&
            (code == android.view.KeyEvent.KEYCODE_VOLUME_UP || code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN ||
             code == android.view.KeyEvent.KEYCODE_CAMERA)) {
            // Fire once per press, on key-up, so holding the key does not machine-gun.
            if (event.action == android.view.KeyEvent.ACTION_UP) {
                CameraKeys.events.tryEmit(if (code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) -1 else 1)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
private fun Root() {
    val context = LocalContext.current
    // Below API 29 we also need storage permission, or photos cannot reach the
    // gallery at all. On 29+ scoped storage needs nothing, and asking would be noise.
    val required = remember {
        buildList {
            add(Manifest.permission.CAMERA)
            if (PhotoStore.needsLegacyPermission) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }.toTypedArray()
    }
    fun hasAll() = required.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    var granted by remember { mutableStateOf(hasAll()) }
    var showProbe by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted = hasAll() }
    LaunchedEffect(Unit) { if (!granted) ask.launch(required) }

    Surface(color = Color(0xFF0B0B0E)) {
        Box(Modifier.fillMaxSize()) {
            when {
                !granted -> Column(
                    Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text("smile", fontSize = 30.sp, color = Color(0xFFF2EFEA))
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (PhotoStore.needsLegacyPermission)
                            "Camera and storage access are required."
                        else "Camera access is required.",
                        fontSize = 13.sp, color = Color(0xFF9A93A6),
                    )
                    Spacer(Modifier.height(16.dp))
                    Pill("Grant access") { ask.launch(required) }
                }

                showProbe -> DiagnosticsScreen(Modifier.fillMaxSize())
                else -> CameraScreen(Modifier.fillMaxSize()) { showProbe = true }
            }

            if (showProbe) {
                Pill("Back", Modifier.align(Alignment.BottomEnd)
                    .safeDrawingPadding().padding(16.dp)) { showProbe = false }
            }
        }
    }
}

@Composable
private fun Pill(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(22.dp))
            .background(Color(0xCC1C1C24))
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp)
    ) { Text(label, fontSize = 12.sp, color = Color(0xFFF2EFEA)) }
}

@Composable
private fun DiagnosticsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var report by remember { mutableStateOf("running…") }
    var busy by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        busy = true
        report = withContext(Dispatchers.Default) {
            val sb = StringBuilder()
            sb.append(runCatching { CameraProbe.report(context) }
                .getOrElse { "probe threw:\n${it.stackTraceToString()}" })
            sb.appendLine().appendLine()
            val id = CameraCapabilities.backCameraId(context)
            if (id == null) sb.appendLine("no camera found")
            else sb.append(runCatching { HalVerifier(context, CameraCapabilities.probe(context, id)).run() }
                .getOrElse { "verification threw:\n${it.stackTraceToString()}" })
            val text = sb.toString()
            text.lineSequence().forEach { Log.i("smile-probe", it) }
            runCatching { File(context.getExternalFilesDir(null), "camera-probe.txt").writeText(text) }
            text
        }
        busy = false
    }

    Column(modifier.safeDrawingPadding().padding(horizontal = 12.dp).verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("diagnostics", fontSize = 20.sp, color = Color(0xFFF2EFEA),
                modifier = Modifier.weight(1f).padding(vertical = 12.dp))
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        Text(report, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Color(0xFFD8D2E0),
            modifier = Modifier.background(Color(0xFF15151C)).padding(10.dp))
        Spacer(Modifier.height(90.dp))
    }
}
