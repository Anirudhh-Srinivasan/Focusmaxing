package com.topdawg.focusmaxxing.screens

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.topdawg.focusmaxxing.BuildConfig
import com.topdawg.focusmaxxing.solo.*
import com.topdawg.focusmaxxing.solo.SoloUiState
import com.topdawg.focusmaxxing.ui.components.*
import com.topdawg.focusmaxxing.ui.theme.*
import com.topdawg.focusmaxxing.ui.theme.FocusmaxxingTheme
import java.io.File
import java.util.LinkedHashMap
import kotlin.math.roundToInt
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass

@Composable
fun SoloStudyScreen(viewModel: SoloViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsState()
    var confirmLeave by remember { mutableStateOf(false) }
    BackHandler(enabled = state.activeSession != null) { confirmLeave = true }
    var topic by remember { mutableStateOf("") }
    var duration by remember { mutableIntStateOf(25) }
    var startPage by remember(state.selectedMaterial?.localId) { mutableStateOf(state.selectedMaterial?.lastReadPage?.toString() ?: "1") }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(viewModel::importMaterial) }
    var notificationsUnavailable by remember { mutableStateOf(android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> notificationsUnavailable = !granted }
    val keepScreenOn = state.phase == SoloPhase.READER
    DisposableEffect(keepScreenOn) {
        val window = (context as? android.app.Activity)?.window
        if (keepScreenOn) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    when (state.phase) {
        SoloPhase.SETUP -> SetupScreen(viewModel, state, topic, { topic = it }, duration, { duration = it }, startPage, { startPage = it }, picker::launch, onBack, context, notificationPermission::launch, notificationsUnavailable)
        SoloPhase.COUNTDOWN -> CountdownScreen(onFinished = viewModel::beginSession)
        SoloPhase.READER -> {
            val active = state.activeSession
            if (active == null) ErrorSoloScreen("No active session found.", onBack)
            else ReaderScreen(active.material, state.remainingSeconds, active.currentPage, viewModel::updateCurrentPage, { confirmLeave = true }, state.error, state.loading, viewModel::pauseSession)
        }
        SoloPhase.PAUSED -> {
            Column(Modifier.fillMaxSize().windowInsetsPadding(safeWindowInsets()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(if (state.activeSession?.startConfirmed == false) "CONNECT SESSION" else "SESSION PAUSED", color = ArcadeColors.Accent, style = MaterialTheme.typography.headlineSmall)
                Text("Study time stays paused while you are away. Resume when you are ready to read.", color = ArcadeColors.TextMuted)
                if (state.activeSession?.pausePending == true) Text("Pause is waiting for server confirmation. Reconnect before resuming.", color = ArcadeColors.Warning)
                state.error?.let { InlineError(it) }
                PixelButton(if (state.activeSession?.isAbandoned == true) "RETRY FINISH" else if (state.activeSession?.startConfirmed == false) "RETRY START" else "RESUME STUDY", viewModel::resumeSession, Modifier.fillMaxWidth(), loading = state.loading)
                PixelButton("LEAVE SESSION", { confirmLeave = true }, Modifier.fillMaxWidth(), kind = PixelButtonKind.Secondary, enabled = !state.loading)
            }
        }
        SoloPhase.CHECKPOINT -> {
            val active = state.activeSession
            if (active == null) ErrorSoloScreen("The checkpoint session is unavailable.", onBack)
            else CheckpointScreen(active.material.pageCount, active.segmentFromPage.coerceIn(1, active.material.pageCount), active.currentPage.coerceIn(1, active.material.pageCount), active.checkpointIsFinal, active.checkpointActiveElapsedMs?.let { (it - active.segmentStartActiveMs).coerceAtLeast(0) / 1000L } ?: 0L, state.loading, state.error, viewModel::submitCheckpoint, { confirmLeave = true }, active.checkpointSubmission)
        }
        SoloPhase.SEGMENT_RESULT -> Column {
            state.error?.let { InlineError(it) }
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            SegmentResultScreen(state.lastSegment, state.isFakeAi, viewModel::continueAfterSegment)
        }
        SoloPhase.RESULTS -> SessionResultsScreen(state.completedSession, viewModel::runItBack, onBack, state.rankedRoom, viewModel.currentUserId, viewModel::refreshRankedResults, state.loading, state.error)
    }
    if (confirmLeave) PixelDialog(onDismissRequest = { confirmLeave = false }, title = "LEAVE THIS SESSION?", confirmButton = { PixelButton("LEAVE", { confirmLeave = false; viewModel.leaveSession(onBack) }, kind = PixelButtonKind.Danger) }, dismissButton = { PixelButton("KEEP GOING", { confirmLeave = false }, kind = PixelButtonKind.Secondary) }) {
        Text("Your scored checkpoints are saved. The current unfinished segment will be lost.", color = ArcadeColors.Text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable private fun SetupScreen(viewModel: SoloViewModel, state: SoloUiState, topic: String, onTopic: (String) -> Unit, duration: Int, onDuration: (Int) -> Unit, startPage: String, onStartPage: (String) -> Unit, pick: (Array<String>) -> Unit, onBack: () -> Unit, context: android.content.Context, requestPermission: (String) -> Unit, notificationsUnavailable: Boolean) {
    var confirmRecovery by remember { mutableStateOf(false) }
    if (confirmRecovery) PixelDialog({ confirmRecovery = false }, "END UNFINISHED SESSION?", confirmButton = {
        PixelButton("END AND SAVE", { confirmRecovery = false; viewModel.finishUnfinishedServerSession() }, kind = PixelButtonKind.Danger)
    }, dismissButton = { PixelButton("CANCEL", { confirmRecovery = false }, kind = PixelButtonKind.Secondary) }) {
        Text("Use this after reinstalling or losing local session data. This ends any unfinished session on this account, including another device. Graded checkpoints are saved; a ranked session is forfeited.", color = ArcadeColors.TextMuted)
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(safeWindowInsets()).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack) { Text("← HOME", color = ArcadeColors.TextMuted) }
        Text("SOLO BATTLE", color = ArcadeColors.Accent, style = MaterialTheme.typography.headlineSmall)
        PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Accent) {
            Text("MISSION", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(12.dp))
            PixelTextField(topic, onTopic, "TOPIC", placeholder = "What are you learning?", supportingMessage = "Pick one thing to lock in on.", singleLine = true)
        }
        PixelCard(Modifier.fillMaxWidth()) {
            Text("STUDY MATERIAL", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(8.dp))
            if (state.materials.isEmpty()) Text("Pick a PDF or TXT file to load your material.", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
            state.materials.forEach { material ->
                val selected = state.selectedMaterial?.localId == material.localId
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RadioButton(selected, { viewModel.selectMaterial(material) }, colors = RadioButtonDefaults.colors(selectedColor = ArcadeColors.Accent, unselectedColor = ArcadeColors.TextMuted))
                    Column(Modifier.weight(1f)) { Text(material.displayName, color = ArcadeColors.Text, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis); Text("${material.pageCount} pages", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall) }
                }
            }
            PixelButton("PICK PDF OR TXT", { pick(arrayOf("application/pdf", "text/plain")) }, Modifier.fillMaxWidth(), kind = PixelButtonKind.Secondary)
        }
        PixelCard(Modifier.fillMaxWidth()) {
            Text("SESSION LENGTH", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                SoloConstants.SESSION_LENGTHS_MINUTES.forEach { minutes ->
                    DurationChip(if (BuildConfig.DEBUG && minutes == 2) "2 MIN · DEBUG" else "$minutes MIN", duration == minutes) { onDuration(minutes) }
                }
                }
            }
            Spacer(Modifier.height(10.dp))
            PixelTextField(startPage, { onStartPage(it.filter(Char::isDigit)) }, "START PAGE", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
        }
        if (state.isFakeAi) PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Info) { Text("DEV MODE · recall scores are based on summary length.", color = ArcadeColors.Info, style = MaterialTheme.typography.bodySmall) }
        if (notificationsUnavailable) Text("Notifications are off. Checkpoints appear while Focusmaxxing is open.", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
        state.error?.let { InlineError(it) }
        PixelButton("START SESSION", {
            if (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) requestPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            viewModel.prepareSession(topic, duration, startPage.toIntOrNull() ?: -1)
        }, Modifier.fillMaxWidth(), loading = state.loading)
        if (state.activeSession != null) PixelButton("RESUME ACTIVE SESSION", viewModel::openSolo, Modifier.fillMaxWidth(), kind = PixelButtonKind.Secondary)
        if (!state.isFakeAi && state.activeSession == null) TextButton(onClick = { confirmRecovery = true }, enabled = !state.loading) { Text("Recover / end a lost server session", color = ArcadeColors.TextMuted) }
        PixelCard(Modifier.fillMaxWidth()) {
            Text("RECENT RUNS", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium)
            if (state.historyLoading && state.recentSessions.isEmpty()) PixelLoadingIndicator(contentDescription = "Loading recent sessions")
            if (!state.historyLoading && state.recentSessions.isEmpty()) Text("Completed study sessions will show here.", color = ArcadeColors.TextMuted)
            state.historyError?.let { Text(it, color = ArcadeColors.Danger) }
            if (state.historyError != null) PixelButton("RETRY HISTORY", viewModel::retryHistory, kind = PixelButtonKind.Secondary)
            state.recentSessions.forEach { session ->
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = ArcadeColors.Border)
                Text(session.topic, color = ArcadeColors.Text, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${session.materialName} · ${java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault()).format(java.util.Date(session.endedAtMs))}", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${session.totalPoints} XP · ${session.totalWordsCovered} words${if (session.abandoned) " · left early" else ""}", color = ArcadeColors.Text, style = MaterialTheme.typography.bodySmall)
                PixelButton("VIEW RESULTS", { viewModel.openHistorySession(session) }, kind = PixelButtonKind.Secondary, enabled = !state.loading)
            }
        }
    }
}

@Composable private fun DurationChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label, style = MaterialTheme.typography.labelLarge) }, colors = FilterChipDefaults.filterChipColors(containerColor = ArcadeColors.SurfaceHigh, labelColor = ArcadeColors.TextMuted, selectedContainerColor = ArcadeColors.Accent, selectedLabelColor = ArcadeColors.Background), border = FilterChipDefaults.filterChipBorder(enabled = true, selected = selected, borderColor = ArcadeColors.Border, selectedBorderColor = ArcadeColors.Accent))
}

