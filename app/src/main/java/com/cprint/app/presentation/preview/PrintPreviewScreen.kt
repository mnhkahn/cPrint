@file:OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)

package com.cprint.app.presentation.preview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Print
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cprint.app.R
import com.cprint.app.domain.model.ColorMode
import com.cprint.app.domain.model.Orientation
import com.cprint.app.domain.model.PageRange
import com.cprint.app.domain.model.PaperSize
import com.cprint.app.domain.model.PrintSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Clean full-screen document reader with on-demand print options sheet.
 * Opens Word-series (converted to PDF), PDF, and image files for distraction-free viewing,
 * and opens print settings only when the user taps "Print".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrintPreviewScreen(
    viewModel: PrintPreviewViewModel,
    onBackClick: () -> Unit,
    onPrintClick: () -> Unit,
    onSelectDocument: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val pages by viewModel.previewPages.collectAsState()
    val printSettings by viewModel.printSettings.collectAsState()
    val isPrinting by viewModel.isPrinting.collectAsState()
    val printProgress by viewModel.printProgress.collectAsState()
    val printStatusMessage by viewModel.printStatusMessage.collectAsState()

    val successState = uiState as? PrintPreviewUiState.Success
    val documentUri = successState?.documentUri
    val pageIndexes = pages.indexes
    val listState = key(documentUri, pageIndexes) {
        rememberLazyListState(
            initialFirstVisibleItemIndex = pages.currentPage?.let(pageIndexes::indexOf)?.coerceAtLeast(0) ?: 0
        )
    }
    var visiblePosition by remember(documentUri, pageIndexes) {
        mutableStateOf(pages.currentPage?.let(pageIndexes::indexOf)?.coerceAtLeast(0) ?: 0)
    }
    val currentPage = pageIndexes.getOrNull(visiblePosition)
    val scope = rememberCoroutineScope()

    var showPrintSheet by remember { mutableStateOf(false) }
    var zoomScale by remember(documentUri) { mutableFloatStateOf(1f) }
    var panOffset by remember(documentUri) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(listState, pageIndexes) {
        snapshotFlow { listState.firstVisibleItemIndex }.collect { index ->
            visiblePosition = index.coerceIn(0, (pageIndexes.size - 1).coerceAtLeast(0))
            if (viewModel.previewPages.value.indexes == pageIndexes) {
                pageIndexes.getOrNull(visiblePosition)?.let(viewModel::goToPage)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = successState?.documentName ?: stringResource(R.string.document_viewer),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back)
                        )
                    }
                },
                actions = {
                    if (zoomScale > 1.05f) {
                        TextButton(onClick = {
                            zoomScale = 1f
                            panOffset = Offset.Zero
                        }) {
                            Text(
                                text = "${(zoomScale * 100).toInt()}%",
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = MaterialTheme.colorScheme.onPrimary,
                    navigationIconContentColor = MaterialTheme.colorScheme.onPrimary
                )
            )
        },
        bottomBar = {
            ViewerBottomBar(
                position = visiblePosition,
                previewPageCount = pageIndexes.size,
                selectedDocumentPage = currentPage?.takeIf { printSettings.pageRange != null },
                onPreviousPage = {
                    val target = (visiblePosition - 1).coerceAtLeast(0)
                    scope.launch { listState.animateScrollToItem(target) }
                },
                onNextPage = {
                    val target = (visiblePosition + 1).coerceAtMost((pageIndexes.size - 1).coerceAtLeast(0))
                    scope.launch { listState.animateScrollToItem(target) }
                },
                onOpenPrintOptions = { showPrintSheet = true },
                canPrint = successState != null && pageIndexes.isNotEmpty() && !isPrinting
            )
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            when (val state = uiState) {
                is PrintPreviewUiState.Loading -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator()
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "正在加载文档...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                is PrintPreviewUiState.Error -> {
                    ErrorView(message = state.message, onSelectDocument = onSelectDocument)
                }
                is PrintPreviewUiState.Success -> {
                    if (state.documentType.startsWith("image/")) {
                        ImageDocumentViewer(
                            documentUri = state.documentUri,
                            zoomScale = zoomScale,
                            panOffset = panOffset,
                            onTransformChange = { newScale, newOffset ->
                                zoomScale = newScale
                                panOffset = newOffset
                            }
                        )
                    } else {
                        PdfDocumentReader(
                            documentUri = state.documentUri,
                            pageIndexes = pageIndexes,
                            listState = listState,
                            onPageCountReady = { viewModel.updatePageCount(it) },
                            zoomScale = zoomScale,
                            panOffset = panOffset,
                            onTransformChange = { newScale, newOffset ->
                                zoomScale = newScale
                                panOffset = newOffset
                            }
                        )
                    }
                }
            }

            if (isPrinting) {
                PrintingProgressDialog(
                    progress = printProgress,
                    statusMessage = printStatusMessage,
                    onCancel = { viewModel.cancelPrint() }
                )
            }
        }
    }

    if (showPrintSheet && successState != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showPrintSheet = false },
            sheetState = sheetState
        ) {
            PrintOptionsSheetContent(
                documentName = successState.documentName,
                settings = printSettings,
                currentPage = currentPage,
                totalPages = pages.documentPageCount,
                onPrintPageRangeChange = viewModel::updatePrintPageRange,
                onSettingsChange = viewModel::updatePrintSettings,
                onConfirmPrint = {
                    showPrintSheet = false
                    onPrintClick()
                }
            )
        }
    }
}

