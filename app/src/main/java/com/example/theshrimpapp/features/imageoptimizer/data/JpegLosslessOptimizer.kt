package com.example.theshrimpapp.features.imageoptimizer.data

import android.content.ContentResolver
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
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
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject

/**
 * JPEG coefficient-domain optimizer. Native code rewrites entropy/Huffman coding without
 * decoding and re-encoding the JPEG pixels. A missing native backend is reported as Unsupported.
 */
class JpegLosslessOptimizer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val contentResolver: ContentResolver
) : FormatSpecificLosslessOptimizer {

    override suspend fun optimizeToCandidate(
        inputUri: Uri,
        options: ImageProcessingOptions
    ): PreparedCandidateResult = withContext(Dispatchers.IO) {
        if (!JpegTranNative.isAvailable()) {
            return@withContext PreparedCandidateResult.Unsupported(
                "The native JPEG lossless backend is not loaded. Configure app/src/main/cpp and the Android NDK build first."
            )
        }

        val temporaries = mutableListOf<File>()
        try {
            val inputFile = newTempFile("shrimp-jpeg-input-", ".jpg").also(temporaries::add)
            copyUriToFile(inputUri, inputFile)
            val originalSize = inputFile.length()
            if (originalSize <= 0L) {
                return@withContext PreparedCandidateResult.Failed("The input is empty or could not be read.")
            }
            if (!isJpeg(inputFile)) {
                return@withContext PreparedCandidateResult.Unsupported("The selected input is not a JPEG file.")
            }

            val sourceBounds = readBounds(inputFile)
                ?: return@withContext PreparedCandidateResult.Failed("The JPEG header could not be decoded.")
            val orientation = readExifOrientation(inputFile)
            if (!options.preserveMetadata && orientation != ExifInterface.ORIENTATION_UNDEFINED &&
                orientation != ExifInterface.ORIENTATION_NORMAL
            ) {
                return@withContext PreparedCandidateResult.Unsupported(
                    "This JPEG has a non-normal EXIF orientation. The current backend cannot strip optional EXIF metadata while retaining orientation safely. Enable metadata preservation for this image."
                )
            }

            val candidate = newTempFile("shrimp-jpeg-candidate-", ".jpg")
            when (JpegTranNative.optimizeFile(inputFile.absolutePath, candidate.absolutePath, options.preserveMetadata)) {
                JpegTranNative.STATUS_OK -> Unit
                JpegTranNative.STATUS_UNAVAILABLE -> {
                    candidate.delete()
                    return@withContext PreparedCandidateResult.Unsupported(
                        "The native JPEG lossless backend is unavailable on this device."
                    )
                }
                else -> {
                    candidate.delete()
                    return@withContext PreparedCandidateResult.Failed(
                        "The native JPEG optimizer could not process this file. The source was not modified."
                    )
                }
            }
            if (!isJpeg(candidate)) {
                candidate.delete()
                return@withContext PreparedCandidateResult.Failed("The native JPEG optimizer produced an invalid output.")
            }
            val candidateBounds = readBounds(candidate)
                ?: run { candidate.delete(); return@withContext PreparedCandidateResult.Failed("The optimized JPEG could not be decoded.") }
            if (candidateBounds.first != sourceBounds.first || candidateBounds.second != sourceBounds.second) {
                candidate.delete()
                return@withContext PreparedCandidateResult.Failed("JPEG optimization changed the stored image dimensions.")
            }
            val candidateSize = candidate.length()
            if (candidateSize >= originalSize) {
                candidate.delete()
                return@withContext PreparedCandidateResult.Unchanged(
                    "Lossless JPEG optimization did not produce a smaller file. The original was retained."
                )
            }

            val shownDimensions = displayedDimensions(sourceBounds.first, sourceBounds.second, orientation)
            val sha256Hex = computeSha256Hex(candidate)
            PreparedCandidateResult.Success(
                PreparedCandidate(
                    file = candidate,
                    originalSizeBytes = originalSize,
                    outputSizeBytes = candidateSize,
                    format = OutputFormat.JPEG,
                    width = shownDimensions.first,
                    height = shownDimensions.second,
                    mode = ProcessingMode.LOSSLESS_OPTIMIZE,
                    metadataFinalized = true,
                    sha256Hex = sha256Hex
                )
            )
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (e: Exception) {
            PreparedCandidateResult.Failed(e.localizedMessage ?: "Unknown JPEG optimization error.")
        } finally {
            temporaries.forEach { cancellationAwareRunCatching { it.delete() } }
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
        ensureJpegOutputTarget(outputUri)?.let { message ->
            return@withContext ImageOptimizationResult.Failed(message)
        }

        val candidateResult = optimizeToCandidate(inputUri, options)
        val candidate = when (candidateResult) {
            is PreparedCandidateResult.Success -> candidateResult.candidate
            is PreparedCandidateResult.Unchanged -> return@withContext ImageOptimizationResult.Unchanged(candidateResult.reason)
            is PreparedCandidateResult.Unsupported -> return@withContext ImageOptimizationResult.Unsupported(candidateResult.reason)
            is PreparedCandidateResult.Failed -> return@withContext ImageOptimizationResult.Failed(candidateResult.error)
        }

        val temporaries = mutableListOf<File>()
        var outputWriteAttempted = false
        var outputCommitted = false
        try {
            when (isOutputTargetEmpty(outputUri)) {
                true -> Unit
                false -> return@withContext ImageOptimizationResult.Failed(
                    "The output destination already contains data. Choose a new, empty output file."
                )
                null -> return@withContext ImageOptimizationResult.Failed(
                    "The app could not verify that the output destination is empty. Choose a new output file."
                )
            }
            outputWriteAttempted = true
            writeFileToUri(candidate.file, outputUri)

            val readBack = newTempFile("shrimp-jpeg-readback-", ".jpg").also(temporaries::add)
            copyUriToFile(outputUri, readBack)
            if (!isJpeg(readBack)) {
                return@withContext ImageOptimizationResult.Failed("The saved output is not a valid JPEG.")
            }
            val readBackBounds = readBounds(readBack)
                ?: return@withContext ImageOptimizationResult.Failed("The saved JPEG could not be validated.")
            if (readBackBounds.first != candidate.width && readBackBounds.second != candidate.width &&
                readBackBounds.first != candidate.height && readBackBounds.second != candidate.height) {
                return@withContext ImageOptimizationResult.Failed("The saved output changed JPEG dimensions.")
            }
            val actualOutputSize = readBack.length()
            if (actualOutputSize >= candidate.originalSizeBytes) {
                return@withContext ImageOptimizationResult.Failed(
                    "The saved JPEG was not smaller than the original after writing. It must not be treated as an optimization."
                )
            }

            val bytesSaved = candidate.originalSizeBytes - actualOutputSize
            outputCommitted = true
            ImageOptimizationResult.Optimized(
                originalSizeBytes = candidate.originalSizeBytes,
                outputSizeBytes = actualOutputSize,
                format = OutputFormat.JPEG,
                width = candidate.width,
                height = candidate.height,
                bytesSaved = bytesSaved,
                percentageReduction = (bytesSaved.toDouble() * 100.0 / candidate.originalSizeBytes.toDouble()).toFloat()
            )
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (e: Exception) {
            ImageOptimizationResult.Failed(e.localizedMessage ?: "Unknown JPEG optimization error.")
        } finally {
            if (outputWriteAttempted && !outputCommitted) {
                cancellationAwareRunCatching { contentResolver.delete(outputUri, null, null) }
            }
            candidate.file.delete()
            temporaries.forEach { cancellationAwareRunCatching { it.delete() } }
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

    private fun isJpeg(file: File): Boolean = try {
        FileInputStream(file).use { input ->
            val header = ByteArray(3)
            DataInputStream(input).readFully(header)
            header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()
        }
    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) {
        false
    }

    private fun readBounds(file: File): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        return if (options.outWidth > 0 && options.outHeight > 0) options.outWidth to options.outHeight else null
    }

    private fun readExifOrientation(file: File): Int = try {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_UNDEFINED
        )
    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel } catch (_: Exception) {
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

    private fun ensureJpegOutputTarget(outputUri: Uri): String? {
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
}