@Composable private fun CountdownScreen(onFinished: () -> Unit) {
    var seconds by remember { mutableIntStateOf(SoloConstants.COUNTDOWN_SECONDS) }
    LaunchedEffect(Unit) { while (seconds > 1) { kotlinx.coroutines.delay(1_000); seconds-- }; kotlinx.coroutines.delay(1_000); onFinished() }
    Box(Modifier.fillMaxSize().windowInsetsPadding(safeWindowInsets()), contentAlignment = Alignment.Center) { Text(seconds.toString(), color = ArcadeColors.Accent, style = MaterialTheme.typography.displayLarge) }
}

@Composable private fun ReaderScreen(material: SoloMaterial, remaining: Long, currentPage: Int, onCurrentPage: (Int) -> Unit, onLeaveRequested: () -> Unit, error: String?, leaving: Boolean, onPause: () -> Unit) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (currentPage - 1).coerceIn(0, material.pageCount - 1))
    var textResult by remember(material.localId) { mutableStateOf<Result<List<String>>>(Result.success(emptyList())) }
    LaunchedEffect(material.localId) {
        val loaded: Result<List<String>> = try {
            val pages = if (material.isPdf) emptyList() else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                SoloMaterialFiles.splitTxtIntoPages(File(material.localPath).readText(Charsets.UTF_8))
            }
            Result.success(pages)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
        textResult = loaded
    }
    val textPages = textResult.getOrNull().orEmpty()
    LaunchedEffect(listState) {
        snapshotFlow { val info = listState.layoutInfo; info.visibleItemsInfo.maxByOrNull { item -> (minOf(item.offset + item.size, info.viewportEndOffset) - maxOf(item.offset, info.viewportStartOffset)).coerceAtLeast(0) }?.index }.collect { it?.let { index -> onCurrentPage((index + 1).coerceIn(1, material.pageCount)) } }
    }
    val timeFraction = (remaining.toFloat() / (SoloConstants.MAX_SESSION_MINUTES * 60f)).coerceIn(0f, 1f)
    Column(Modifier.fillMaxSize().windowInsetsPadding(safeWindowInsets()).background(ArcadeColors.Background)) {
        PixelProgressBar(timeFraction, Modifier.fillMaxWidth().height(3.dp), segments = 32, color = ArcadeColors.AccentDim, contentDescription = "Study timer")
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${remaining / 60}:${(remaining % 60).toString().padStart(2, '0')}", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium, fontFamily = PixelHeadingFont)
            Text("$currentPage / ${material.pageCount}", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onPause, enabled = !leaving) { Text("Pause", color = ArcadeColors.Accent) }
            TextButton(onClick = onLeaveRequested, enabled = !leaving) { Text(if (leaving) "Saving…" else "Leave", color = ArcadeColors.TextMuted) }
        }
        error?.takeIf(String::isNotBlank)?.let { Text(it, color = ArcadeColors.Danger, modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
    if (material.isPdf) {
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { items(material.pageCount) { index -> PdfPage(material.localPath, index, Modifier.fillMaxWidth()) } }
        } else if (textResult.isFailure) {
            Column(Modifier.padding(20.dp)) { Text("Could not read this text material from private storage.", color = ArcadeColors.Danger); TextButton(onClick = onLeaveRequested) { Text("Leave session") } }
        } else LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp)) {
            itemsIndexed(textPages) { index, page ->
                Text("PAGE ${index + 1}", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.labelMedium)
                Text(page, Modifier.padding(vertical = 16.dp), color = Color(0xFFF0EEE8), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, lineHeight = 30.sp))
                HorizontalDivider(Modifier.padding(vertical = 18.dp), color = ArcadeColors.Border)
            }
        }
    }
}

