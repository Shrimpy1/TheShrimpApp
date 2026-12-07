package com.example.theshrimpapp.features.imageoptimizer.background

import androidx.compose.ui.graphics.Color
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import com.example.theshrimpapp.features.imageoptimizer.domain.DEFAULT_BATCH_CONCURRENCY
import com.example.theshrimpapp.features.imageoptimizer.domain.ImageProcessingOptions
import com.example.theshrimpapp.features.imageoptimizer.domain.ImageProcessingResult
import com.example.theshrimpapp.features.imageoptimizer.domain.OutputDestinationMode
import com.example.theshrimpapp.features.imageoptimizer.domain.OutputFormat
import com.example.theshrimpapp.features.imageoptimizer.domain.ProcessingMode
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "batch_jobs")
data class BatchJob(
    @PrimaryKey val id: String,
    val createdAt: Long = System.currentTimeMillis(),
    val state: String = "QUEUED",
    val cancelRequested: Boolean = false,
    val concurrency: Int = DEFAULT_BATCH_CONCURRENCY,
    val outputTree: String? = null,
    val sourceTree: String? = null,
    val sourceFolderName: String? = null,
    val outputFolderName: String? = null,
    val mode: String = ProcessingMode.LOSSLESS_OPTIMIZE.name,
    val dimension: Int = 1920,
    val keepOriginal: Boolean = false,
    val format: String = OutputFormat.WEBP_LOSSY.name,
    val quality: Int = 85,
    val background: Long = Color.White.value.toLong(),
    val preserveMetadata: Boolean = true,
    val destinationMode: String = OutputDestinationMode.SUBFOLDER.name,
    val error: String? = null,
    val readNestedFolders: Boolean = false,
    val folderImageSelectionMode: String = com.example.theshrimpapp.features.imageoptimizer.domain.FolderImageSelectionMode.ALL_SUPPORTED.name,
    val customSupportedFormats: String = com.example.theshrimpapp.features.imageoptimizer.domain.SupportedImageFormat.entries.joinToString(
        ","
    ) { it.name },
    val filterByFileSize: Boolean = false,
    val minFileSizeMbInput: String = "",
    val maxFileSizeMbInput: String = "",
    val postOptimizationPolicy: String = com.example.theshrimpapp.features.imageoptimizer.domain.PostOptimizationPolicy.SKIP.name
) {
    fun options(): ImageProcessingOptions {
        val policy = try {
            com.example.theshrimpapp.features.imageoptimizer.domain.PostOptimizationPolicy.valueOf(
                postOptimizationPolicy
            )
        } catch (_: Exception) {
            com.example.theshrimpapp.features.imageoptimizer.domain.PostOptimizationPolicy.TRY_LOSSLESS
        }
        return ImageProcessingOptions(
            ProcessingMode.valueOf(mode), dimension, keepOriginal,
            OutputFormat.valueOf(format), quality, Color(background.toULong()), preserveMetadata,
            policy
        )
    }

    fun customFormatsSet(): Set<com.example.theshrimpapp.features.imageoptimizer.domain.SupportedImageFormat> {
        if (customSupportedFormats.isBlank()) return emptySet()
        return customSupportedFormats.split(",").mapNotNull { name ->
            try {
                com.example.theshrimpapp.features.imageoptimizer.domain.SupportedImageFormat.valueOf(
                    name.trim()
                )
            } catch (_: Exception) {
                null
            }
        }.toSet()
    }
}

