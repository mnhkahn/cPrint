package com.cprint.app.presentation.preview

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.presentation.theme.CPrintTheme
import com.google.gson.Gson
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Activity for print preview
 */
@AndroidEntryPoint
class PrintPreviewActivity : ComponentActivity() {

    private val viewModel: PrintPreviewViewModel by viewModels()

    private val reselectDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (error: SecurityException) {
                Timber.d(error, "Provider only grants temporary access; document will be imported")
            }
            intent.putExtra(EXTRA_DOCUMENT_URI, uri.toString())
            intent.putExtra("document_source", com.cprint.app.analytics.DocumentSource.FILE_PICKER.name)
            viewModel.loadDocument(uri.toString(), com.cprint.app.analytics.DocumentSource.FILE_PICKER)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val documentUri = intent.getStringExtra(EXTRA_DOCUMENT_URI)
        if (documentUri.isNullOrBlank()) {
            Toast.makeText(this, "没有可预览的文件，请重新选择文档", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        handlePreviewIntent(intent)

        // Observe for print completion
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    when (state) {
                        is PrintPreviewUiState.Success -> {
                            // Check if we just finished printing (you might want to add a specific state for this)
                        }
                        is PrintPreviewUiState.Error -> {
                            Timber.e("Print preview error: ${state.message}")
                        }
                        else -> {}
                    }
                }
            }
        }

        setContent {
            val uiState by viewModel.uiState.collectAsState()

            CPrintTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    PrintPreviewScreen(
                        viewModel = viewModel,
                        onBackClick = { finish() },
                        onSelectDocument = { reselectDocument.launch(com.cprint.app.docrender.WordFormatSupport.PICKER_MIME_TYPES) },
                        onPrintClick = {
                            val state = uiState
                            if (state is PrintPreviewUiState.Success) {
                                viewModel.print(
                                    documentName = state.documentName,
                                    documentUri = state.documentUri,
                                    documentType = state.documentType,
                                    pageCount = state.pageCount
                                )
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePreviewIntent(intent)
    }

    private fun handlePreviewIntent(intent: Intent) {
        val uriString = intent.getStringExtra(EXTRA_DOCUMENT_URI)?.takeIf { it.isNotBlank() } ?: return
        try {
            val uri = Uri.parse(uriString)
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            Timber.d("Got persistable permission in PrintPreviewActivity for: $uriString")
        } catch (e: Exception) {
            Timber.w("Could not take persistable permission in PrintPreviewActivity: ${e.message}")
        }
        intent.getStringExtra(EXTRA_INITIAL_SETTINGS)?.let { json ->
            runCatching { Gson().fromJson(json, PrintSettings::class.java) }
                .getOrNull()
                ?.let(viewModel::updatePrintSettings)
        }
        val source = com.cprint.app.analytics.DocumentSource.values().firstOrNull {
            it.name == intent.getStringExtra("document_source")
        } ?: com.cprint.app.analytics.DocumentSource.UNKNOWN
        viewModel.loadDocument(uriString, source)
    }

    companion object {
        const val EXTRA_DOCUMENT_URI = "document_uri"
        const val EXTRA_INITIAL_SETTINGS = "initial_settings"

        // Both activities run under the same UID. Re-granting an expired
        // external URI makes startActivity throw before preview can show an error.
        fun createIntent(context: Context, documentUri: String): Intent =
            Intent(context, PrintPreviewActivity::class.java)
                .putExtra(EXTRA_DOCUMENT_URI, documentUri)
    }
}
