package dev.russell.moodsampler.data.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import dev.russell.moodsampler.data.PhotoStore
import dev.russell.moodsampler.data.db.AppDatabase
import dev.russell.moodsampler.data.settings.SettingsRepository
import dev.russell.moodsampler.scheduling.DeviceClock
import dev.russell.moodsampler.scheduling.PromptScheduler
import java.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What a restore is about to replace / bring in, for the confirmation dialog. */
data class BackupSummary(val samples: Int, val prompts: Int, val exportedAtEpochMs: Long?)

class BackupManager(
    private val context: Context,
    private val db: AppDatabase,
    private val settings: SettingsRepository,
    private val scheduler: PromptScheduler,
    private val photos: PhotoStore,
    private val appVersionName: String,
    private val clock: Clock = DeviceClock,
) {
    /** Serialise everything and write it to [uri] (a document the user picked). */
    suspend fun export(uri: Uri) = withContext(Dispatchers.IO) {
        val backup = snapshot()
        val text = BackupCodec.encode(backup)
        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) }
            ?: error("Could not open the destination for writing.")
    }

    suspend fun snapshot(): Backup {
        val prefs = settings.current().toDto(settings.deviceSaltOrNull())
        // One read transaction: an answer saved (or a prompt fired) mid-export can't leave
        // the backup with a sample whose prompt row, or tag rows, were read before it existed.
        return db.withTransaction {
            Backup(
                schemaVersion = AppDatabase.VERSION,
                appVersionName = appVersionName,
                exportedAtEpochMs = clock.millis(),
                settings = prefs,
                categories = db.categoryDao().getAll().map { it.toDto() },
                prompts = db.scheduledPromptDao().getAll().map { it.toDto() },
                samples = db.sampleDao().getAll().map { it.toDto() },
                sampleActivities = db.sampleDao().getAllActivities().map { it.toDto() },
                sampleDevices = db.sampleDao().getAllDevices().map { it.toDto() },
                samplePainTypes = db.sampleDao().getAllPainTypes().map { it.toDto() },
                sampleTags = db.sampleDao().getAllTags().map { it.toDto() },
                sampleEmotions = db.sampleDao().getAllEmotions().map { it.toDto() },
            )
        }
    }

    /** Parse and validate without touching the database. */
    suspend fun inspect(uri: Uri): Backup = withContext(Dispatchers.IO) {
        val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: throw BackupFormatException("Could not read the selected file.")
        BackupCodec.decode(text)
    }

    /**
     * "Delete all data": every answer and every prompt, in one transaction, plus
     * every photo. Categories and sampling settings are kept, and Insights
     * locks again. The schedule is redrawn so sampling continues from a clean slate.
     */
    suspend fun deleteSamplesAndPrompts() {
        db.withTransaction {
            db.sampleDao().deleteAllActivities()
            db.sampleDao().deleteAllPainTypes()
            db.sampleDao().deleteAllEmotions()
            db.sampleDao().deleteAllTags()
            db.sampleDao().deleteAllDevices()
            db.sampleDao().deleteAll()
            db.scheduledPromptDao().deleteAll()
        }
        photos.deleteAll()
        settings.setInsightsReveal(null)
        scheduler.onDataReplaced()
    }

    suspend fun currentSummary() = BackupSummary(
        samples = db.sampleDao().count(),
        prompts = db.scheduledPromptDao().count(),
        exportedAtEpochMs = null,
    )

    /**
     * Replace all local data with [backup] (see [replaceTables]).
     * Afterwards the schedule is rebuilt for the current phone/zone/settings.
     */
    suspend fun apply(backup: Backup) {
        db.replaceTables(backup)
        photos.retainOnly(backup.samples.mapNotNull { it.photoPath })
        settings.replaceAll(backup.settings)
        settings.setOnboardingDone()
        scheduler.onDataReplaced()
    }
}

/**
 * Swap every table's rows for [backup]'s, inside one transaction. Rows keep their
 * original ids (FK order: categories, prompts, samples, then the per-sample rows);
 * default categories the backup predates are added after its own.
 */
internal suspend fun AppDatabase.replaceTables(backup: Backup) = withTransaction {
    sampleDao().deleteAllActivities()
    sampleDao().deleteAllPainTypes()
    sampleDao().deleteAllEmotions()
    sampleDao().deleteAllTags()
    sampleDao().deleteAllDevices()
    sampleDao().deleteAll()
    scheduledPromptDao().deleteAll()
    categoryDao().deleteAll()
    categoryDao().insertAll(backup.categories.map { it.toEntity(backup.schemaVersion) })
    categoryDao().insertAll(backup.missingDefaultCategories())
    scheduledPromptDao().insertAll(backup.prompts.map { it.toEntity() })
    sampleDao().insertAll(backup.samples.map { it.toEntity(backup.schemaVersion) })
    sampleDao().insertActivities(backup.sampleActivities.map { it.toEntity() })
    sampleDao().insertPainTypes(backup.samplePainTypes.map { it.toEntity() })
    sampleDao().insertEmotions(backup.sampleEmotions.map { it.toEntity() })
    sampleDao().insertTags(backup.sampleTags.map { it.toEntity() })
    sampleDao().insertDevices(backup.sampleDevices.map { it.toEntity() })
}