@Entity(
    tableName = "batch_items", primaryKeys = ["jobId", "position"],
    foreignKeys = [ForeignKey(
        entity = BatchJob::class,
        parentColumns = ["id"],
        childColumns = ["jobId"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class BatchItem(
    val jobId: String, val position: Int,
    val inputUri: String, val name: String?,
    val originalUri: String = inputUri,
    val sourceTreeUri: String? = null,
    val state: String = "PENDING",
    val outputUri: String? = null,
    val outputName: String? = null,
    val originalBytes: Long = 0,
    val outputBytes: Long = 0,
    val width: Int = 0, val height: Int = 0,
    val format: String? = null,
    val reason: String? = null,
    val publicationPhase: String = "NONE",
    val targetUri: String? = null,
    val targetName: String? = null,
    val candidateDigest: String? = null
) {
    val terminal: Boolean get() = state in listOf("SAVED", "UNCHANGED", "FAILED", "CANCELLED")
    fun details(mode: ProcessingMode) = ImageProcessingResult.Success(
        originalBytes, outputBytes,
        OutputFormat.valueOf(requireNotNull(format)), width, height, originalBytes - outputBytes,
        if (originalBytes > 0) 100f * (originalBytes - outputBytes) / originalBytes else 0f, mode
    )

    fun prepared(details: ImageProcessingResult.Success, digest: String? = null) = copy(
        state = "PREPARED",
        publicationPhase = "READY",
        originalBytes = details.originalSizeBytes, outputBytes = details.outputSizeBytes,
        width = details.width, height = details.height, format = details.format.name,
        candidateDigest = digest ?: candidateDigest
    )
}

data class StoredBatch(
    @Embedded val job: BatchJob,
    @Relation(parentColumn = "id", entityColumn = "jobId") val items: List<BatchItem>
)

@Dao
interface BatchDao {
    @Insert
    suspend fun insertJob(job: BatchJob)

    @Insert
    suspend fun insertItems(items: List<BatchItem>)

    @Update
    suspend fun updateItem(item: BatchItem)

    @Query("SELECT * FROM batch_jobs WHERE id = :id")
    suspend fun job(id: String): BatchJob?

    @Query("SELECT * FROM batch_items WHERE jobId = :id ORDER BY position")
    suspend fun items(id: String): List<BatchItem>

    @Transaction
    @Query("SELECT * FROM batch_jobs ORDER BY createdAt DESC LIMIT 1")
    fun latest(): Flow<StoredBatch?>

    @Query("SELECT * FROM batch_jobs WHERE state IN ('QUEUED', 'PROCESSING', 'CANCELLING', 'INTERRUPTED')")
    suspend fun unfinished(): List<BatchJob>

    @Query("UPDATE batch_jobs SET state = :state, error = :error WHERE id = :id")
    suspend fun status(id: String, state: String, error: String? = null)

    @Query("UPDATE batch_jobs SET cancelRequested = 1, state = 'CANCELLING' WHERE id = :id AND state NOT IN ('COMPLETED', 'CANCELLED', 'FAILED')")
    suspend fun cancel(id: String)

    @Query("UPDATE batch_items SET state = 'CANCELLED', reason = COALESCE(reason, 'Not processed: batch cancelled') WHERE jobId = :id AND state NOT IN ('SAVED', 'UNCHANGED', 'FAILED')")
    suspend fun cancelRemaining(id: String)

    @Query("DELETE FROM batch_jobs WHERE id = :id")
    suspend fun deleteJob(id: String)

    @Transaction
    suspend fun create(job: BatchJob, items: List<BatchItem>) {
        insertJob(job); insertItems(items)
    }
}

val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
    override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE batch_jobs ADD COLUMN postOptimizationPolicy TEXT NOT NULL DEFAULT 'TRY_LOSSLESS'")
    }
}

val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
    override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE batch_items ADD COLUMN publicationPhase TEXT NOT NULL DEFAULT 'NONE'")
        database.execSQL("ALTER TABLE batch_items ADD COLUMN targetUri TEXT")
        database.execSQL("ALTER TABLE batch_items ADD COLUMN targetName TEXT")
        database.execSQL("ALTER TABLE batch_items ADD COLUMN candidateDigest TEXT")
        database.execSQL("UPDATE batch_items SET publicationPhase = 'READY' WHERE state = 'PREPARED'")
    }
}

@Database(entities = [BatchJob::class, BatchItem::class], version = 7, exportSchema = false)
abstract class BatchDatabase : RoomDatabase() {
    abstract fun batches(): BatchDao
}
