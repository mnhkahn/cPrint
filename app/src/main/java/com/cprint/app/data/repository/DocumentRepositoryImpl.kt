package com.cprint.app.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.cprint.app.data.local.RecentDocumentDao
import com.cprint.app.docrender.DocxToPdf
import com.cprint.app.docrender.WordFormatSupport
import com.cprint.app.data.model.entity.RecentDocumentEntity
import com.cprint.app.domain.model.RecentDocument
import com.cprint.app.domain.repository.DocumentInfo
import com.cprint.app.domain.repository.DocumentRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Date
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Implementation of DocumentRepository
 */
@Singleton
class DocumentRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val recentDocumentDao: RecentDocumentDao
) : DocumentRepository {

    private val supportedMimeTypes = setOf(
        "application/pdf",
        "image/jpeg",
        "image/jpg",
        "image/png",
        "image/gif",
        "image/bmp",
        "image/webp"
    ) + WordFormatSupport.SUPPORTED_MIME_TYPES

    override fun getRecentDocuments(): Flow<List<RecentDocument>> {
        return recentDocumentDao.getAllDocuments().map { entities ->
            entities.map { it.toDomainModel() }
        }
    }

    override fun getRecentDocuments(limit: Int): Flow<List<RecentDocument>> {
        return recentDocumentDao.getRecentDocuments(limit).map { entities ->
            entities.map { it.toDomainModel() }
        }
    }

    override suspend fun getDocumentById(documentId: String): RecentDocument? {
        return recentDocumentDao.getDocumentById(documentId)?.toDomainModel()
    }

    override suspend fun getDocumentByUri(uri: String): RecentDocument? {
        return recentDocumentDao.getDocumentByUri(uri)?.toDomainModel()
    }

    override suspend fun addRecentDocument(document: RecentDocument): Result<Unit> {
        return try {
            recentDocumentDao.insertDocument(RecentDocumentEntity.fromDomainModel(document))
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun openDocument(uri: Uri): Result<RecentDocument> = withContext(Dispatchers.IO) {
        try {
            val store = ImportedDocumentStore(context)
            val existing = recentDocumentDao.getDocumentByUri(uri.toString())
            if (store.isImported(uri)) {
                // Validate even existing records, so missing files have a recovery UI.
                checkNotNull(context.contentResolver.openFileDescriptor(uri, "r")) { "文件不存在，请重新选择" }.close()
                val saved = checkNotNull(existing) { "文档记录不存在，请重新选择文件" }
                recentDocumentDao.updateAccessTime(saved.id, Date().time)
                return@withContext Result.success(saved.toDomainModel())
            }
            val info = getDocumentInfo(uri).getOrThrow()
            var savedUri: Uri
            var type = info.type
            // Word-series documents (.docx/.doc/.docm/.dotx/.rtf/.odt) are converted
            // to PDF once at import and stored durably in ImportedDocumentStore so
            // viewing, page ranges, recent reopening, and USB printing all share one pipeline.
            if (isWordDocument(info.name, type)) {
                val pdfBytes = convertWordToPdfBytes(uri, info.name)
                savedUri = store.importBytes(uri, pdfBytes)
                type = "application/pdf"
            } else {
                savedUri = if (store.hasPersistentReadAccess(uri)) uri else store.import(uri)
            }
            val previous = existing ?: recentDocumentDao.getDocumentByUri(savedUri.toString())
            val pages = if (type == "application/pdf") getPdfPageCount(savedUri).getOrThrow() else 1
            val document = RecentDocumentEntity(
                id = previous?.id ?: UUID.randomUUID().toString(),
                name = info.name,
                uri = savedUri.toString(),
                type = type,
                size = context.contentResolver.openFileDescriptor(savedUri, "r")!!.use { it.statSize },
                pageCount = pages,
                thumbnailUri = previous?.thumbnailUri,
                lastOpenedAt = Date(),
                openCount = (previous?.openCount ?: 0) + 1
            )
            recentDocumentDao.insertDocument(document)
            Result.success(document.toDomainModel())
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private fun isWordDocument(name: String, type: String): Boolean =
        WordFormatSupport.isWordDocument(name, type)

    private fun convertWordToPdfBytes(source: Uri, name: String): ByteArray {
        val stream = if (source.scheme == "file") {
            val path = source.path ?: throw IllegalStateException("无法读取 Word 文档路径")
            File(path).inputStream()
        } else {
            context.contentResolver.openInputStream(source)
                ?: throw IllegalStateException("无法读取 Word 文档")
        }
        return stream.use { input ->
            DocxToPdf.convert(input, fileName = name)
        }
    }

    override suspend fun getDocumentInfo(uri: Uri): Result<DocumentInfo> {
        return withContext(Dispatchers.IO) {
            try {
                if (uri.scheme == "file") {
                    val path = uri.path ?: return@withContext Result.failure(IllegalArgumentException("无效的文件路径"))
                    val file = File(path)
                    if (!file.exists()) {
                        return@withContext Result.failure(java.io.FileNotFoundException("找不到文件：${file.name}"))
                    }
                    val type = inferMimeType(file.name, null)
                    return@withContext Result.success(
                        DocumentInfo(
                            name = file.name,
                            uri = uri.toString(),
                            type = type,
                            size = file.length()
                        )
                    )
                }

                val cursor = context.contentResolver.query(uri, null, null, null, null)
                cursor?.use {
                    if (it.moveToFirst()) {
                        val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = it.getColumnIndex(android.provider.OpenableColumns.SIZE)

                        val rawName = if (nameIndex >= 0) it.getString(nameIndex) else null
                        val name = rawName?.takeIf { n -> n.isNotBlank() }
                            ?: uri.lastPathSegment?.substringAfterLast('/')
                            ?: "Unknown"
                        val size = if (sizeIndex >= 0) it.getLong(sizeIndex) else 0L
                        val rawType = context.contentResolver.getType(uri)
                        val type = if (rawType == null || rawType == "application/octet-stream") {
                            inferMimeType(name, rawType)
                        } else {
                            rawType
                        }

                        Result.success(
                            DocumentInfo(
                                name = name,
                                uri = uri.toString(),
                                type = type,
                                size = size
                            )
                        )
                    } else {
                        Result.failure(IllegalArgumentException("Cannot read document info"))
                    }
                } ?: run {
                    val fallbackName = uri.lastPathSegment?.substringAfterLast('/') ?: "Unknown"
                    val rawType = context.contentResolver.getType(uri)
                    val type = inferMimeType(fallbackName, rawType)
                    Result.success(
                        DocumentInfo(
                            name = fallbackName,
                            uri = uri.toString(),
                            type = type,
                            size = 0L
                        )
                    )
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    private fun inferMimeType(fileName: String?, fallbackMime: String?): String {
        if (WordFormatSupport.isWordExtension(fileName)) {
            return WordFormatSupport.canonicalMimeType(fileName, fallbackMime)
        }
        return when (WordFormatSupport.extensionOf(fileName)) {
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "webp" -> "image/webp"
            else -> fallbackMime ?: "application/octet-stream"
        }
    }

    override suspend fun getPdfPageCount(uri: Uri): Result<Int> {
        return withContext(Dispatchers.IO) {
            try {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: return@withContext Result.failure(IllegalArgumentException("Cannot open PDF"))

                pfd.use {
                    val renderer = PdfRenderer(it)
                    val pageCount = renderer.pageCount
                    renderer.close()
                    Result.success(pageCount)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun generateThumbnail(uri: Uri, pageNumber: Int): Result<String> {
        return withContext(Dispatchers.IO) {
            try {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: return@withContext Result.failure(IllegalArgumentException("Cannot open document"))

                pfd.use { descriptor ->
                    val renderer = PdfRenderer(descriptor)
                    val page = renderer.openPage(pageNumber.coerceIn(0, renderer.pageCount - 1))

                    val bitmap = Bitmap.createBitmap(
                        page.width,
                        page.height,
                        Bitmap.Config.ARGB_8888
                    )

                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    page.close()
                    renderer.close()

                    // Save thumbnail
                    val thumbnailFile = File(context.cacheDir, "thumbnails/${UUID.randomUUID()}.png")
                    thumbnailFile.parentFile?.mkdirs()

                    FileOutputStream(thumbnailFile).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
                    }

                    Result.success(thumbnailFile.absolutePath)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun deleteDocument(documentId: String): Result<Unit> {
        return try {
            recentDocumentDao.deleteDocumentById(documentId)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun clearRecentDocuments(): Result<Unit> {
        return try {
            recentDocumentDao.clearAllDocuments()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun isSupportedFileType(mimeType: String): Boolean {
        return supportedMimeTypes.contains(mimeType)
    }
}
