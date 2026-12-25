package com.example.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.example.domain.model.SafFileEntry
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.repository.SafGrantRepository
import com.example.domain.tool.ToolHandler
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Manages persisted SAF directory grants cleanly (zero MANAGE_EXTERNAL_STORAGE).
 */
class AndroidSafGrantRepository(
    private val context: Context
) : SafGrantRepository {

    override fun getPersistedTreeUris(): List<String> {
        return runCatching {
            context.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri.toString() }
        }.getOrDefault(emptyList())
    }

    override fun persistTreeUri(uriString: String) {
        persistTreeUriWithResult(uriString)
    }

    override fun persistTreeUriWithResult(uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val rwOk = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, rwFlags)
            true
        }.getOrDefault(false)
        if (!rwOk) {
            // Some document providers only grant read-only access.
            val roOk = runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            }.getOrDefault(false)
            if (!roOk) return false
        }
        return getPersistedTreeUris().contains(uriString)
    }

    override fun revokeTreeUri(uriString: String) {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            context.contentResolver.releasePersistableUriPermission(uri, flags)
        }
    }

    override fun hasValidGrant(): Boolean = getPersistedTreeUris().isNotEmpty()

    override fun isGrantWritable(uriString: String): Boolean {
        return runCatching {
            context.contentResolver.persistedUriPermissions.any {
                it.uri.toString() == uriString && it.isReadPermission && it.isWritePermission
            }
        }.getOrDefault(false)
    }

    override fun getReadableFolderName(uriString: String): String {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return "Selected Folder"
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        if (!docId.isNullOrBlank()) {
            val clean = docId.substringAfter(':', docId).substringAfterLast('/')
            if (clean.isNotBlank()) return clean
        }
        val decoded = runCatching { Uri.decode(uriString) }.getOrDefault(uriString)
        return decoded.substringAfter("/tree/", decoded)
            .substringAfter(':', decoded)
            .substringAfterLast('/')
            .ifBlank { "Selected Folder" }
    }

    override fun getGrantStatusSummary(uriString: String?): String {
        if (uriString.isNullOrBlank()) return "Not Granted"
        val persisted = runCatching {
            context.contentResolver.persistedUriPermissions.firstOrNull { it.uri.toString() == uriString }
        }.getOrNull() ?: return "Revoked / Invalid"
        return when {
            persisted.isReadPermission && persisted.isWritePermission -> "Granted (Read/Write)"
            persisted.isReadPermission -> "Granted (Read-only)"
            else -> "Revoked / Invalid"
        }
    }
}

/**
 * Real Storage Access Framework file operations backed by DocumentsContract + ContentResolver.
 */