@Composable
private fun PdfDocumentReader(
    documentUri: String,
    pageIndexes: List<Int>,
    listState: LazyListState,
    onPageCountReady: (Int) -> Unit,
    zoomScale: Float,
    panOffset: Offset,
    onTransformChange: (Float, Offset) -> Unit
) {
    val context = LocalContext.current
    var retryCount by remember(documentUri) { mutableStateOf(0) }
    var document by remember(documentUri, retryCount) { mutableStateOf<PdfPreviewDocument?>(null) }
    var loadError by remember(documentUri, retryCount) { mutableStateOf<String?>(null) }

    LaunchedEffect(documentUri, retryCount) {
        var openedDocument: PdfPreviewDocument? = null
        try {
            withContext(Dispatchers.IO) {
                openedDocument = PdfPreviewDocument.open(context, Uri.parse(documentUri))
            }
            document = openedDocument
            onPageCountReady(checkNotNull(openedDocument).pageCount)
            awaitCancellation()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.e(error, "Unable to open PDF preview")
            loadError = previewErrorMessage(error)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { openedDocument?.close() }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
    ) {
        val maxPanX = (constraints.maxWidth * (zoomScale - 1f) / 2f).coerceAtLeast(0f)
        val maxPanY = (constraints.maxHeight * (zoomScale - 1f) / 2f).coerceAtLeast(0f)
        val transformState = rememberTransformableState { zoomChange, panChange, _ ->
            val nextScale = (zoomScale * zoomChange).coerceIn(1f, 4f)
            val nextOffset = if (nextScale <= 1.01f) {
                Offset.Zero
            } else {
                val limitX = (constraints.maxWidth * (nextScale - 1f) / 2f).coerceAtLeast(0f)
                val limitY = (constraints.maxHeight * (nextScale - 1f) / 2f).coerceAtLeast(0f)
                Offset(
                    x = (panOffset.x + panChange.x).coerceIn(-limitX, limitX),
                    y = (panOffset.y + panChange.y).coerceIn(-limitY, limitY)
                )
            }
            onTransformChange(nextScale, nextOffset)
        }

        val loadedDocument = document
        when {
            loadError != null -> {
                PreviewLoadError(message = loadError!!, onRetry = { retryCount++ })
            }
            loadedDocument != null && pageIndexes.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.print_pages_invalid))
                }
            }
            loadedDocument != null -> {
                val zoomModifier = Modifier
                    .fillMaxSize()
                    .pointerInput(zoomScale) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (zoomScale > 1.1f) {
                                    onTransformChange(1f, Offset.Zero)
                                } else {
                                    onTransformChange(2f, Offset.Zero)
                                }
                            }
                        )
                    }
                    .let { mod ->
                        // Only attach transformable pan interception when zoomed, or let pinch work smoothly
                        if (zoomScale > 1.01f) {
                            mod.transformable(state = transformState)
                        } else {
                            mod.transformable(state = transformState, canPan = { false })
                        }
                    }
                    .graphicsLayer {
                        scaleX = zoomScale
                        scaleY = zoomScale
                        translationX = panOffset.x.coerceIn(-maxPanX, maxPanX)
                        translationY = panOffset.y.coerceIn(-maxPanY, maxPanY)
                    }

                LazyColumn(
                    state = listState,
                    modifier = zoomModifier,
                    userScrollEnabled = zoomScale <= 1.05f,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(
                        items = pageIndexes,
                        key = { idx, pageNo -> "${documentUri}_${idx}_$pageNo" }
                    ) { _, pageNumber ->
                        PdfPageSheet(
                            document = loadedDocument,
                            pageNumber = pageNumber
                        )
                    }
                }
            }
            else -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

