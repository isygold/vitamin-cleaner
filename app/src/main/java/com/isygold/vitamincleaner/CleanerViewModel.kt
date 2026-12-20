package com.isygold.vitamincleaner

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun progressPercent(processed: Long, total: Long?): Int? {
    if (total == null || total <= 0) return null
    val done = processed.coerceAtLeast(0).toDouble()
    return ((done * 100.0) / total.toDouble()).toInt().coerceIn(0, 100)
}

class CleanerViewModel(app: Application) : AndroidViewModel(app) {

    enum class Stage { Idle, Working, Saving, ReadyToSave, Done, AlreadyClean, NeedsFolder, NeedsPassword, Error }

    data class State(
        val inputUri: Uri? = null,
        val inputName: String? = null,
        val inputSize: Long? = null,
        val companionUri: Uri? = null,
        val companionName: String? = null,
        val companionIsZip: Boolean = false,
        val stage: Stage = Stage.Idle,
        val processed: Long = 0L,
        val total: Long? = null,
        val result: VitaminCleaner.Result? = null,
        val suggestedName: String? = null,
        val savedUri: Uri? = null,
        val savedName: String? = null,
        val savedLocation: String? = null,
        val saveError: String? = null,
        val saveRequestId: Long = 0L,
        val message: String? = null,
        val error: String? = null,
        val passwordError: String? = null,
    )

