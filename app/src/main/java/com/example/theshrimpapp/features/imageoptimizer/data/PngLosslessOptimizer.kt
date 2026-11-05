package com.example.theshrimpapp.features.imageoptimizer.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.example.theshrimpapp.features.imageoptimizer.domain.ImageOptimizationResult
import com.example.theshrimpapp.features.imageoptimizer.domain.ImageProcessingOptions
import com.example.theshrimpapp.features.imageoptimizer.domain.OutputFormat
import com.example.theshrimpapp.features.imageoptimizer.domain.PreparedCandidate
import com.example.theshrimpapp.features.imageoptimizer.domain.PreparedCandidateResult
import com.example.theshrimpapp.features.imageoptimizer.domain.ProcessingMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import androidx.documentfile.provider.DocumentFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import javax.inject.Inject

/**
 * PNG-specific lossless optimizer.
 *
 * Recompresses PNG IDAT data without decoding pixels. The decompressed PNG scanline stream is
 * checked byte-for-byte, while chunk CRCs, image properties, and the final file are validated.
 */
class PngLosslessOptimizer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val contentResolver: ContentResolver
) : FormatSpecificLosslessOptimizer {

    override suspend fun optimizeToCandidate(
        inputUri: Uri,
        options: ImageProcessingOptions
    ): PreparedCandidateResult = withContext(Dispatchers.IO) {
        val temporaryFiles = mutableListOf<File>()
        try {
            val inputFile = newTempFile("shrimp-input-", ".bin").also(temporaryFiles::add)
            copyUriToFile(inputUri, inputFile)
            val originalSize = inputFile.length()
            if (originalSize <= 0L) {
                return@withContext PreparedCandidateResult.Failed("The input is empty or could not be read.")
            }

            val format = detectFormat(inputFile)
                ?: return@withContext PreparedCandidateResult.Unsupported(
                    "The selected file is not a supported PNG, JPEG, or WebP image."
                )

            if (format != DetectedFormat.PNG) {
                val label = when (format) {
                    DetectedFormat.JPEG -> "JPEG"
                    DetectedFormat.WEBP -> "WebP"
                    DetectedFormat.PNG -> "PNG"
                }
                return@withContext PreparedCandidateResult.Unsupported(
                    "No verified lossless $label optimizer is configured. The source and destination were not modified."
                )
            }

            val candidateFile = newTempFile("shrimp-png-candidate-", ".png")
            val originalIndex = indexPng(inputFile)
            if (originalIndex.isAnimated) {
                candidateFile.delete()
                return@withContext PreparedCandidateResult.Unsupported(
                    "Animated PNG is not supported by the current lossless optimizer. The source was not modified."
                )
            }

            val orientation = readExifOrientation(inputFile)
            val originalPixelDigest = recompressPngIdat(inputFile, originalIndex, candidateFile, options.preserveMetadata)
            val candidateIndex = indexPng(candidateFile)
            val candidateDigest = digestInflatedPngIdat(candidateFile, candidateIndex)
            if (!originalPixelDigest.contentEquals(candidateDigest)) {
                candidateFile.delete()
                return@withContext PreparedCandidateResult.Failed(
                    "Lossless validation failed: the optimized PNG scanline data does not match the source."
                )
            }

            val candidateSize = candidateFile.length()
            if (candidateSize >= originalSize) {
                candidateFile.delete()
                return@withContext PreparedCandidateResult.Unchanged(
                    "No lossless savings. The original is already as small or smaller than the candidate."
                )
            }

            val displaySize = displayedDimensions(
                originalIndex.width,
                originalIndex.height,
                orientation
            )
            val sha256Hex = computeSha256Hex(candidateFile)
            PreparedCandidateResult.Success(
                PreparedCandidate(
                    file = candidateFile,
                    originalSizeBytes = originalSize,
                    outputSizeBytes = candidateSize,
                    format = OutputFormat.PNG,
                    width = displaySize.first,
                    height = displaySize.second,
                    mode = ProcessingMode.LOSSLESS_OPTIMIZE,
                    metadataFinalized = true,
                    sha256Hex = sha256Hex
                )
            )
        } catch (e: PngFormatException) {
            PreparedCandidateResult.Failed(e.message ?: "The PNG file is invalid or unsupported.")
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (e: Exception) {
            PreparedCandidateResult.Failed(
                e.localizedMessage ?: "Unknown lossless optimization error. The original was not intentionally modified."
            )
        } finally {
            temporaryFiles.forEach { file -> cancellationAwareRunCatching { file.delete() } }
        }
    }

    override suspend fun optimize(
        inputUri: Uri,
        outputUri: Uri,
        options: ImageProcessingOptions
    ): ImageOptimizationResult = withContext(Dispatchers.IO) {
        if (inputUri == outputUri) {
            return@withContext ImageOptimizationResult.Failed(
                "Input and output must be different URIs. The source was not modified."
            )
        }
        ensurePngOutputTarget(outputUri)?.let { message ->
            return@withContext ImageOptimizationResult.Failed(message)
        }

        val candidateResult = optimizeToCandidate(inputUri, options)
        val candidate = when (candidateResult) {
            is PreparedCandidateResult.Success -> candidateResult.candidate
            is PreparedCandidateResult.Unchanged -> return@withContext ImageOptimizationResult.Unchanged(candidateResult.reason)
            is PreparedCandidateResult.Unsupported -> return@withContext ImageOptimizationResult.Unsupported(candidateResult.reason)
            is PreparedCandidateResult.Failed -> return@withContext ImageOptimizationResult.Failed(candidateResult.error)
        }

        val temporaryFiles = mutableListOf<File>()
        var outputWriteAttempted = false
        var outputCommitted = false
        try {
            validatePngOutputTarget(outputUri)?.let { message ->
                return@withContext ImageOptimizationResult.Failed(message)
            }
            when (isOutputTargetEmpty(outputUri)) {
                true -> Unit
                false -> return@withContext ImageOptimizationResult.Failed(
                    "The output destination already contains data. Choose a new, empty output file to avoid overwriting existing content."
                )
                null -> return@withContext ImageOptimizationResult.Failed(
                    "The app could not verify that the output destination is empty. Choose a new output file."
                )
            }
            outputWriteAttempted = true
            writeFileToUri(candidate.file, outputUri)

            val readBackFile = newTempFile("shrimp-output-check-", ".png").also(temporaryFiles::add)
            copyUriToFile(outputUri, readBackFile)
            val readBackIndex = indexPng(readBackFile)
            val readBackDigest = digestInflatedPngIdat(readBackFile, readBackIndex)
            val actualOutputSize = readBackFile.length()

            val originalPixelDigest = candidate.file.inputStream().buffered().use {
                digestInflatedPngIdat(candidate.file, indexPng(candidate.file))
            }

            if (readBackIndex.width != candidate.width || readBackIndex.height != candidate.height) {
                return@withContext ImageOptimizationResult.Failed(
                    "The destination changed the image dimensions. Check the output document provider."
                )
            }
            if (!originalPixelDigest.contentEquals(readBackDigest)) {
                return@withContext ImageOptimizationResult.Failed(
                    "The saved output failed lossless validation. Do not replace the original with this file."
                )
            }
            if (actualOutputSize >= candidate.originalSizeBytes) {
                return@withContext ImageOptimizationResult.Failed(
                    "The destination output was not smaller than the original after writing. The output should not be treated as a successful optimization."
                )
            }

            val bytesSaved = candidate.originalSizeBytes - actualOutputSize
            val result = ImageOptimizationResult.Optimized(
                originalSizeBytes = candidate.originalSizeBytes,
                outputSizeBytes = actualOutputSize,
                format = OutputFormat.PNG,
                width = candidate.width,
                height = candidate.height,
                bytesSaved = bytesSaved,
                percentageReduction = (bytesSaved.toDouble() * 100.0 / candidate.originalSizeBytes.toDouble()).toFloat()
            )
            outputCommitted = true
            result
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (e: Exception) {
            ImageOptimizationResult.Failed(
                e.localizedMessage ?: "Unknown lossless optimization error. The original was not intentionally modified."
            )
        } finally {
            if (outputWriteAttempted && !outputCommitted) {
                cancellationAwareRunCatching { contentResolver.delete(outputUri, null, null) }
            }
            candidate.file.delete()
            temporaryFiles.forEach { file -> cancellationAwareRunCatching { file.delete() } }
        }
    }

    private fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Kept for callers that optimize in-memory inputs. Only PNG currently has a configured
     * stream-level optimizer. Other formats are returned unchanged rather than transcoded.
     */
    suspend fun optimizeBytes(
        inputBytes: ByteArray,
        mimeType: String,
        options: ImageProcessingOptions
    ): ByteArrayResult = withContext(Dispatchers.IO) {
        val temporaryFiles = mutableListOf<File>()
        try {
            val inputFile = newTempFile("shrimp-bytes-input-", ".bin").also(temporaryFiles::add)
            FileOutputStream(inputFile).use { it.write(inputBytes) }
            val originalSize = inputFile.length()
            val detectedFormat = detectFormat(inputFile)
            val declaredFormat = when {
                mimeType.contains("png", ignoreCase = true) -> DetectedFormat.PNG
                mimeType.contains("jpeg", ignoreCase = true) || mimeType.contains("jpg", ignoreCase = true) -> DetectedFormat.JPEG
                mimeType.contains("webp", ignoreCase = true) -> DetectedFormat.WEBP
                else -> null
            }
            if (detectedFormat != DetectedFormat.PNG || (declaredFormat != null && declaredFormat != detectedFormat)) {
                return@withContext ByteArrayResult(inputBytes, false, originalSize, originalSize)
            }

            val index = indexPng(inputFile)
            if (index.isAnimated) {
                return@withContext ByteArrayResult(inputBytes, false, originalSize, originalSize)
            }
            val candidate = newTempFile("shrimp-bytes-candidate-", ".png").also(temporaryFiles::add)
            val sourceDigest = recompressPngIdat(inputFile, index, candidate, options.preserveMetadata)
            val candidateIndex = indexPng(candidate)
            val candidateDigest = digestInflatedPngIdat(candidate, candidateIndex)
            if (!sourceDigest.contentEquals(candidateDigest) || candidate.length() >= originalSize) {
                return@withContext ByteArrayResult(inputBytes, false, originalSize, originalSize)
            }
            ByteArrayResult(candidate.readBytes(), true, originalSize, candidate.length())
        } catch (_: Exception) {
            ByteArrayResult(inputBytes, false, inputBytes.size.toLong(), inputBytes.size.toLong())
        } finally {
            temporaryFiles.forEach { file -> cancellationAwareRunCatching { file.delete() } }
        }
    }

    data class ByteArrayResult(val bytes: ByteArray, val optimized: Boolean, val originalSize: Long, val outputSize: Long)

    private fun newTempFile(prefix: String, suffix: String): File =
        File.createTempFile(prefix, suffix, context.cacheDir)

    private fun copyUriToFile(uri: Uri, destination: File) {
        val input = if (uri.scheme == "file") {
            File(uri.path ?: throw IOException("Invalid file URI")).inputStream()
        } else {
            contentResolver.openInputStream(uri)
        } ?: throw IOException("Could not open input stream for $uri")
        input.use { inStream ->
            FileOutputStream(destination).use { outStream ->
                inStream.copyTo(outStream)
            }
        }
    }

    private fun ensurePngOutputTarget(outputUri: Uri): String? {
        if (outputUri.scheme == "file") {
            val file = File(outputUri.path ?: return "Invalid file output path.")
            if (file.exists() && (!file.isFile || !file.canWrite())) {
                return "The output file is not writable."
            }
            return null
        }
        val doc = DocumentFile.fromSingleUri(context, outputUri)
        if (doc != null && doc.exists() && (!doc.isFile || !doc.canWrite())) {
            return "The selected output document is not writable."
        }
        return null
    }

    private fun validatePngOutputTarget(outputUri: Uri): String? {
        if (outputUri.scheme == "file") {
            val file = File(outputUri.path ?: return "Invalid file output path.")
            if (file.exists() && !file.canWrite()) return "File output destination is read-only."
            return null
        }
        val doc = DocumentFile.fromSingleUri(context, outputUri)
        if (doc == null || !doc.exists() || !doc.canWrite() || !doc.isFile) {
            return "Output document is no longer available or writable."
        }
        return null
    }

    private fun isOutputTargetEmpty(outputUri: Uri): Boolean? {
        if (outputUri.scheme == "file") {
            val file = File(outputUri.path ?: return null)
            return !file.exists() || file.length() == 0L
        }
        val doc = DocumentFile.fromSingleUri(context, outputUri) ?: return null
        if (!doc.exists()) return true
        return cancellationAwareRunCatching {
            contentResolver.openInputStream(outputUri)?.use { it.read() } == -1
        }.getOrDefault(false)
    }

    private fun writeFileToUri(file: File, uri: Uri) {
        val stream = if (uri.scheme == "file") {
            FileOutputStream(File(uri.path ?: throw IOException("Invalid file path.")))
        } else {
            contentResolver.openOutputStream(uri, "wt")
                ?: throw IOException("Could not open output stream for $uri")
        }
        stream.use { out ->
            FileInputStream(file).use { input ->
                input.copyTo(out)
            }
        }
    }

    private enum class DetectedFormat { PNG, JPEG, WEBP }

    private fun detectFormat(file: File): DetectedFormat? {
        FileInputStream(file).use { stream ->
            val header = ByteArray(12)
            var offset = 0
            while (offset < header.size) {
                val count = stream.read(header, offset, header.size - offset)
                if (count < 0) break
                if (count == 0) continue
                offset += count
            }
            if (offset >= 8 && header.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) {
                return DetectedFormat.PNG
            }
            if (offset >= 3 &&
                header[0] == 0xFF.toByte() &&
                header[1] == 0xD8.toByte() &&
                header[2] == 0xFF.toByte()
            ) {
                return DetectedFormat.JPEG
            }
            if (offset >= 12 &&
                String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(header, 8, 4, Charsets.US_ASCII) == "WEBP"
            ) {
                return DetectedFormat.WEBP
            }
        }
        return null
    }

    private data class PngIndex(
        val width: Int,
        val height: Int,
        val bitDepth: Int,
        val colorType: Int,
        val compressionMethod: Int,
        val filterMethod: Int,
        val interlaceMethod: Int,
        val isAnimated: Boolean,
        val chunks: List<PngChunk>
    )

    private data class PngChunk(
        val type: String,
        val data: ByteArray,
        val crc: Long
    )

    private fun indexPng(file: File): PngIndex {
        RandomAccessFile(file, "r").use { raf ->
            val sig = ByteArray(8)
            raf.readFully(sig)
            if (!sig.contentEquals(PNG_SIGNATURE)) throw PngFormatException("Not a valid PNG file.")

            var width = 0
            var height = 0
            var bitDepth = 0
            var colorType = 0
            var compressionMethod = 0
            var filterMethod = 0
            var interlaceMethod = 0
            var isAnimated = false
            val chunks = mutableListOf<PngChunk>()

            while (raf.filePointer < raf.length()) {
                if (raf.length() - raf.filePointer < 8) throw PngFormatException("Truncated PNG chunk.")
                val length = raf.readInt()
                if (length < 0) throw PngFormatException("Negative PNG chunk length.")
                val typeBytes = ByteArray(4)
                raf.readFully(typeBytes)
                val type = String(typeBytes, Charsets.US_ASCII)
                val data = ByteArray(length)
                if (length > 0) raf.readFully(data)
                val crc = raf.readInt().toLong() and 0xFFFFFFFFL

                val computedCrc = CRC32().apply {
                    update(typeBytes)
                    if (length > 0) update(data)
                }.value
                if (computedCrc != crc) throw PngFormatException("PNG chunk CRC mismatch for $type.")

                chunks.add(PngChunk(type, data, crc))
                if (type == "acTL" || type == "fcTL") {
                    isAnimated = true
                }
                if (type == "IHDR" && length >= 13) {
                    val buf = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.BIG_ENDIAN)
                    width = buf.int
                    height = buf.int
                    bitDepth = buf.get().toInt() and 0xFF
                    colorType = buf.get().toInt() and 0xFF
                    compressionMethod = buf.get().toInt() and 0xFF
                    filterMethod = buf.get().toInt() and 0xFF
                    interlaceMethod = buf.get().toInt() and 0xFF
                }
                if (type == "IEND") break
            }
            if (width <= 0 || height <= 0) throw PngFormatException("Invalid PNG dimensions.")
            return PngIndex(width, height, bitDepth, colorType, compressionMethod, filterMethod, interlaceMethod, isAnimated, chunks)
        }
    }

    private fun recompressPngIdat(inputFile: File, index: PngIndex, outputFile: File, preserveMetadata: Boolean): ByteArray {
        val idatData = java.io.ByteArrayOutputStream()
        index.chunks.filter { it.type == "IDAT" }.forEach { idatData.write(it.data) }
        val inflated = InflaterInputStream(java.io.ByteArrayInputStream(idatData.toByteArray())).use { it.readBytes() }
        val originalPixelDigest = MessageDigest.getInstance("SHA-256").digest(inflated)

        val deflated = java.io.ByteArrayOutputStream().use { baos ->
            DeflaterOutputStream(baos, Deflater(Deflater.BEST_COMPRESSION)).use { dos ->
                dos.write(inflated)
            }
            baos.toByteArray()
        }

        FileOutputStream(outputFile).use { fos ->
            DataOutputStream(fos).use { out ->
                out.write(PNG_SIGNATURE)
                for (chunk in index.chunks) {
                    if (chunk.type == "IDAT") continue
                    if (!preserveMetadata && (chunk.type == "eXIf" || chunk.type == "tEXt" || chunk.type == "zTXt" || chunk.type == "iTXt")) {
                        continue
                    }
                    out.writeInt(chunk.data.size)
                    out.write(chunk.type.toByteArray(Charsets.US_ASCII))
                    if (chunk.data.isNotEmpty()) out.write(chunk.data)
                    out.writeInt(chunk.crc.toInt())
                }

                out.writeInt(deflated.size)
                out.write("IDAT".toByteArray(Charsets.US_ASCII))
                out.write(deflated)
                val newCrc = CRC32().apply {
                    update("IDAT".toByteArray(Charsets.US_ASCII))
                    update(deflated)
                }.value
                out.writeInt(newCrc.toInt())

                val iendType = "IEND".toByteArray(Charsets.US_ASCII)
                out.writeInt(0)
                out.write(iendType)
                out.writeInt(CRC32().apply { update(iendType) }.value.toInt())
            }
        }
        return originalPixelDigest
    }

    private fun digestInflatedPngIdat(file: File, index: PngIndex): ByteArray {
        val idat = java.io.ByteArrayOutputStream()
        index.chunks.filter { it.type == "IDAT" }.forEach { idat.write(it.data) }
        val inflated = InflaterInputStream(java.io.ByteArrayInputStream(idat.toByteArray())).use { it.readBytes() }
        return MessageDigest.getInstance("SHA-256").digest(inflated)
    }

    private fun readExifOrientation(file: File): Int = try {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_UNDEFINED
        )
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_UNDEFINED
    }

    private fun displayedDimensions(width: Int, height: Int, orientation: Int): Pair<Int, Int> =
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_TRANSVERSE -> height to width
            else -> width to height
        }

    class PngFormatException(message: String) : IOException(message)

    companion object {
        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
    }
}