@Composable
private fun PdfPageSheet(
    document: PdfPreviewDocument,
    pageNumber: Int
) {
    var retryCount by remember(document, pageNumber) { mutableStateOf(0) }
    var bitmap by remember(document, pageNumber, retryCount) { mutableStateOf<Bitmap?>(null) }
    var renderError by remember(document, pageNumber, retryCount) { mutableStateOf(false) }

    LaunchedEffect(document, pageNumber, retryCount) {
        try {
            bitmap = withContext(Dispatchers.IO) { document.renderPage(pageNumber) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.e(error, "Unable to render preview page %s", pageNumber + 1)
            renderError = true
        }
    }

    val aspectRatio = bitmap?.let { bmp ->
        if (bmp.height > 0) bmp.width.toFloat() / bmp.height.toFloat() else 595f / 842f
    } ?: (595f / 842f)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio.coerceIn(0.4f, 2.5f)),
        shape = RectangleShape,
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            when {
                renderError -> PreviewLoadError(
                    message = "第 ${pageNumber + 1} 页加载失败，请重试。",
                    onRetry = {
                        renderError = false
                        retryCount++
                    }
                )
                bitmap == null -> CircularProgressIndicator(modifier = Modifier.size(32.dp))
                else -> Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = "Page ${pageNumber + 1}",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
private fun ImageDocumentViewer(
    documentUri: String,
    zoomScale: Float,
    panOffset: Offset,
    onTransformChange: (Float, Offset) -> Unit
) {
    val context = LocalContext.current
    var bitmap by remember(documentUri) { mutableStateOf<Bitmap?>(null) }
    var loadError by remember(documentUri) { mutableStateOf<String?>(null) }
    var retryCount by remember(documentUri) { mutableStateOf(0) }

    LaunchedEffect(documentUri, retryCount) {
        try {
            bitmap = withContext(Dispatchers.IO) {
                val uri = Uri.parse(documentUri)
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("无法读取图片文件")
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 2048 || bounds.outHeight / (sample * 2) >= 2048) {
                    sample *= 2
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?: throw IllegalArgumentException("无法解析图片文件")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            loadError = previewErrorMessage(error)
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp)
            .clipToBounds(),
        contentAlignment = Alignment.Center
    ) {
        val transformState = rememberTransformableState { zoomChange, panChange, _ ->
            val nextScale = (zoomScale * zoomChange).coerceIn(1f, 4f)
            val nextOffset = if (nextScale <= 1.01f) {
                Offset.Zero
            } else {
                val limitX = (constraints.maxWidth * (nextScale - 1f) / 2f).coerceAtLeast(0f)
                val limitY = (constraints.maxHeight * (nextScale - 1f) / 2f).coerceAtLeast(0f)
                Offset(
                    x = (panOffset.x + panChange.x).coerceIn(-limitX, limitX),
                    y = (panOffset.y + panChange.y).coerceIn(-limitY, limitY)
                )
            }
            onTransformChange(nextScale, nextOffset)
        }

        when {
            loadError != null -> PreviewLoadError(message = loadError!!, onRetry = {
                loadError = null
                retryCount++
            })
            bitmap == null -> CircularProgressIndicator()
            else -> Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(zoomScale) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (zoomScale > 1.1f) onTransformChange(1f, Offset.Zero)
                                else onTransformChange(2f, Offset.Zero)
                            }
                        )
                    }
                    .transformable(state = transformState)
                    .graphicsLayer {
                        scaleX = zoomScale
                        scaleY = zoomScale
                        translationX = panOffset.x
                        translationY = panOffset.y
                    }
            )
        }
    }
}

@Composable
private fun PreviewLoadError(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(message, color = Color.DarkGray, textAlign = TextAlign.Center)
        TextButton(onClick = onRetry) { Text("重试") }
    }
}