@Composable private fun PdfPage(path: String, pageIndex: Int, modifier: Modifier = Modifier) {
    var retry by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val screenWidthPx = remember(context, density) { (context.resources.displayMetrics.widthPixels * 2).coerceAtLeast(1200) }
    val result by produceState<Result<Bitmap?>?>(null, path, pageIndex, retry, screenWidthPx) {
        val loaded = try {
            Result.success(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PdfBitmapCache.render(path, pageIndex, screenWidthPx) })
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
        value = loaded
    }
    val bitmap = result?.getOrNull()
    var zoom by remember(path, pageIndex) { mutableFloatStateOf(1f) }
    var panX by remember(path, pageIndex) { mutableFloatStateOf(0f) }
    var panY by remember(path, pageIndex) { mutableFloatStateOf(0f) }
    BoxWithConstraints(modifier) {
        val widthPx = with(density) { maxWidth.toPx() }
        val pageRatio = bitmap?.let { it.height.toFloat() / it.width } ?: 1.414f
        val pageHeight = with(density) { (widthPx * pageRatio).toDp() }
        val interaction = Modifier
            .clipToBounds()
            .pointerInput(path, pageIndex, widthPx, pageHeight) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var previousCentroid: Offset? = null
                    var previousSpan = 0f
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2 || zoom > 1f) {
                            val centroid = pressed.map { it.position }.reduce { a, b -> a + b } / pressed.size.toFloat()
                            val span = pressed.map { (it.position - centroid).getDistance() }.average().toFloat() * 2f
                            val oldCentroid = previousCentroid
                            val nextZoom = if (pressed.size >= 2 && previousSpan > 0f && span > 0f) (zoom * span / previousSpan).coerceIn(1f, 4f) else zoom
                            val maxX = widthPx * (nextZoom - 1f) / 2f
                            val maxY = pageHeight.toPx() * (nextZoom - 1f) / 2f
                            zoom = nextZoom
                            if (oldCentroid != null) {
                                panX = (panX + centroid.x - oldCentroid.x).coerceIn(-maxX, maxX)
                                panY = (panY + centroid.y - oldCentroid.y).coerceIn(-maxY, maxY)
                            }
                            if (nextZoom == 1f) { panX = 0f; panY = 0f }
                            pressed.forEach { it.consume() }
                            previousCentroid = centroid
                            previousSpan = span
                        } else {
                            previousCentroid = null
                            previousSpan = 0f
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(path, pageIndex) {
                detectTapGestures(onDoubleTap = {
                    val next = if (zoom < 1.5f) 2f else 1f
                    zoom = next
                    if (next == 1f) { panX = 0f; panY = 0f }
                })
            }
        when {
            bitmap != null && !bitmap.isRecycled -> Image(
                bitmap.asImageBitmap(), "PDF page ${pageIndex + 1}",
                modifier = interaction
                    .fillMaxWidth()
                    .height(pageHeight)
                    .background(Color.White)
                    .graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = panX; translationY = panY }
                    .border(1.dp, ArcadeColors.Border, PixelShape(steps = 1))
            )
            result?.isFailure == true -> PixelCard(Modifier.fillMaxWidth().heightIn(min = 240.dp), accent = ArcadeColors.Danger) {
                Text("PAGE ${pageIndex + 1} COULDN'T LOAD", color = ArcadeColors.Danger, style = MaterialTheme.typography.labelLarge)
                Text("This PDF page may be encrypted or damaged.", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
                PixelButton("RETRY PAGE", { retry++ }, kind = PixelButtonKind.Secondary)
            }
            else -> PixelCard(Modifier.fillMaxWidth().height(420.dp), accent = ArcadeColors.Border, containerColor = Color.White) {
                Box(Modifier.fillMaxSize().semantics { contentDescription = "Loading PDF page ${pageIndex + 1}" }, contentAlignment = Alignment.Center) {
                    PixelLoadingIndicator(color = ArcadeColors.AccentDim, contentDescription = "Loading PDF page ${pageIndex + 1}")
                }
            }
        }
    }
}

