package com.example.theshrimpapp.features.imageoptimizer.domain

import android.net.Uri
import java.io.File
import java.security.MessageDigest

/** Result of attempting lossless optimization. No lossy fallback is permitted. */
sealed interface ImageOptimizationResult {
    data class Optimized(
        val originalSizeBytes: Long,
        val outputSizeBytes: Long,
        val format: OutputFormat,
        val width: Int,
        val height: Int,
        val bytesSaved: Long,
        val percentageReduction: Float
    ) : ImageOptimizationResult

    /** No output was written because no valid, strictly smaller candidate was found. */
    data class Unchanged(
        val reason: String
    ) : ImageOptimizationResult

    /** The format or a required lossless backend is not supported by this implementation. */
    data class Unsupported(
        val reason: String
    ) : ImageOptimizationResult

    data class Failed(
        val error: String
    ) : ImageOptimizationResult
}

interface LosslessImageOptimizer {
    suspend fun optimizeToCandidate(
        inputUri: Uri,
        options: ImageProcessingOptions
    ): PreparedCandidateResult {
        val tempFile = File.createTempFile("lossless-compat-", ".tmp")
        try {
            return when (val res = optimize(inputUri, Uri.fromFile(tempFile), options)) {
                is ImageOptimizationResult.Optimized -> {
                    val digest = tempFile.inputStream().use { sha256Hex(it) }
                    PreparedCandidateResult.Success(
                        PreparedCandidate(
                            file = tempFile,
                            originalSizeBytes = res.originalSizeBytes,
                            outputSizeBytes = res.outputSizeBytes,
                            format = res.format,
                            width = res.width,
                            height = res.height,
                            mode = ProcessingMode.LOSSLESS_OPTIMIZE,
                            metadataFinalized = true,
                            sha256Hex = digest
                        )
                    )
                }
                is ImageOptimizationResult.Unchanged -> {
                    tempFile.delete()
                    PreparedCandidateResult.Unchanged(res.reason)
                }
                is ImageOptimizationResult.Unsupported -> {
                    tempFile.delete()
                    PreparedCandidateResult.Unsupported(res.reason)
                }
                is ImageOptimizationResult.Failed -> {
                    tempFile.delete()
                    PreparedCandidateResult.Failed(res.error)
                }
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    suspend fun optimize(
        inputUri: Uri,
        outputUri: Uri,
        options: ImageProcessingOptions
    ): ImageOptimizationResult
}

private fun sha256Hex(stream: java.io.InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    while (true) {
        val read = stream.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