@Composable
private fun PrintOptionsSheetContent(
    documentName: String,
    settings: PrintSettings,
    currentPage: Int?,
    totalPages: Int,
    onPrintPageRangeChange: (PageRange?) -> Unit,
    onSettingsChange: (PrintSettings) -> Unit,
    onConfirmPrint: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp)
    ) {
        Text(
            text = stringResource(R.string.print_options),
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            text = documentName,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(8.dp))

        PrintPageRangeSelector(
            selected = settings.pageRange,
            currentPage = currentPage?.plus(1),
            totalPages = totalPages,
            onSelected = onPrintPageRangeChange
        )

        // Copies
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.copies))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        if (settings.copies > 1) {
                            onSettingsChange(settings.copy(copies = settings.copies - 1))
                        }
                    }
                ) {
                    Text("-")
                }
                Text(
                    text = settings.copies.toString(),
                    modifier = Modifier.width(32.dp),
                    textAlign = TextAlign.Center
                )
                IconButton(
                    onClick = {
                        if (settings.copies < 99) {
                            onSettingsChange(settings.copy(copies = settings.copies + 1))
                        }
                    }
                ) {
                    Text("+")
                }
            }
        }

        // Paper size
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.paper_size))
            DropdownSelector(
                options = PaperSize.entries,
                selected = settings.paperSize,
                optionLabel = { it.name },
                onSelected = { onSettingsChange(settings.copy(paperSize = it)) }
            )
        }

        // Orientation
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.orientation))
            DropdownSelector(
                options = Orientation.entries,
                selected = settings.orientation,
                optionLabel = {
                    stringResource(
                        when (it) {
                            Orientation.PORTRAIT -> R.string.portrait
                            Orientation.LANDSCAPE -> R.string.landscape
                        }
                    )
                },
                onSelected = { onSettingsChange(settings.copy(orientation = it)) }
            )
        }

        // Color mode
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.color_mode))
            DropdownSelector(
                options = ColorMode.entries,
                selected = settings.colorMode,
                optionLabel = {
                    stringResource(
                        when (it) {
                            ColorMode.COLOR -> R.string.color
                            ColorMode.GRAYSCALE -> R.string.grayscale
                            ColorMode.BLACK_WHITE -> R.string.black_white
                        }
                    )
                },
                onSelected = { onSettingsChange(settings.copy(colorMode = it)) }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Button(
            onClick = onConfirmPrint,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Default.Print,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.start_print))
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun PrintPageRangeSelector(
    selected: PageRange?,
    currentPage: Int?,
    totalPages: Int,
    onSelected: (PageRange?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.print_pages))
        Box {
            TextButton(
                onClick = { expanded = true },
                enabled = totalPages > 1 || selected != null,
                modifier = Modifier.widthIn(max = 200.dp)
            ) {
                Text(
                    text = selected?.let { stringResource(R.string.print_pages_selection, it.toString()) }
                        ?: stringResource(R.string.print_pages_all),
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.print_pages_all)) },
                    onClick = {
                        expanded = false
                        onSelected(null)
                    }
                )
                if (currentPage != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.print_pages_current, currentPage)) },
                        onClick = {
                            expanded = false
                            onSelected(PageRange(specificPages = listOf(currentPage)))
                        }
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.print_pages_custom)) },
                    onClick = {
                        expanded = false
                        editing = true
                    }
                )
            }
        }
    }
    if (editing) {
        var input by remember { mutableStateOf(selected?.toString().orEmpty()) }
        val range = remember(input, totalPages) { PageRange.parseSelection(input, totalPages) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(stringResource(R.string.print_pages_custom)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text(stringResource(R.string.print_pages_bounds, totalPages)) },
                    supportingText = {
                        Text(
                            stringResource(
                                if (input.isNotBlank() && range == null) {
                                    R.string.print_pages_invalid
                                } else {
                                    R.string.page_range_hint
                                }
                            )
                        )
                    },
                    isError = input.isNotBlank() && range == null,
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(enabled = range != null, onClick = {
                    range?.let(onSelected)
                    editing = false
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(onClick = { editing = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }
}

@Composable
private fun <T> DropdownSelector(
    options: List<T>,
    selected: T,
    optionLabel: @Composable (T) -> String,
    onSelected: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) {
            Text(optionLabel(selected))
            Icon(imageVector = Icons.Default.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(optionLabel(option)) },
                    onClick = {
                        expanded = false
                        onSelected(option)
                    }
                )
            }
        }
    }
}

@Composable
private fun ViewerBottomBar(
    position: Int,
    previewPageCount: Int,
    selectedDocumentPage: Int?,
    onPreviousPage: () -> Unit,
    onNextPage: () -> Unit,
    onOpenPrintOptions: () -> Unit,
    canPrint: Boolean
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(0.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onPreviousPage,
                    enabled = position > 0
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.previous_page)
                    )
                }

                Column(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = if (previewPageCount == 0) "–" else "${position + 1} / $previewPageCount",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (selectedDocumentPage != null) {
                        Text(
                            text = stringResource(R.string.print_pages_selection, (selectedDocumentPage + 1).toString()),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                IconButton(
                    onClick = onNextPage,
                    enabled = position < previewPageCount - 1
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = stringResource(R.string.next_page)
                    )
                }
            }

            Button(
                onClick = onOpenPrintOptions,
                enabled = canPrint
            ) {
                Icon(
                    imageVector = Icons.Default.Print,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.print))
            }
        }
    }
}

@Composable
private fun ErrorView(message: String, onSelectDocument: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = stringResource(R.string.error_loading_document),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.error
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(16.dp))
        Button(onClick = onSelectDocument) { Text("重新选择文件") }
    }
}

@Composable
private fun PrintingProgressDialog(
    progress: Int,
    statusMessage: String,
    onCancel: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.5f)),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .padding(16.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "正在打印",
                    style = MaterialTheme.typography.titleMedium
                )

                Spacer(modifier = Modifier.height(16.dp))

                CircularProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.size(64.dp)
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "$progress%",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.primary
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(24.dp))

                Button(
                    onClick = onCancel,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("取消打印")
                }
            }
        }
    }
}