private object PdfBitmapCache {
    private val cache = LinkedHashMap<String, Bitmap>(5, .75f, true)
    @Synchronized fun render(path: String, page: Int, targetWidth: Int): Bitmap? {
        val key = "$path#$page@$targetWidth"; cache[key]?.takeUnless(Bitmap::isRecycled)?.let { return it }
        val descriptor = ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
        val bitmap = descriptor.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                require(page in 0 until renderer.pageCount) { "PDF page is unavailable." }
                renderer.openPage(page).use { pdfPage ->
                    val (width, height) = PdfRenderSizing.size(pdfPage.width, pdfPage.height, targetWidth)
                    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { output ->
                        try {
                            output.eraseColor(android.graphics.Color.WHITE)
                            pdfPage.render(output, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        } catch (error: Exception) { output.recycle(); throw error }
                    }
                }
            }
        }
        cache[key] = bitmap
        var cachedBytes = cache.values.sumOf { it.allocationByteCount.toLong() }
        val iterator = cache.entries.iterator()
        while (cachedBytes > SoloConstants.PDF_BITMAP_CACHE_BYTES && iterator.hasNext()) {
            cachedBytes -= iterator.next().value.allocationByteCount
            iterator.remove()
            // Compose may still display an evicted bitmap. Let GC free it only
            // after all image references are gone; recycling here can crash draws.
        }
        return bitmap
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D10, heightDp = 900)
@Composable private fun SoloSetupPreview() = FocusmaxxingTheme {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("SOLO BATTLE", color = ArcadeColors.Accent, style = MaterialTheme.typography.headlineSmall)
        PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Accent) { Text("MISSION", style = MaterialTheme.typography.titleMedium); PixelTextField("Cell biology", {}, "TOPIC") }
        PixelCard(Modifier.fillMaxWidth()) { Text("STUDY MATERIAL", style = MaterialTheme.typography.titleMedium); Text("Biology notes.pdf · 48 pages", color = ArcadeColors.TextMuted); PixelButton("PICK PDF OR TXT", {}, kind = PixelButtonKind.Secondary) }
        PixelCard(Modifier.fillMaxWidth()) { Text("SESSION LENGTH", style = MaterialTheme.typography.titleMedium); Text("2 MIN · DEBUG     25 MIN     45 MIN     60 MIN     90 MIN"); PixelTextField("12", {}, "START PAGE") }
        PixelButton("START SESSION", {})
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D10)
@Composable private fun ReaderPreview() = FocusmaxxingTheme {
    Column(Modifier.fillMaxSize().padding(top = 30.dp)) {
        PixelProgressBar(.62f, Modifier.fillMaxWidth().height(3.dp), segments = 32)
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween) { Text("24:18", fontFamily = PixelHeadingFont, color = ArcadeColors.Text); Text("12 / 48", color = ArcadeColors.TextMuted); Text("Leave", color = ArcadeColors.TextMuted) }
        Text("PAGE 12", Modifier.padding(horizontal = 20.dp), color = ArcadeColors.TextMuted, style = MaterialTheme.typography.labelMedium)
        Text("Photosynthesis converts light energy into chemical energy stored in glucose. Chlorophyll in chloroplasts captures sunlight, which powers the reactions that combine carbon dioxide and water.", Modifier.padding(20.dp), color = Color(0xFFF0EEE8), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, lineHeight = 30.sp))
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D10, heightDp = 900)
@Composable private fun CheckpointPreview() = FocusmaxxingTheme {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("CHECKPOINT", color = ArcadeColors.Accent, style = MaterialTheme.typography.headlineSmall)
        PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Info) { Text("Scores are estimates. Your timer is paused while you check in.") }
        PixelCard(Modifier.fillMaxWidth()) { Text("PAGES COVERED", style = MaterialTheme.typography.titleMedium); Row { PixelTextField("12", {}, "FROM", Modifier.weight(1f)); PixelTextField("18", {}, "TO", Modifier.weight(1f)) } }
        PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Accent) { Text("QUICK RECALL", style = MaterialTheme.typography.titleMedium); PixelTextField("The mitochondria produces ATP through cellular respiration. Glycolysis splits glucose in the cytoplasm, then the Krebs cycle and electron transport chain produce most of the energy.", {}, "WHAT DID YOU LEARN?", minLines = 4); PixelProgressBar(.48f, Modifier.fillMaxWidth(), segments = 15); Text("72 / 150 words · good to go", color = ArcadeColors.Accent) }
        PixelButton("SUBMIT CHECKPOINT", {})
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D10, heightDp = 850)
@Composable private fun SegmentResultPreview() = FocusmaxxingTheme {
    SegmentResultScreen(SoloSegmentRecord(12, 18, 7, 410, 900, 82, 27, 0, 8, listOf(12, 13, 14, 15), List(48) { 80 }, 410, .82, 1.0, "Strong recall. You connected the key steps.", listOf("Review the role of oxygen."), false), false, {})
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D10, heightDp = 900)
@Composable private fun SessionResultsPreview() = FocusmaxxingTheme {
    SessionResultsScreen(SoloSessionRecord("preview", "Cell biology", "1", "Biology notes.pdf", 0, 0, 1200, 2700, 12, 26, listOf(SoloSegmentRecord(12, 18, 7, 410, 900, 82, 27, 0, 8, listOf(12, 13, 14, 15), List(48) { 80 }, feedback = "Strong recall.", keyPointsMissed = emptyList(), didNotCoverAnything = false)), 410, 0, 12, 12, true, false, "2026-10-04", 1010, "Silver"), {}, {})
}

