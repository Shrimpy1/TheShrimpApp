package com.example.theshrimpapp.features.imageoptimizer.domain

import java.io.File

/**
 * An owned local candidate resulting from image processing or lossless optimization.
 * Does not hold bitmaps or raw byte arrays in memory.
 */
data class PreparedCandidate(
    val file: File,
    val originalSizeBytes: Long,
    val outputSizeBytes: Long,
    val format: OutputFormat,
    val width: Int,
    val height: Int,
    val mode: ProcessingMode,
    val metadataFinalized: Boolean,
    val sha256Hex: String
)

sealed interface PreparedCandidateResult {
    data class Success(
        val candidate: PreparedCandidate
    ) : PreparedCandidateResult

    data class Unchanged(
        val reason: String
    ) : PreparedCandidateResult

    data class Unsupported(
        val reason: String
    ) : PreparedCandidateResult

    data class Failed(
        val error: String
    ) : PreparedCandidateResult
}
