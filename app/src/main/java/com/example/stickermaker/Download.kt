package com.example.stickermaker

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.UUID

// =====================================================================
//  Save stickers as ordinary files on the phone (gallery / Movies / Downloads)
// =====================================================================

data class DownloadResult(
    val saved: Int, val already: Int, val failed: Int, val folder: String, val cancelled: Boolean = false,
) {
    fun text(): String =
        Lang.t("dl_done", saved, already, failed) + "\n" + Lang.t("dl_where") +
            (if (cancelled) "\n" + Lang.t("dl_cancelled") else "")
}

object StickerSaver {
    private const val ROOT = "Sticker Maker"

    /** Makes a text safe to use as a folder name (Arabic letters are kept). */
    fun cleanName(text: String, fallback: String = "stickers"): String {
        val cleaned = text.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").trim().trim('.').take(60)
        return cleaned.ifBlank { fallback }
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
        "webp" -> "image/webp"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webm" -> "video/webm"
        else -> "application/octet-stream"
    }

    /**
     * Saves one file as <Pictures|Movies|Downloads>/Sticker Maker/[folder]/[name].
     * Returns true if it was saved, false if a file with that name was already there.
     */
    fun save(context: Context, folder: String, name: String, open: () -> InputStream): Boolean {
        val mime = mimeOf(name)
        val base = when {
            mime.startsWith("image/") -> Environment.DIRECTORY_PICTURES
            mime.startsWith("video/") -> Environment.DIRECTORY_MOVIES
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        val sub = "$ROOT/$folder"
        return if (Build.VERSION.SDK_INT >= 29) saveScoped(context, base, sub, name, mime, open)
        else saveLegacy(context, base, sub, name, mime, open)
    }

    fun save(context: Context, folder: String, name: String, file: File): Boolean =
        save(context, folder, name) { file.inputStream() }

    @androidx.annotation.RequiresApi(29)
    private fun saveScoped(
        context: Context, base: String, sub: String, name: String, mime: String, open: () -> InputStream,
    ): Boolean {
        val resolver = context.contentResolver
        val collection = when {
            mime.startsWith("image/") -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            mime.startsWith("video/") -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relative = "$base/$sub/"

        // Already saved by an earlier run? Then skip it instead of making "name (1)".
        resolver.query(
            collection, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(name, relative), null,
        )?.use { if (it.moveToFirst()) return false }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("Could not create the file")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Could not open the file")
            out.use { o -> open().use { it.copyTo(o) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return true
    }

    // Android 9 and older: plain files plus a media scan so the gallery shows them.
    @Suppress("DEPRECATION")
    private fun saveLegacy(
        context: Context, base: String, sub: String, name: String, mime: String, open: () -> InputStream,
    ): Boolean {
        val dir = File(Environment.getExternalStoragePublicDirectory(base), sub).apply { mkdirs() }
        val target = File(dir, name)
        if (target.exists()) return false
        try {
            open().use { input -> target.outputStream().use { input.copyTo(it) } }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf(mime), null)
        return true
    }

    /** Saves every sticker of a pack made in this app. */
    fun savePack(context: Context, store: StickerStore, pack: StickerPack): DownloadResult {
        val dir = store.packDir(pack.id)
        val folder = cleanName(pack.name)
        var saved = 0
        var already = 0
        pack.stickers.forEachIndexed { i, s ->
            val name = String.format(Locale.US, "%03d.webp", i + 1)
            if (save(context, folder, name, File(dir, s.file))) saved++ else already++
        }
        return DownloadResult(saved, already, 0, folder)
    }
}

/** Asks for the storage permission on Android 9 and older (newer versions need none). */
@Composable
fun rememberSaveGate(onDenied: () -> Unit): (() -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pending
        pending = null
        if (granted) action?.invoke() else onDenied()
    }
    return { action ->
        val ok = Build.VERSION.SDK_INT >= 29 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        if (ok) {
            action()
        } else {
            pending = action
            launcher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }
}

// =====================================================================
//  Telegram: download a whole pack to the phone
// =====================================================================

object TelegramDownload {
    /**
     * Static stickers are saved as WebP (or PNG), video stickers as WebM,
     * and animated (TGS) stickers as animated WebP (the raw .tgs when that conversion fails).
     */
    fun run(
        context: Context,
        token: String,
        input: String,
        asPng: Boolean,
        progress: (Int, Int) -> Unit,
        cancelled: () -> Boolean = { false },
    ): DownloadResult {
        val name = TelegramImport.parseName(input) ?: error(Lang.t("imp_bad_link"))
        val set = TelegramImport.fetchSet(token, name)
        val folder = "Telegram - " + StickerSaver.cleanName(set.title, name)
        var saved = 0
        var already = 0
        var failed = 0
        var wasCancelled = false

        val work = File(context.cacheDir, "tgdl_" + UUID.randomUUID()).apply { mkdirs() }
        try {
            for ((i, sticker) in set.stickers.withIndex()) {
                if (cancelled()) {
                    wasCancelled = true
                    break
                }
                progress(i + 1, set.stickers.size)
                val label = String.format(Locale.US, "%03d", i + 1)
                val extension = when (sticker.kind) {
                    "video" -> "webm"
                    "animated" -> "tgs"
                    else -> "webp"
                }
                val file = File(work, "$label.$extension")
                try {
                    TelegramImport.download(token, sticker.fileId, file)
                    var saveName = "$label.$extension"
                    var source = file

                    if (sticker.kind == "static" && asPng) {
                        val bitmap = BitmapFactory.decodeFile(file.path) ?: error("Could not read the sticker")
                        val png = File(work, "$label.png")
                        png.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        bitmap.recycle()
                        saveName = "$label.png"
                        source = png
                    } else if (sticker.kind == "animated") {
                        val webp = File(work, "$label.webp")
                        val converted = runCatching { TelegramImport.convertTgsSticker(file, webp) }.isSuccess &&
                            webp.exists() && webp.length() > 0
                        if (converted) {
                            saveName = "$label.webp"
                            source = webp
                        } else {
                            webp.delete()
                        }
                    }

                    if (StickerSaver.save(context, folder, saveName, source)) saved++ else already++
                } catch (e: TelegramNetworkException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                }
            }
        } finally {
            work.deleteRecursively()
        }
        return DownloadResult(saved, already, failed, folder, wasCancelled)
    }
}

// =====================================================================
//  WhatsApp: copy the stickers WhatsApp keeps on the phone
// =====================================================================

data class WaResult(val saved: Int, val already: Int, val skipped: Int, val cancelled: Boolean)

object WhatsAppDownload {
    private const val FOLDER = "WhatsApp"
    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    /** Where the folder picker should start (only a hint; the user can navigate elsewhere). */
    fun startHint(business: Boolean): Uri {
        val pkg = if (business) "com.whatsapp.w4b" else "com.whatsapp"
        val dir = if (business) "WhatsApp Business" else "WhatsApp"
        return DocumentsContract.buildDocumentUri(
            EXTERNAL_STORAGE, "primary:Android/media/$pkg/$dir/Media/$dir Stickers",
        )
    }

    private class Entry(val docId: String, val name: String, val isDir: Boolean)

    private fun children(context: Context, tree: Uri, parentId: String): List<Entry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val list = ArrayList<Entry>()
        context.contentResolver.query(
            uri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                list.add(
                    Entry(
                        c.getString(0),
                        c.getString(1) ?: "",
                        c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                    ),
                )
            }
        }
        return list
    }

    private fun collect(context: Context, tree: Uri, parentId: String, depth: Int, into: MutableList<Entry>) {
        if (depth > 4 || into.size > 5000) return
        for (e in children(context, tree, parentId)) {
            if (e.isDir) collect(context, tree, e.docId, depth + 1, into) else into.add(e)
        }
    }

    /** A WebP file starts with "RIFF", 4 size bytes, then "WEBP". */
    private fun isWebp(context: Context, doc: Uri): Boolean {
        val head = ByteArray(12)
        val read = context.contentResolver.openInputStream(doc)?.use { input ->
            var total = 0
            while (total < head.size) {
                val n = input.read(head, total, head.size - total)
                if (n < 0) break
                total += n
            }
            total
        } ?: 0
        return read == 12 &&
            String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
            String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP"
    }

    /** Result: saved / already saved / files skipped because they are not stickers. */
    fun run(context: Context, tree: Uri, progress: (Int, Int) -> Unit, cancelled: () -> Boolean = { false }): WaResult {
        val files = ArrayList<Entry>()
        collect(context, tree, DocumentsContract.getTreeDocumentId(tree), 0, files)
        var saved = 0
        var already = 0
        var skipped = 0
        var wasCancelled = false
        for ((i, e) in files.withIndex()) {
            if (cancelled()) {
                wasCancelled = true
                break
            }
            progress(i + 1, files.size)
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, e.docId)
            val ok = runCatching { isWebp(context, doc) }.getOrDefault(false)
            if (!ok) {
                skipped++
                continue
            }
            val name = if (e.name.lowercase(Locale.US).endsWith(".webp")) e.name
            else e.name.substringBeforeLast('.', e.name) + ".webp"
            val isNew = StickerSaver.save(context, FOLDER, StickerSaver.cleanName(name, "sticker.webp")) {
                context.contentResolver.openInputStream(doc) ?: throw IOException("Could not read the file")
            }
            if (isNew) saved++ else already++
        }
        return WaResult(saved, already, skipped, wasCancelled)
    }
}

// =====================================================================
//  The screen
// =====================================================================

@Composable
fun DownloadScreen(onBack: () -> Unit, initialLink: String = "", onSetupBot: () -> Unit = {}) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("telegram", Context.MODE_PRIVATE) }
    val token = remember { prefs.getString("token", "") ?: "" }
    var link by remember { mutableStateOf(initialLink) }
    var asPng by remember { mutableStateOf(false) }
    val running = DownloadState.running
    val gate = rememberSaveGate { DownloadState.message = Lang.t("dl_no_permission") }

    // Android 13+ asks before showing the progress notification. The download starts either way.
    var pendingStart by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        val action = pendingStart
        pendingStart = null
        action?.invoke()
    }
    fun withNotifications(start: () -> Unit) {
        val needsAsk = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsAsk) {
            pendingStart = start
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            start()
        }
    }

    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            // Keep access to the folder after this screen is gone (the service reads it in the background).
            runCatching {
                context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            gate { withNotifications { DownloadService.startWhatsApp(context, tree) } }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TextButton(onClick = onBack) { Text(Lang.t("back")) }
        Text(Lang.t("dl_stickers"), style = MaterialTheme.typography.headlineMedium)
        Text(Lang.t("dl_intro"))
        Text(Lang.t("dl_bg_hint"))

        if (running || DownloadState.message.isNotBlank()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(DownloadState.message, style = MaterialTheme.typography.bodyLarge)
                    if (running) {
                        OutlinedButton(onClick = {
                            DownloadState.cancelRequested = true
                            DownloadState.message = Lang.t("dl_cancelling")
                        }) { Text(Lang.t("cancel")) }
                    }
                }
            }
        }

        // ---- Telegram ----
        Text(Lang.t("dl_tg_title"), style = MaterialTheme.typography.titleLarge)
        Text(Lang.t("dl_tg_hint"))
        Text(Lang.t("tg_vpn_note"), color = MaterialTheme.colorScheme.error)
        if (token.isBlank()) {
            Text(Lang.t("imp_need_bot"))
            Button(onClick = onSetupBot) { Text(Lang.t("gs_setup_now")) }
        }
        OutlinedTextField(
            link, { link = it },
            label = { Text(Lang.t("imp_link")) },
            singleLine = true,
            textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Switch(asPng, { asPng = it })
            Spacer(Modifier.width(12.dp))
            Text(Lang.t("dl_png"))
        }
        Button(
            enabled = !running && token.isNotBlank() && link.isNotBlank(),
            onClick = {
                gate { withNotifications { DownloadService.startTelegram(context, link, asPng) } }
            },
        ) { Text(if (running) Lang.t("working") else Lang.t("dl_tg_go")) }

        HorizontalDivider()

        // ---- WhatsApp ----
        Text(Lang.t("dl_wa_title"), style = MaterialTheme.typography.titleLarge)
        Text(Lang.t("dl_wa_hint"))
        Button(enabled = !running, onClick = { treePicker.launch(WhatsAppDownload.startHint(false)) }) {
            Text(Lang.t("dl_wa_go"))
        }
        OutlinedButton(enabled = !running, onClick = { treePicker.launch(WhatsAppDownload.startHint(true)) }) {
            Text(Lang.t("dl_wab_go"))
        }

        HorizontalDivider()
        Text(Lang.t("dl_mine"))
    }
}