@Preview(showBackground = true, backgroundColor = 0xFF0B0D10)
@Composable private fun RankUpPreview() = FocusmaxxingTheme { PixelDialog({}, "RANK UP!", confirmButton = { PixelButton("LET'S GO", {}) }) { Text("You crossed into Silver."); RankBadge("Silver", Modifier.fillMaxWidth(), RankBadgeSize.Large) } }

@Composable private fun CheckpointScreen(pageCount: Int, defaultFrom: Int, defaultTo: Int, isFinal: Boolean, activeSeconds: Long, loading: Boolean, error: String?, onSubmit: (Int, Int, String, Boolean) -> Unit, onLeave: () -> Unit, submission: CheckpointSubmission? = null) {
    var from by remember(defaultFrom) { mutableStateOf((submission?.fromPage ?: defaultFrom).toString()) }
    var to by remember(defaultTo) { mutableStateOf((submission?.toPage ?: defaultTo).toString()) }
    var summary by remember { mutableStateOf(submission?.summary.orEmpty()) }
    var nothing by remember { mutableStateOf(submission?.nothingCovered ?: false) }
    val wordCount = remember(summary) { Regex("\\b[\\w'-]+\\b").findAll(summary).count() }
    val validWords = wordCount in SoloConstants.MIN_RECALL_WORDS..SoloConstants.MAX_RECALL_WORDS
    Column(Modifier.fillMaxSize().windowInsetsPadding(safeWindowInsets()).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("CHECKPOINT", color = ArcadeColors.Accent, style = MaterialTheme.typography.headlineSmall)
        Text(if (isFinal) "Final recall check" else "Lock in what stuck.", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Info) { Text("Scores are estimates. Your timer is paused while you check in.", color = ArcadeColors.Text, style = MaterialTheme.typography.bodySmall) }
        PixelCard(Modifier.fillMaxWidth()) {
            Text("PAGES COVERED", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PixelTextField(from, { from = it.filter(Char::isDigit) }, "FROM", Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, enabled = !loading && submission == null)
                PixelTextField(to, { to = it.filter(Char::isDigit) }, "TO", Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, enabled = !loading && submission == null)
            }
            Text("Pages 1–$pageCount · up to ${SoloConstants.MAX_PAGES_PER_CHECKPOINT} pages", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(nothing, { nothing = it }, enabled = !loading && submission == null, colors = CheckboxDefaults.colors(checkedColor = ArcadeColors.Accent, uncheckedColor = ArcadeColors.TextMuted)); Text("I didn't cover anything", color = ArcadeColors.Text) }
        }
        PixelCard(Modifier.fillMaxWidth(), accent = if (validWords) ArcadeColors.Accent else null) {
            Text("QUICK RECALL", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(8.dp))
            PixelTextField(summary, { value -> if (Regex("\\b[\\w'-]+\\b").findAll(value).count() <= SoloConstants.MAX_RECALL_WORDS) summary = value }, "WHAT DID YOU LEARN?", placeholder = "Write 2–4 sentences…", supportingMessage = "15–150 words", enabled = !nothing && !loading && submission == null, minLines = 4)
            Spacer(Modifier.height(8.dp)); PixelProgressBar((wordCount / SoloConstants.MAX_RECALL_WORDS.toFloat()).coerceIn(0f, 1f), Modifier.fillMaxWidth().height(10.dp), segments = 15, color = if (validWords) ArcadeColors.Accent else ArcadeColors.Info, contentDescription = "Recall word count $wordCount of ${SoloConstants.MAX_RECALL_WORDS}")
            Text("$wordCount / ${SoloConstants.MAX_RECALL_WORDS} words${if (validWords) " · good to go" else " · 15 min / 150 max"}", color = if (validWords) ArcadeColors.Accent else ArcadeColors.TextMuted, style = MaterialTheme.typography.labelMedium)
        }
            Text("Study time: ${activeSeconds / 60} min ${activeSeconds % 60} sec", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
        error?.takeIf(String::isNotBlank)?.let { InlineError(it) }
        if (submission != null) Text("Retries reuse your saved checkpoint answers and ID.", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
        PixelButton(if (isFinal) "FINISH SESSION" else "SUBMIT CHECKPOINT", { onSubmit(from.toIntOrNull() ?: -1, to.toIntOrNull() ?: -1, summary, nothing) }, Modifier.fillMaxWidth(), loading = loading)
        PixelButton("LEAVE SESSION", onLeave, Modifier.fillMaxWidth(), kind = PixelButtonKind.Secondary, enabled = !loading)
    }
}

@Composable private fun SegmentResultScreen(segment: SoloSegmentRecord?, fake: Boolean, onContinue: () -> Unit) {
    if (segment == null) return ErrorSoloScreen("The segment result is unavailable.", onContinue)
    Column(Modifier.fillMaxSize().windowInsetsPadding(safeWindowInsets()).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("SEGMENT CLEAR", color = ArcadeColors.Accent, style = MaterialTheme.typography.headlineSmall)
        Text("Scores are estimates${if (fake) " · DEV MODE" else ""}", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
        PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Accent) {
            Text(if (segment.didNotCoverAnything) "NO PAGES COVERED" else "PAGES ${segment.fromPage}–${segment.toPage}", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium)
            Text("${segment.wordsCovered} words · ${segment.activeSeconds / 60} min · ${segment.paceWpm} wpm · ${segment.recallScore}% recall", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
            var displayed by remember(segment.points) { mutableIntStateOf(0) }
            LaunchedEffect(segment.points) { for (value in 1..segment.points.coerceAtMost(100)) { displayed = value; kotlinx.coroutines.delay(18) }; displayed = segment.points }
            Text("$displayed XP", color = ArcadeColors.Accent, fontFamily = PixelHeadingFont, fontSize = 22.sp, modifier = Modifier.padding(vertical = 8.dp))
            SegmentCreditLine(segment)
            if (segment.points == 0) SoloScoring.zeroPointsReason(segment.recallScore, SoloScoring.pagesReflected(segment.fromPage, segment.toPage, segment.pagesReflected).size)?.let { Text(it, color = ArcadeColors.Warning, style = MaterialTheme.typography.bodySmall) }
            Text(segment.feedback, color = ArcadeColors.Text, style = MaterialTheme.typography.bodyMedium)
            if (segment.keyPointsMissed.isNotEmpty()) { Text("KEY POINTS TO REVISIT", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.labelLarge); segment.keyPointsMissed.forEach { Text("• $it", color = ArcadeColors.Text, style = MaterialTheme.typography.bodySmall) } }
        }
        Spacer(Modifier.weight(1f)); PixelButton("BACK TO READING", onContinue, Modifier.fillMaxWidth())
    }
}

@Composable private fun SessionResultsScreen(session: SoloSessionRecord?, onRunItBack: () -> Unit, onBack: () -> Unit, room: com.topdawg.focusmaxxing.data.Room? = null, myUid: String? = null, onRefreshRanked: () -> Unit = {}, loading: Boolean = false, error: String? = null) {
    if (session == null) return ErrorSoloScreen("The saved session result is unavailable.", onBack)
    val xpBefore = (session.xpAfter - session.totalPoints).coerceAtLeast(0)
    val oldRank = SoloScoring.rankForXp(xpBefore)
    val progress = SoloScoring.rankProgress(session.xpAfter)
    val animationsEnabled = rememberAnimationsEnabled()
    var displayedPoints by remember(session.sessionId) { mutableIntStateOf(0) }
    var showRankUp by remember(session.sessionId) { mutableStateOf(oldRank != progress.rank) }
    val animatedProgress by animateFloatAsState(progress.progressWithinRank, animationSpec = if (animationsEnabled) androidx.compose.animation.core.tween(180) else androidx.compose.animation.core.snap(), label = "rank-progress")
    LaunchedEffect(session.sessionId) { if (session.totalPoints <= 120) { for (value in 0..session.totalPoints) { displayedPoints = value; kotlinx.coroutines.delay(10) } } else { displayedPoints = session.totalPoints }; displayedPoints = session.totalPoints }
    LazyColumn(Modifier.fillMaxSize().windowInsetsPadding(safeWindowInsets()).padding(16.dp), contentPadding = PaddingValues(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("SESSION COMPLETE", color = ArcadeColors.Accent, style = MaterialTheme.typography.headlineSmall) }
        item { Text("$displayedPoints XP earned · ${session.totalWordsCovered} words · ${session.interruptions} interruptions", color = ArcadeColors.Text, style = MaterialTheme.typography.bodyMedium) }
        session.dawgScore?.let { score -> item {
            PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Info) {
                Text("DAWGSCORE ${"%.1f".format(score)} / 100", color = ArcadeColors.Info, style = MaterialTheme.typography.titleMedium)
                val completion = session.completionScore
                val recall = session.recallScore
                val consistency = session.consistencyScore
                if (completion != null && recall != null && consistency != null) {
                    Text("50% completion: ${"%.1f".format(completion)}\n30% recall: ${"%.1f".format(recall)}\n20% consistency: ${"%.1f".format(consistency)}", color = ArcadeColors.TextMuted)
                }
                Text("Server-observed time and graded recall. Scores cannot prove someone studied.", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
            }
        } }
        if (session.roomCode != null) item {
            PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Gold) {
                Text("RANKED RESULTS", color = ArcadeColors.Gold, style = MaterialTheme.typography.titleMedium)
                val delta = room?.battleRpDeltas?.get(myUid)
                Text(if (delta == null) "Waiting for every frozen member to finish or forfeit." else "${if (delta >= 0) "+" else ""}$delta RP", color = ArcadeColors.Text)
                room?.battleMemberIds?.forEach { uid ->
                    val name = room.players.firstOrNull { it.uid == uid }?.username ?: if (uid == myUid) "You" else "Player"
                    val result = room.battleResults[uid]
                    Text("$name · ${if (result == null) "studying" else if (result.abandoned) "forfeit" else "${result.dawgScore} DawgScore"}${room.battleRpDeltas[uid]?.let { " · ${if (it >= 0) "+" else ""}$it RP" }.orEmpty()}", color = ArcadeColors.TextMuted)
                }
                PixelButton("REFRESH RANKED RESULTS", onRefreshRanked, Modifier.fillMaxWidth(), kind = PixelButtonKind.Secondary, loading = loading)
            }
        }
        error?.let { item { InlineError(it) } }
        item {
            PixelCard(Modifier.fillMaxWidth(), accent = ArcadeColors.Accent) {
                RankBadge(progress.rank.label, size = RankBadgeSize.Medium)
                Text("${session.xpAfter} XP", color = ArcadeColors.Accent, fontFamily = PixelHeadingFont, fontSize = 20.sp)
                if (progress.nextRank != null) { PixelProgressBar(animatedProgress, Modifier.fillMaxWidth().padding(vertical = 8.dp), contentDescription = "Progress to ${progress.nextRank.label}"); Text("${progress.xpToNextRank} XP to ${progress.nextRank.label}", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall) } else Text("TOP RANK", color = ArcadeColors.Accent)
                Text("Scores are estimates.", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
        item { Text("SEGMENTS", color = ArcadeColors.Text, style = MaterialTheme.typography.titleMedium) }
        itemsIndexed(session.segments) { index, segment ->
            PixelCard(Modifier.fillMaxWidth()) {
                Text("SEGMENT ${index + 1} · ${if (segment.didNotCoverAnything) "NO PAGES" else "PAGES ${segment.fromPage}–${segment.toPage}"}", color = ArcadeColors.Text, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(6.dp)); Text("${segment.wordsCovered} words · ${segment.activeSeconds / 60} min · ${segment.recallScore}% recall · ${segment.points} XP", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
                SegmentCreditLine(segment)
                if (segment.points == 0) SoloScoring.zeroPointsReason(segment.recallScore, SoloScoring.pagesReflected(segment.fromPage, segment.toPage, segment.pagesReflected).size)?.let { Text(it, color = ArcadeColors.Warning, style = MaterialTheme.typography.bodySmall) }
                Text(segment.feedback, color = ArcadeColors.Text, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (session.roomCode == null) item { PixelButton("RUN IT BACK", onRunItBack, Modifier.fillMaxWidth()) }
        item { PixelButton("BACK TO HOME", onBack, Modifier.fillMaxWidth(), kind = PixelButtonKind.Secondary) }
    }
    if (showRankUp) PixelDialog(onDismissRequest = { showRankUp = false }, title = "RANK UP!", confirmButton = { PixelButton("LET'S GO", { showRankUp = false }) }) {
        Text("You crossed into ${progress.rank.label}.", color = ArcadeColors.Text, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(16.dp)); RankBadge(progress.rank.label, Modifier.fillMaxWidth(), RankBadgeSize.Large)
    }
}

@Composable private fun SegmentCreditLine(segment: SoloSegmentRecord) {
    val pages = SoloScoring.pagesReflected(segment.fromPage, segment.toPage, segment.pagesReflected)
    val total = SoloScoring.creditedWords(segment.pageWordCounts, segment.fromPage, segment.toPage, (segment.fromPage..segment.toPage).toList())
    val credited = SoloScoring.creditedWords(segment.pageWordCounts, segment.fromPage, segment.toPage, pages)
    Text("Pages credited: ${pages.size} of ${segment.fromPage}–${segment.toPage} ($credited of $total words)", color = ArcadeColors.TextMuted, style = MaterialTheme.typography.bodySmall)
}

@Composable private fun ErrorSoloScreen(message: String, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(safeWindowInsets()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { InlineError(message); PixelButton("BACK", onBack, Modifier.fillMaxWidth(), kind = PixelButtonKind.Secondary) }
}
