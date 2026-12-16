package com.isygold.vitamincleaner

import android.app.Application
import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class CleanerViewModel(app: Application) : AndroidViewModel(app) {

    enum class Stage { Idle, Working, Saving, Done, AlreadyClean, NeedsFolder, Error }

    data class State(
        val inputUri: Uri? = null,
        val inputName: String? = null,
        val inputSize: Long? = null,
        val companionUri: Uri? = null,
        val companionName: String? = null,
        val stage: Stage = Stage.Idle,
        val processed: Long = 0L,
        val total: Long? = null,
        val result: VitaminCleaner.Result? = null,
        val savedUri: Uri? = null,
        val savedName: String? = null,
        val message: String? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var cancelRequested = false

    private var job: Job? = null
    private var lastPublish = 0L

    fun setInput(uri: Uri) {
        if (job?.isActive == true) return
        val resolver = getApplication<Application>().contentResolver
        var name: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        _state.value = State(
            inputUri = uri,
            inputName = name ?: uri.lastPathSegment ?: "game.vpk",
            inputSize = size,
        )
    }

    fun setCompanionFolder(uri: Uri) {
        if (job?.isActive == true) return
        val current = _state.value
        if (current.inputUri == null) return
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        val name = id?.substringAfterLast(':')?.takeIf { it.isNotBlank() }
            ?: "Selected folder"
        _state.value = current.copy(
            companionUri = uri,
            companionName = name,
            stage = Stage.Idle,
            message = null,
            error = null,
        )
        clean()
    }

    fun clean() {
        val snapshot = _state.value
        val uri = snapshot.inputUri ?: return
        if (job?.isActive == true) return

        cancelRequested = false
        lastPublish = 0L

        job = viewModelScope.launch {
            _state.value = snapshot.copy(
                stage = Stage.Working,
                processed = 0,
                total = snapshot.inputSize,
                result = null,
                savedUri = null,
                savedName = null,
                message = null,
                error = null,
            )

            val app = getApplication<Application>()
            val resolver = app.contentResolver
            val workDir = File(app.cacheDir, "clean").apply { mkdirs() }

            try {
                val companion = snapshot.companionUri?.let { treeUri ->
                    withContext(Dispatchers.IO) {
                        val files = listTree(resolver, treeUri)
                        val extra = files.sumOf { if (it.size > 0) it.size else 0L }
                        val base = snapshot.inputSize
                        if (base != null) {
                            _state.value = _state.value.copy(total = base * 2 + extra)
                        }
                        files
                    }
                } ?: emptyList()

                val outcome = withContext(Dispatchers.IO) {
                    resolver.openInputStream(uri)?.use { ins ->
                        VitaminCleaner.clean(
                            input = ins,
                            workDir = workDir,
                            onProgress = { done -> publishProgress(done) },
                            isCancelled = { cancelRequested },
                            companion = companion,
                        )
                    } ?: throw CleanerException("could not open the selected file")
                }

                when (outcome) {
                    is VitaminCleaner.Outcome.NeedsDataFolder -> {
                        val fname = snapshot.inputName ?: "This VPK"
                        _state.value = _state.value.copy(
                            stage = Stage.NeedsFolder,
                            processed = 0,
                            total = null,
                            message = "$fname is an installer-only VPK: it contains eboot.bin " +
                                "and sce_sys, with the Vitamin loader stub, but no game data " +
                                "or steroid.suprx. Select the companion folder next to it " +
                                "(usually <title-id>_ftp).",
                        )
                    }

                    is VitaminCleaner.Outcome.AlreadyClean -> {
                        _state.value = _state.value.copy(
                            stage = Stage.AlreadyClean,
                            message = "No Vitamin loader found. module_start is already 0x%08x."
                                .format(outcome.moduleStart),
                        )
                    }

                    is VitaminCleaner.Outcome.Cleaned -> {
                        _state.value = _state.value.copy(
                            stage = Stage.Saving,
                            result = outcome.result,
                        )
                        val name = outputName(snapshot.inputName)
                        val saved = withContext(Dispatchers.IO) {
                            saveToDownloads(resolver, outcome.result.file, name)
                        }
                        outcome.result.file.delete()
                        _state.value = _state.value.copy(
                            stage = Stage.Done,
                            savedUri = saved,
                            savedName = name,
                            processed = outcome.result.size,
                        )
                    }
                }
            } catch (e: CancelledException) {
                _state.value = _state.value.copy(
                    stage = Stage.Idle,
                    processed = 0,
                    message = "Cancelled.",
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    stage = Stage.Error,
                    error = e.message ?: e.javaClass.simpleName,
                )
            }
        }
    }

    fun cancel() {
        cancelRequested = true
    }

    fun reset() {
        if (job?.isActive == true) return
        _state.value = State()
    }

    private fun publishProgress(done: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPublish < 200) return
        lastPublish = now
        _state.value = _state.value.copy(processed = done)
    }

    private fun listTree(resolver: ContentResolver, treeUri: Uri): List<CompanionFile> {
        val out = ArrayList<CompanionFile>()
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )

        fun walk(parentId: String, prefix: String) {
            val childrenUri =
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            resolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (c.moveToNext()) {
                    val docId = c.getString(idCol) ?: continue
                    val name = c.getString(nameCol) ?: continue
                    val mime = c.getString(mimeCol)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(docId, "$prefix$name/")
                    } else {
                        val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else -1L
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out.add(
                            CompanionFile(
                                path = "$prefix$name",
                                size = size,
                                open = {
                                    resolver.openInputStream(docUri)
                                        ?: throw CleanerException(
                                            "could not open $name from the selected folder"
                                        )
                                },
                            )
                        )
                    }
                }
            } ?: throw CleanerException("could not read the selected folder")
        }

        walk(rootId, "")
        out.sortBy { it.path.lowercase() }
        return out
    }

    private fun outputName(input: String?): String {
        val raw = input ?: "game.vpk"
        val dot = raw.lastIndexOf('.')
        val base = if (dot > 0) raw.substring(0, dot) else raw
        return "$base-clean.vpk"
    }

    private fun saveToDownloads(
        resolver: ContentResolver,
        file: File,
        name: String,
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values)
            ?: throw CleanerException("could not create the output file in Downloads")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { ins -> ins.copyTo(out, 256 * 1024) }
            } ?: throw CleanerException("could not open the output file")
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return uri
    }
}