    private class Prepared(
        val vpkFile: File,
        val vpkDisplayName: String,
        val companion: List<CompanionFile>,
        val copiedBytes: Long,
        private val closeables: List<Closeable>,
        private val tempFiles: List<File>,
    ) {
        fun release() {
            for (c in closeables) runCatching { c.close() }
            for (f in tempFiles) runCatching { f.delete() }
        }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            _state.collect { current ->
                CleaningNotifications.sync(getApplication(), current)
            }
        }
    }

    @Volatile
    private var cancelRequested = false

    private var job: Job? = null
    private var lastPublish = 0L
    private var password: String? = null
    private var pendingOutput: File? = null
    private var saveRequestCounter = 0L

    fun setInput(uri: Uri) {
        if (job?.isActive == true) return
        cleanupPendingOutput()
        password = null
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

    fun submitPassword(entered: String) {
        if (job?.isActive == true) return
        if (_state.value.inputUri == null) return
        password = entered
        clean()
    }

    fun setCompanionFolder(uri: Uri) = setCompanion(uri, isZip = false)

    fun setCompanionZip(uri: Uri) = setCompanion(uri, isZip = true)

    private fun setCompanion(uri: Uri, isZip: Boolean) {
        if (job?.isActive == true) return
        val current = _state.value
        if (current.inputUri == null) return
        val resolver = getApplication<Application>().contentResolver
        val name = if (isZip) {
            displayName(resolver, uri) ?: uri.lastPathSegment ?: "data.zip"
        } else {
            val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            id?.substringAfterLast(':')?.takeIf { it.isNotBlank() } ?: "Selected folder"
        }
        _state.value = current.copy(
            companionUri = uri,
            companionIsZip = isZip,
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
        cleanupPendingOutput()
        val selectedPassword = password

        cancelRequested = false
        lastPublish = 0L

        job = viewModelScope.launch {
            _state.value = snapshot.copy(
                stage = Stage.Working,
                processed = 0,
                total = null,
                result = null,
                suggestedName = null,
                savedUri = null,
                savedName = null,
                savedLocation = null,
                saveError = null,
                message = null,
                error = null,
                passwordError = null,
            )

            val app = getApplication<Application>()
            val resolver = app.contentResolver
            val workDir = File(app.cacheDir, "clean").apply { mkdirs() }
            var prepared: Prepared? = null
            try {
                val prep = withContext(Dispatchers.IO) {
                    prepareRelease(
                        resolver = resolver,
                        inputUri = uri,
                        inputName = snapshot.inputName,
                        companionUri = snapshot.companionUri,
                        companionIsZip = snapshot.companionIsZip,
                        password = selectedPassword,
                        workDir = workDir,
                        onProgress = { done -> publishProgress(done) },
                        isCancelled = { cancelRequested },
                    )
                }
                prepared = prep

                val companionBytes = prep.companion.sumOf { if (it.size > 0) it.size else 0L }
                val vpkBytes = prep.vpkFile.length()
                val base = prep.copiedBytes
                val passes = if (prep.companion.isEmpty()) 1L else 2L
                _state.value = _state.value.copy(
                    total = base + vpkBytes * passes + companionBytes,
                )

                val outcome = withContext(Dispatchers.IO) {
                    prep.vpkFile.inputStream().buffered(1 shl 20).use { ins ->
                        VitaminCleaner.clean(
                            input = ins,
                            workDir = workDir,
                            onProgress = { done -> publishProgress(base + done) },
                            isCancelled = { cancelRequested },
                            companion = prep.companion,
                        )
                    }
                }

                // Prepared inputs are no longer needed once cleaning finishes.
                prep.release()
                prepared = null

                when (outcome) {
                    is VitaminCleaner.Outcome.NeedsDataFolder -> {
                        val fname = prep.vpkDisplayName
                        _state.value = _state.value.copy(
                            stage = Stage.NeedsFolder,
                            processed = 0,
                            total = null,
                            message = "$fname is an installer-only VPK: it contains eboot.bin " +
                                "and sce_sys, with the Vitamin loader stub, but no game data " +
                                "or steroid.suprx. Select the companion folder or its zip next " +
                                "to it (usually <title-id>_ftp or <title-id>_ftp.zip).",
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
                        val name = outputName(prep.vpkDisplayName)
                        pendingOutput = outcome.result.file
                        _state.value = _state.value.copy(
                            stage = Stage.ReadyToSave,
                            result = outcome.result,
                            suggestedName = name,
                            savedUri = null,
                            savedName = null,
                            savedLocation = null,
                            saveError = null,
                            message = null,
                            saveRequestId = ++saveRequestCounter,
                            processed = outcome.result.size,
                        )
                    }
                }
            } catch (e: ZipPasswordRequiredException) {
                _state.value = _state.value.copy(
                    stage = Stage.NeedsPassword,
                    processed = 0,
                    total = null,
                    message = sentence(e.label) +
                        " is password protected. Enter its password to continue.",
                    passwordError = null,
                    error = null,
                )
            } catch (e: ZipWrongPasswordException) {
                _state.value = _state.value.copy(
                    stage = Stage.NeedsPassword,
                    processed = 0,
                    total = null,
                    message = sentence(e.label) +
                        " is password protected. Enter its password to continue.",
                    passwordError = sentence(e.message ?: "Incorrect password") +
                        ". Check it and try again.",
                    error = null,
                )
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
            } finally {
                prepared?.release()
            }
        }
    }

    fun cancel() {
        cancelRequested = true
    }

    fun reset() {
        if (job?.isActive == true) return
        cleanupPendingOutput()
        password = null
        _state.value = State()
    }

    fun requestSave() {
        if (job?.isActive == true) return
        val current = _state.value
        if (current.stage != Stage.ReadyToSave || current.result == null) return
        val pending = pendingOutput
        if (pending == null || !pending.isFile) {
            _state.value = current.copy(
                stage = Stage.Error,
                error = "The cleaned VPK is no longer available in the cache. Clean the source again.",
            )
            return
        }
        _state.value = current.copy(
            saveError = null,
            message = null,
            saveRequestId = ++saveRequestCounter,
        )
    }

    fun onSaveDestinationCancelled() {
        if (job?.isActive == true) return
        val current = _state.value
        if (current.stage == Stage.ReadyToSave) {
            _state.value = current.copy(
                saveError = null,
                message = "No save location selected. Choose a folder and filename when ready.",
            )
        }
    }

    fun saveTo(uri: Uri) {
        if (job?.isActive == true) return
        val snapshot = _state.value
        val pending = pendingOutput
        val result = snapshot.result
        if (snapshot.stage != Stage.ReadyToSave || pending == null || !pending.isFile || result == null) {
            _state.value = snapshot.copy(
                stage = Stage.Error,
                error = "The cleaned VPK is no longer available in the cache. Clean the source again.",
            )
            return
        }

        cancelRequested = false
        job = viewModelScope.launch {
            lastPublish = 0L
            _state.value = _state.value.copy(
                stage = Stage.Saving,
                processed = 0,
                total = pending.length().takeIf { it > 0 },
                message = null,
                saveError = null,
                error = null,
            )
            val resolver = getApplication<Application>().contentResolver
            try {
                val saved = withContext(Dispatchers.IO) {
                    writeToDocument(resolver, pending, uri) { done ->
                        publishProgress(done)
                    }
                }
                pending.delete()
                if (pendingOutput === pending) pendingOutput = null
                _state.value = _state.value.copy(
                    stage = Stage.Done,
                    savedUri = uri,
                    savedName = saved.name,
                    savedLocation = saved.location,
                    processed = result.size,
                    message = null,
                    saveError = null,
                )
            } catch (e: CancelledException) {
                _state.value = _state.value.copy(
                    stage = Stage.ReadyToSave,
                    message = "Save cancelled.",
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    stage = Stage.ReadyToSave,
                    saveError = "Could not save the cleaned VPK: " +
                        (e.message ?: e.javaClass.simpleName),
                )
            }
        }
    }

    private fun sentence(text: String): String =
        if (text.isEmpty()) text else text.substring(0, 1).uppercase() + text.substring(1)

    private fun prepareRelease(
        resolver: ContentResolver,
        inputUri: Uri,
        inputName: String?,
        companionUri: Uri?,
        companionIsZip: Boolean,
        password: String?,
        workDir: File,
        onProgress: (Long) -> Unit,
        isCancelled: () -> Boolean,
    ): Prepared {
        val closeables = ArrayList<Closeable>()
        val tempFiles = ArrayList<File>()
        try {
            // Copy the selected document locally so nested archives can be
            // inspected with random access.
            val source = File.createTempFile("input-", ".zip", workDir)
            tempFiles.add(source)
            var copied = 0L
            resolver.openInputStream(inputUri)?.use { ins ->
                source.outputStream().buffered(1 shl 16).use { out ->
                    copied = copyStream(ins, out, isCancelled) { done -> onProgress(done) }
                }
            } ?: throw CleanerException("could not open the selected file")
            onProgress(copied)

            val archive = ZipArchive(source, password, "the selected file")
            closeables.add(archive)
            archive.validatePassword()
            val items = ReleaseArchive.listItems(archive)
            val layout = ReleaseArchive.analyze(items.map { it.path })

            val vpkFile: File
            val vpkDisplayName: String
            var companion: List<CompanionFile> = emptyList()

            if (layout.direct) {
                if (archive.hasEncryptedEntries) {
                    val plain = File.createTempFile("decrypted-", ".vpk", workDir)
                    tempFiles.add(plain)
                    repackDecrypted(archive, plain, isCancelled)
                    vpkFile = plain
                } else {
                    vpkFile = source
                }
                vpkDisplayName = inputName ?: "game.vpk"
            } else {
                val nestedPath = layout.nestedVpk
                    ?: throw CleanerException("no eboot.bin or VPK found in the selected archive")
                val nestedItem = items.first { it.path == nestedPath }
                val nestedFile = File.createTempFile("nested-", ".vpk", workDir)
                tempFiles.add(nestedFile)
                archive.open(nestedItem.entry).use { ins ->
                    nestedFile.outputStream().buffered(1 shl 16).use { out ->
                        copyStream(ins, out, isCancelled)
                    }
                }
                vpkFile = nestedFile
                vpkDisplayName = nestedItem.path.substringAfterLast('/')

                val ftpZipPath = layout.ftpZip
                val ftpDirPrefix = layout.ftpDirPrefix
                val looseDirPrefix = layout.looseDirPrefix
                companion = when {
                    ftpZipPath != null -> {
                        val zipItem = items.first { it.path == ftpZipPath }
                        val companionZip = File.createTempFile("companion-", ".zip", workDir)
                        tempFiles.add(companionZip)
                        archive.open(zipItem.entry).use { ins ->
                            companionZip.outputStream().buffered(1 shl 16).use { out ->
                                copyStream(ins, out, isCancelled)
                            }
                        }
                        val cz = ZipArchive(
                            companionZip,
                            password,
                            "the embedded data zip",
                        )
                        closeables.add(cz)
                        cz.validatePassword()
                        companionsFromZip(cz)
                    }

                    ftpDirPrefix != null -> {
                        val pairs = ReleaseArchive.entriesUnder(items, ftpDirPrefix)
                        companionsFromItems(archive, pairs)
                    }

                    looseDirPrefix != null -> {
                        val pairs = ReleaseArchive.entriesUnder(items, looseDirPrefix)
                            .filter { (_, rel) ->
                                rel.startsWith("sce_module/") ||
                                    rel.startsWith("run/") ||
                                    rel.startsWith("sce_sys/")
                            }
                        companionsFromItems(archive, pairs)
                    }

                    else -> emptyList()
                }
            }

            if (companion.isEmpty() && companionUri != null) {
                companion = if (companionIsZip) {
                    val czFile = File.createTempFile("user-companion-", ".zip", workDir)
                    tempFiles.add(czFile)
                    resolver.openInputStream(companionUri)?.use { ins ->
                        czFile.outputStream().buffered(1 shl 16).use { out ->
                            copyStream(ins, out, isCancelled)
                        }
                    } ?: throw CleanerException("could not open the selected zip")
                    val cz = ZipArchive(czFile, password, "the selected data zip")
                    closeables.add(cz)
                    cz.validatePassword()
                    companionsFromZip(cz)
                } else {
                    val files = listTree(resolver, companionUri)
                    if (files.isEmpty()) {
                        throw CleanerException("the selected folder is empty")
                    }
                    files
                }
            }

            return Prepared(
                vpkFile = vpkFile,
                vpkDisplayName = vpkDisplayName,
                companion = companion,
                copiedBytes = copied,
                closeables = closeables,
                tempFiles = tempFiles,
            )
        } catch (e: Exception) {
            for (c in closeables) runCatching { c.close() }
            for (f in tempFiles) runCatching { f.delete() }
            throw e
        }
    }

    private fun companionsFromItems(
        zip: ZipArchive,
        pairs: List<Pair<ReleaseArchive.Item, String>>,
    ): List<CompanionFile> = pairs.map { (item, rel) ->
        val entry = item.entry
        CompanionFile(
            path = rel,
            size = entry.uncompressedSize,
            open = { zip.open(entry) },
        )
    }

    private fun companionsFromZip(cz: ZipArchive): List<CompanionFile> =
        companionsFromItems(cz, ReleaseArchive.companionEntries(cz))

    private fun repackDecrypted(
        archive: ZipArchive,
        outFile: File,
        isCancelled: () -> Boolean,
    ) {
        ZipOutputStream(outFile.outputStream().buffered(1 shl 16)).use { zos ->
            for (entry in archive.entries) {
                if (entry.isDirectory) continue
                if (isCancelled()) throw CancelledException()
                zos.putNextEntry(ZipEntry(entry.name))
                archive.open(entry).use { ins ->
                    copyStream(ins, zos, isCancelled)
                }
                zos.closeEntry()
            }
        }
    }

    private fun copyStream(
        ins: InputStream,
        out: OutputStream,
        isCancelled: () -> Boolean,
        onProgress: ((Long) -> Unit)? = null,
    ): Long {
        val buf = ByteArray(256 * 1024)
        var copied = 0L
        while (true) {
            if (isCancelled()) throw CancelledException()
            val n = ins.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            copied += n
            onProgress?.invoke(copied)
        }
        return copied
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? {
        var name: String? = null
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                }
            }
        }
        return name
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
        val raw = (input ?: "game.vpk")
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { "game.vpk" }
        val dot = raw.lastIndexOf('.')
        val base = (if (dot > 0) raw.substring(0, dot) else raw).ifBlank { "game" }
        return "$base-clean.vpk"
    }

    private data class SavedDocument(
        val name: String,
        val location: String?,
    )

    private fun writeToDocument(
        resolver: ContentResolver,
        file: File,
        uri: Uri,
        onProgress: (Long) -> Unit,
    ): SavedDocument {
        resolver.openOutputStream(uri, "w")?.use { out ->
            file.inputStream().buffered(1 shl 20).use { ins ->
                copyStream(ins, out, isCancelled = { false }, onProgress = onProgress)
            }
        } ?: throw CleanerException("could not open the selected save location")

        val name = displayName(resolver, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "cleaned.vpk"
        return SavedDocument(name = name, location = documentPath(uri))
    }

    private fun documentPath(uri: Uri): String? {
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        val path = when {
            id.startsWith("primary:") -> id.removePrefix("primary:")
            id.startsWith("raw:") -> id.removePrefix("raw:")
            id.contains(':') && !id.startsWith("msf:") -> id.replaceFirst(':', '/')
            else -> return null
        }
        return path.trimStart('/').takeIf { it.isNotBlank() }
    }

    private fun cleanupPendingOutput() {
        pendingOutput?.delete()
        pendingOutput = null
    }
}
