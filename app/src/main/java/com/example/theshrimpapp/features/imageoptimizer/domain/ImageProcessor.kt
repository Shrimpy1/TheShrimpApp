package com.example.theshrimpapp.features.imageoptimizer.domain

import android.net.Uri
import java.io.File
import java.security.MessageDigest

interface ImageProcessor {
    suspend fun processToCandidate(
        inputUri: Uri,
        options: ImageProcessingOptions
    ): PreparedCandidateResult {
        val tempFile = File.createTempFile("candidate-compat-", ".tmp")
        try {
            return when (val res = process(inputUri, Uri.fromFile(tempFile), options)) {
                is ImageProcessingResult.Success -> {
                    val digest = tempFile.inputStream().use { sha256Hex(it) }
                    PreparedCandidateResult.Success(
                        PreparedCandidate(
                            file = tempFile,
                            originalSizeBytes = res.originalSizeBytes,
                            outputSizeBytes = res.outputSizeBytes,
                            format = res.format,
                            width = res.width,
                            height = res.height,
                            mode = res.mode,
                            metadataFinalized = true,
                            sha256Hex = digest
                        )
                    )
                }
                is ImageProcessingResult.Unchanged -> {
                    tempFile.delete()
                    PreparedCandidateResult.Unchanged(res.reason)
                }
                is ImageProcessingResult.Failed -> {
                    tempFile.delete()
                    PreparedCandidateResult.Failed(res.error)
                }
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    suspend fun process(
        inputUri: Uri,
        outputUri: Uri,
        options: ImageProcessingOptions
    ): ImageProcessingResult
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