class SafFileManagementTool(
    private val context: Context,
    private val safGrantRepository: SafGrantRepository
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "File Management (SAF)",
        category = ToolCategory.FILE_MANAGEMENT,
        description = "Browses, reads, searches, creates, renames, copies, exports, and deletes (with confirmation) files inside user-selected Storage Access Framework folders.",
        status = ToolImplementationStatus.REQUIRES_SETUP,
        requiredPermissionIds = listOf("file_access"),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.MODERATE,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "File operation",
                required = true,
                enumValues = SUPPORTED_ACTIONS,
                defaultValue = "list"
            ),
            ToolParameter(
                name = "tree_uri",
                type = ToolParameterType.STRING,
                description = "Optional granted SAF tree URI (defaults to first granted folder)",
                required = false
            ),
            ToolParameter(
                name = "name",
                type = ToolParameterType.STRING,
                description = "Target file or folder name",
                required = false
            ),
            ToolParameter(
                name = "new_name",
                type = ToolParameterType.STRING,
                description = "New name for rename/copy operations",
                required = false
            ),
            ToolParameter(
                name = "content",
                type = ToolParameterType.STRING,
                description = "Text content for create_text or export",
                required = false
            )
        ),
        limitationNote = "Operates only within folders you explicitly grant via SAF. Files are never sent to an AI provider automatically."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val action = parameters["action"]?.trim()?.lowercase().orEmpty()
        val treeUriStr = parameters["tree_uri"]?.trim().takeUnless { it.isNullOrEmpty() }
            ?: safGrantRepository.getPersistedTreeUris().firstOrNull()
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "No working folder selected yet.",
                errorType = ToolErrorType.PERMISSION_DENIED,
                errorMessage = "Tap Select Working Folder in Tools, Settings, or Permissions to grant scoped SAF access.",
                requiresUserAction = true
            )

        val treeUri = runCatching { Uri.parse(treeUriStr) }.getOrNull()
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Invalid SAF tree URI.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Malformed URI."
            )

        if (!safGrantRepository.getPersistedTreeUris().contains(treeUriStr)) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "SAF folder permission was revoked or not granted.",
                errorType = ToolErrorType.PERMISSION_DENIED,
                errorMessage = "Re-select your working folder in Tools, Settings, or Permissions.",
                requiresUserAction = true
            )
        }

        return runCatching {
            when (action) {
                "list" -> listEntries(treeUri)
                "find_duplicates" -> findDuplicateCandidates(treeUri)
                "search" -> searchEntries(treeUri, parameters["name"].orEmpty())
                "metadata" -> fileMetadata(treeUri, parameters["name"].orEmpty())
                "read_text" -> readTextFile(treeUri, parameters["name"].orEmpty())
                "write_text" -> writeOrUpdateTextFile(
                    treeUri,
                    parameters["name"].orEmpty(),
                    parameters["content"].orEmpty()
                )
                "create_folder" -> createFolder(treeUri, parameters["name"].orEmpty())
                "create_text", "export" -> createTextFile(
                    treeUri,
                    parameters["name"].orEmpty(),
                    parameters["content"].orEmpty()
                )
                "rename" -> renameEntry(treeUri, parameters["name"].orEmpty(), parameters["new_name"].orEmpty())
                "copy" -> copyTextFile(treeUri, parameters["name"].orEmpty(), parameters["new_name"].orEmpty())
                "delete" -> {
                    if (!context.userConfirmed) {
                        ToolResult(
                            toolId = definition.id,
                            success = false,
                            summary = "Deleting files requires explicit user confirmation.",
                            errorType = ToolErrorType.CONFIRMATION_REQUIRED,
                            errorMessage = "Confirm deletion before running.",
                            requiresUserAction = true
                        )
                    } else {
                        deleteEntry(treeUri, parameters["name"].orEmpty())
                    }
                }
                else -> ToolResult(
                    toolId = definition.id,
                    success = false,
                    summary = "Unsupported file action: \"$action\".",
                    errorType = ToolErrorType.INVALID_ARGUMENTS,
                    errorMessage = "Supported: ${SUPPORTED_ACTIONS.joinToString(", ")}"
                )
            }
        }.getOrElse { err ->
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "SAF file operation failed.",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = err.message ?: "DocumentsContract error."
            )
        }
    }

    private fun queryChildren(treeUri: Uri): List<SafFileEntry> {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val results = mutableListOf<SafFileEntry>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: id
                val mime = cursor.getString(2) ?: "application/octet-stream"
                val size = if (cursor.isNull(3)) null else cursor.getLong(3)
                val modified = if (cursor.isNull(4)) null else cursor.getLong(4)
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                results.add(
                    SafFileEntry(
                        uri = docUri.toString(),
                        name = name,
                        mimeType = mime,
                        isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        sizeBytes = size,
                        lastModified = modified
                    )
                )
            }
        }
        return results.sortedWith(compareByDescending<SafFileEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    private fun findByName(treeUri: Uri, name: String): SafFileEntry? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        return queryChildren(treeUri).firstOrNull { it.name.equals(clean, ignoreCase = true) }
    }

    private fun listEntries(treeUri: Uri): ToolResult {
        val entries = queryChildren(treeUri)
        val filesOnly = entries.filter { !it.isDirectory }
        val totalSize = filesOnly.sumOf { (it.sizeBytes ?: 0L).coerceAtLeast(0L) }
        val largest = filesOnly
            .sortedByDescending { it.sizeBytes ?: 0L }
            .take(5)
            .joinToString(", ") { "${it.name} (${it.sizeBytes ?: -1} B)" }
        val data = entries.take(25).associate {
            it.name to if (it.isDirectory) "folder" else "${it.mimeType} (${it.sizeBytes ?: -1} B)"
        } + mapOf(
            "total_count" to entries.size.toString(),
            "file_count" to filesOnly.size.toString(),
            "total_size_bytes" to totalSize.toString(),
            "largest_files" to largest.ifBlank { "none" }
        )
        return ToolResult(
            toolId = definition.id,
            success = true,
            summary = if (entries.isEmpty()) "Granted folder is empty."
            else "Listed ${entries.size} item(s) ($totalSize B across ${filesOnly.size} file(s)): ${entries.take(6).joinToString(", ") { it.name }}",
            data = data
        )
    }

    private fun findDuplicateCandidates(treeUri: Uri): ToolResult {
        val files = queryChildren(treeUri).filter { !it.isDirectory }
        if (files.isEmpty()) {
            return ToolResult(
                toolId = definition.id,
                success = true,
                summary = "No files found in granted folder to check for duplicates.",
                data = mapOf("duplicate_groups" to "0", "scanned_files" to "0")
            )
        }
        val normalizedGroups = files.groupBy { entry ->
            val stem = entry.name.substringBeforeLast('.')
                .lowercase()
                .replace(Regex("""(\s*\(\d+\)|\s*copy|\s*-\s*copy)$"""), "")
                .trim()
            val sizeKey = entry.sizeBytes?.toString() ?: "unknown"
            "$stem|$sizeKey"
        }.filterValues { it.size > 1 }

        val data = normalizedGroups.entries.take(15).associate { (_, group) ->
            group.first().name to group.joinToString(", ") { "${it.name} (${it.sizeBytes ?: -1} B)" }
        } + mapOf(
            "duplicate_groups" to normalizedGroups.size.toString(),
            "scanned_files" to files.size.toString()
        )
        return ToolResult(
            toolId = definition.id,
            success = true,
            summary = if (normalizedGroups.isEmpty()) {
                "Scanned ${files.size} file(s); no obvious duplicate filename+size groups detected."
            } else {
                "Found ${normalizedGroups.size} candidate duplicate group(s) across ${files.size} file(s) (read-only check; nothing deleted)."
            },
            data = data
        )
    }

    private fun searchEntries(treeUri: Uri, query: String): ToolResult {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Search query name is required.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Provide name substring."
            )
        }
        val matches = queryChildren(treeUri).filter { it.name.contains(clean, ignoreCase = true) }
        return ToolResult(
            toolId = definition.id,
            success = true,
            summary = "Found ${matches.size} item(s) matching \"$clean\".",
            data = matches.take(20).associate { it.name to it.mimeType }
        )
    }

    private fun fileMetadata(treeUri: Uri, name: String): ToolResult {
        val entry = findByName(treeUri, name)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "File \"$name\" not found.",
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "Check filename in the granted folder."
            )
        return ToolResult(
            toolId = definition.id,
            success = true,
            summary = "${entry.name} • ${entry.mimeType} • ${entry.sizeBytes?.let { "$it B" } ?: "size unknown"}",
            data = mapOf(
                "name" to entry.name,
                "mime_type" to entry.mimeType,
                "is_directory" to entry.isDirectory.toString(),
                "size_bytes" to (entry.sizeBytes?.toString() ?: "Unavailable"),
                "last_modified" to (entry.lastModified?.toString() ?: "Unavailable")
            )
        )
    }

    private fun readTextFile(treeUri: Uri, name: String): ToolResult {
        val entry = findByName(treeUri, name)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "File \"$name\" not found.",
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "File missing."
            )
        if (entry.isDirectory) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "\"$name\" is a folder, not a text file.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Select a text file."
            )
        }
        val textAllowed = entry.mimeType.startsWith("text/") ||
            entry.name.endsWith(".txt", true) ||
            entry.name.endsWith(".md", true) ||
            entry.name.endsWith(".json", true) ||
            entry.name.endsWith(".csv", true)
        if (!textAllowed) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Unsupported file type (${entry.mimeType}) for text reading.",
                errorType = ToolErrorType.UNSUPPORTED_OPERATION,
                errorMessage = "Only text/plain, markdown, JSON, and CSV files can be read."
            )
        }
        val text = readFullTextStream(Uri.parse(entry.uri), MAX_READ_CHARS)
        val truncated = text.length > 1500
        return ToolResult(
            toolId = definition.id,
            success = true,
            summary = "Read ${text.length} char(s) from ${entry.name}${if (truncated) " (preview capped at 1500 chars)" else ""}.",
            data = mapOf(
                "name" to entry.name,
                "char_count" to text.length.toString(),
                "truncated" to truncated.toString(),
                "preview" to text.take(1500),
                "content" to text.take(1500)
            )
        )
    }

    private fun readFullTextStream(docUri: Uri, maxChars: Int): String {
        return context.contentResolver.openInputStream(docUri)?.use { stream ->
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(4096)
                while (sb.length < maxChars) {
                    val toRead = minOf(buf.size, maxChars - sb.length)
                    val read = reader.read(buf, 0, toRead)
                    if (read <= 0) break
                    sb.append(buf, 0, read)
                }
                sb.toString()
            }
        } ?: throw IllegalStateException("Could not open input stream for document.")
    }

    private fun verifyWrittenTextContent(docUri: Uri, expectedContent: String, expectedBytes: Int): Triple<Boolean, Int, String?> {
        return runCatching {
            val readBack = readFullTextStream(docUri, expectedContent.length + 1024)
            val actualBytes = readBack.toByteArray(Charsets.UTF_8).size
            Triple(readBack == expectedContent && actualBytes == expectedBytes, actualBytes, readBack.take(400))
        }.getOrElse {
            Triple(false, -1, null)
        }
    }

    private fun isSupportedTextEntry(entry: SafFileEntry): Boolean =
        entry.mimeType.startsWith("text/") ||
            entry.name.endsWith(".txt", true) ||
            entry.name.endsWith(".md", true) ||
            entry.name.endsWith(".json", true) ||
            entry.name.endsWith(".csv", true)

    private fun createFolder(treeUri: Uri, name: String): ToolResult {
        val clean = sanitizeName(name)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Invalid folder name.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Avoid path separators."
            )
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val created = DocumentsContract.createDocument(
            context.contentResolver,
            parentDocUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            clean
        ) ?: return ToolResult(
            toolId = definition.id,
            success = false,
            summary = "Failed to create folder \"$clean\".",
            errorType = ToolErrorType.EXECUTION_FAILED,
            errorMessage = "DocumentsContract returned null."
        )
        return ToolResult(
            toolId = definition.id,
            success = true,
            summary = "Created folder \"$clean\".",
            data = mapOf("name" to clean, "uri" to created.toString())
        )
    }

    private fun createTextFile(treeUri: Uri, name: String, content: String): ToolResult {
        val clean = sanitizeName(name)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Invalid file name.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Provide a simple filename without slashes."
            )
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val mime = when {
            clean.endsWith(".md", true) -> "text/markdown"
            clean.endsWith(".json", true) -> "application/json"
            clean.endsWith(".csv", true) -> "text/csv"
            else -> "text/plain"
        }
        val created = DocumentsContract.createDocument(context.contentResolver, parentDocUri, mime, clean)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Failed to create file \"$clean\".",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "DocumentsContract returned null. Check if folder is read-only."
            )
        val bytes = content.toByteArray(Charsets.UTF_8)
        val outStream = context.contentResolver.openOutputStream(created, "wt")
            ?: context.contentResolver.openOutputStream(created)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Created \"$clean\" placeholder, but could not open it for writing.",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "openOutputStream returned null. Folder may be read-only.",
                data = mapOf("name" to clean, "uri" to created.toString(), "verified" to "false")
            )
        outStream.use { it.write(bytes); it.flush() }
        val (verified, actualBytes, preview) = verifyWrittenTextContent(created, content, bytes.size)
        val data = buildMap {
            put("name", clean)
            put("uri", created.toString())
            put("bytes_written", bytes.size.toString())
            if (actualBytes >= 0) put("verified_bytes", actualBytes.toString())
            put("verified", verified.toString())
            if (!preview.isNullOrEmpty()) put("content_preview", preview)
        }
        return if (verified) {
            ToolResult(
                toolId = definition.id,
                success = true,
                summary = "Saved \"$clean\" (${bytes.size} B) — content verified on disk.",
                data = data
            )
        } else {
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Wrote \"$clean\" (${bytes.size} B), but readback verification failed (read $actualBytes B).",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "Content readback did not match written bytes.",
                data = data
            )
        }
    }

    private fun writeOrUpdateTextFile(treeUri: Uri, name: String, content: String): ToolResult {
        val clean = sanitizeName(name)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Invalid file name.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Provide a simple filename without slashes."
            )
        val existing = findByName(treeUri, clean) ?: return createTextFile(treeUri, clean, content)
        if (existing.isDirectory) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "\"$clean\" is a folder, not a text file.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Select a text file."
            )
        }
        val docUri = Uri.parse(existing.uri)
        val bytes = content.toByteArray(Charsets.UTF_8)
        val outStream = context.contentResolver.openOutputStream(docUri, "wt")
            ?: context.contentResolver.openOutputStream(docUri)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Could not open \"$clean\" for writing.",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "openOutputStream returned null. Grant may be read-only.",
                data = mapOf("name" to clean, "verified" to "false")
            )
        outStream.use { it.write(bytes); it.flush() }
        val (verified, actualBytes, preview) = verifyWrittenTextContent(docUri, content, bytes.size)
        val data = buildMap {
            put("name", clean)
            put("uri", existing.uri)
            put("bytes_written", bytes.size.toString())
            if (actualBytes >= 0) put("verified_bytes", actualBytes.toString())
            put("verified", verified.toString())
            if (!preview.isNullOrEmpty()) put("content_preview", preview)
        }
        return if (verified) {
            ToolResult(
                toolId = definition.id,
                success = true,
                summary = "Updated \"$clean\" (${bytes.size} B) — content verified on disk.",
                data = data
            )
        } else {
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Updated \"$clean\" (${bytes.size} B), but readback verification failed (read $actualBytes B).",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "Content readback did not match written bytes.",
                data = data
            )
        }
    }

    private fun renameEntry(treeUri: Uri, name: String, newName: String): ToolResult {
        val entry = findByName(treeUri, name)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "\"$name\" not found.",
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "Entry missing."
            )
        val cleanNew = sanitizeName(newName)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Invalid new_name.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Provide a valid filename."
            )
        val renamed = DocumentsContract.renameDocument(context.contentResolver, Uri.parse(entry.uri), cleanNew)
        return if (renamed != null) {
            val verified = runCatching { findByName(treeUri, cleanNew) != null }.getOrDefault(false)
            ToolResult(
                toolId = definition.id,
                success = true,
                summary = "Renamed \"$name\" to \"$cleanNew\"${if (verified) " — verified" else ""}.",
                data = mapOf("old_name" to name, "new_name" to cleanNew, "verified" to verified.toString())
            )
        } else {
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Could not rename \"$name\".",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "Provider denied rename."
            )
        }
    }

    private fun copyTextFile(treeUri: Uri, name: String, newName: String): ToolResult {
        val entry = findByName(treeUri, name)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "File \"$name\" not found.",
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "File missing."
            )
        if (entry.isDirectory) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "\"$name\" is a folder, not a text file.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Select a text file."
            )
        }
        if (!isSupportedTextEntry(entry)) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Unsupported file type (${entry.mimeType}) for text copying.",
                errorType = ToolErrorType.UNSUPPORTED_OPERATION,
                errorMessage = "Only text/plain, markdown, JSON, and CSV files can be copied safely."
            )
        }
        // Read full file (up to 512 KB) instead of the 1500-char UI preview to prevent truncation.
        val fullText = readFullTextStream(Uri.parse(entry.uri), MAX_COPY_CHARS)
        val copyName = newName.trim().ifEmpty { "copy_of_$name" }
        return createTextFile(treeUri, copyName, fullText)
    }

    private fun deleteEntry(treeUri: Uri, name: String): ToolResult {
        val entry = findByName(treeUri, name)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "\"$name\" not found.",
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "Entry missing."
            )
        val deleted = DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(entry.uri))
        return if (deleted) {
            val verifiedGone = runCatching { findByName(treeUri, name) == null }.getOrDefault(false)
            ToolResult(
                toolId = definition.id,
                success = true,
                summary = "Deleted \"$name\"${if (verifiedGone) " — verified" else ""}.",
                data = mapOf("deleted" to name, "verified" to verifiedGone.toString())
            )
        } else {
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Provider could not delete \"$name\".",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "deleteDocument returned false."
            )
        }
    }

    companion object {
        const val TOOL_ID = "file_management"
        private const val MAX_READ_CHARS = 8192
        private const val MAX_COPY_CHARS = 512 * 1024
        val SUPPORTED_ACTIONS = listOf(
            "list", "find_duplicates", "search", "metadata", "read_text", "write_text",
            "create_folder", "create_text", "export",
            "rename", "copy", "delete"
        )

        fun sanitizeName(raw: String): String? {
            val clean = raw.trim()
            if (clean.isEmpty() || clean == "." || clean == "..") return null
            if (clean.contains("/") || clean.contains("\\")) return null
            return clean
        }
    }
}
