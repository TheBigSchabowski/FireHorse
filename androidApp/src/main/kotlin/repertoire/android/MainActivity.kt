package repertoire.android

import android.content.Intent
import android.os.Bundle
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import repertoire.core.FilePicker
import repertoire.ui.App
import repertoire.ui.AppViewModel

class MainActivity : ComponentActivity() {
    // Lives as long as the activity. Rotation does not recreate it (configChanges in the manifest),
    // so an open puzzle or engine stays; the progress itself is saved after every answer.
    private val viewModel by lazy { AppViewModel(store(), picker) }

    private var pendingSave: Pair<String, (String?) -> Unit>? = null
    private var pendingOpen: ((String?) -> Unit)? = null
    private var pendingSaveBytes: Pair<ByteArray, (String?) -> Unit>? = null
    private var pendingOpenBytes: ((ByteArray?) -> Unit)? = null

    private val createDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val (text, onDone) = pendingSave ?: return@registerForActivityResult
        pendingSave = null
        if (uri == null) return@registerForActivityResult onDone(null)
        contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) }
        onDone(displayName(uri))
    }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val onDone = pendingOpen ?: return@registerForActivityResult
        pendingOpen = null
        onDone(uri?.let { contentResolver.openInputStream(it)?.use { s -> s.readBytes().decodeToString() } })
    }

    // Game trees (.tree) are binary; PGN files come under many types, so any file may be picked.
    private val createBinary = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val (bytes, onDone) = pendingSaveBytes ?: return@registerForActivityResult
        pendingSaveBytes = null
        if (uri == null) return@registerForActivityResult onDone(null)
        contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
        onDone(displayName(uri))
    }

    private val openBinary = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val onDone = pendingOpenBytes ?: return@registerForActivityResult
        pendingOpenBytes = null
        onDone(uri?.let { contentResolver.openInputStream(it)?.use { s -> s.readBytes() } })
    }

    private val picker = object : FilePicker {
        override fun save(suggestedName: String, text: String, onDone: (String?) -> Unit) {
            pendingSave = text to onDone
            createDocument.launch(suggestedName)
        }

        override fun open(onDone: (String?) -> Unit) {
            pendingOpen = onDone
            // Some file managers label .json as octet-stream or text.
            openDocument.launch(arrayOf("application/json", "application/octet-stream", "text/*"))
        }

        override fun saveBytes(suggestedName: String, bytes: ByteArray, onDone: (String?) -> Unit) {
            pendingSaveBytes = bytes to onDone
            createBinary.launch(suggestedName)
        }

        override fun openBytes(extensions: List<String>, onDone: (ByteArray?) -> Unit) {
            pendingOpenBytes = onDone
            openBinary.launch(arrayOf("*/*"))
        }
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "Datei"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Started by a widget or a shortcut: straight into the puzzle. Not again after a rotation.
        if (savedInstanceState == null) LearnTarget.of(intent)?.start(viewModel)
        enableEdgeToEdge()
        setContent {
            // Back leaves the preferences, the editor (which may sit on top of a puzzle), then the puzzle,
            // instead of closing the app.
            BackHandler(enabled = viewModel.prefs != null || viewModel.session != null || viewModel.editor != null) {
                when {
                    viewModel.prefs != null -> viewModel.prefsBack()
                    viewModel.editor != null -> viewModel.cancelEditor()
                    else -> viewModel.endSession()
                }
            }
            App(viewModel, Modifier.safeDrawingPadding(), touch = true)
        }
    }

    /** A widget tapped while the app is open: the puzzle replaces whatever is on the screen. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        LearnTarget.of(intent)?.start(viewModel)
    }

    override fun onStart() {
        super.onStart()
        viewModel.inForeground = true
    }

    /** What the widgets and shortcuts show may have changed: new variants, fewer due. */
    override fun onStop() {
        super.onStop()
        viewModel.inForeground = false
        LearnWidget.refreshAll(this)
        refreshShortcuts()
    }
}
