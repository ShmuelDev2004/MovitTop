package iam699030.gmail.movitop.data

import android.content.Context
import android.net.Uri
import android.util.Log
import iam699030.gmail.movitop.EngineSupport
import iam699030.gmail.movitop.MotisForegroundService
import iam699030.gmail.movitop.R
import iam699030.gmail.movitop.lite.LiteEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * Imports an updated data package (produced offline by package_motis_data.sh)
 * from local storage — no network involved, so a GTFS/OSM refresh never
 * requires a new APK. Two package flavors exist, both accepted here:
 *
 *  - **full**: the compiled MOTIS graph (`data/` incl. `config.yml`), plus
 *    `lite_router.bin`, `line_schedules.sqlite`, `israel.map`, optional `tzdata/`;
 *  - **lite**: only `lite_router.bin`, `line_schedules.sqlite` and `israel.map`
 *    — a fraction of the size, for small devices.
 *
 * On a device using the lite engine (see [EngineSupport]) only the files the
 * lite engine reads are extracted, even from a full package: the MOTIS graph
 * would only waste gigabytes of storage there.
 *
 * The package is extracted to a staging directory and validated *before*
 * anything live is touched; the previous data is only replaced once the new
 * package is confirmed usable, so a bad/corrupt file can never brick a
 * working install. (Exception: when storage is too tight to hold both copies,
 * the old data is removed first — otherwise the import could never succeed.)
 */
class DataImportManager(private val context: Context) {

    sealed interface Result {
        data class Success(val filesImported: Int) : Result
        data class Failure(val reason: String) : Result
    }

    // Internal storage, not getExternalFilesDir() — see the comment on
    // MotisForegroundService.motisDataDir(), the canonical definition of this
    // same path; external storage's FUSE layer is badly suited to this data.
    private val motisRoot: File
        get() = MotisForegroundService.motisDataDir(context)

    suspend fun import(uri: Uri): Result = withContext(Dispatchers.IO) {
        importBlocking(uri)
    }

    private fun importBlocking(uri: Uri): Result {
        val staging = File(motisRoot, "data_staging")
        val stagingGraph = File(staging, "data")
        val stagingTzdata = File(staging, "tzdata")
        val liteOnly = EngineSupport.isLite(context)
        try {
            staging.deleteRecursively()
            freeSpaceIfTight(liteOnly)
            stagingGraph.mkdirs()

            val extractedMapFile = File(staging, "israel.map")
            var entryCount = 0
            var sawConfig = false
            var sawLite = false
            context.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val name = entry.name.removePrefix("./")
                            if (name == "config.yml") sawConfig = true
                            if (name == LiteEngine.FILE_NAME) sawLite = true
                            if (!liteOnly || name in LITE_FILES) {
                                // Preserve the entry's subdirectory structure (e.g. adr/t.bin,
                                // osr/rtree_data.bin) — newer compiled graphs organize files into
                                // per-module subfolders, and flattening to just the basename
                                // silently collides same-named files from different subfolders
                                // (adr/rtree_data.bin vs osr/rtree_data.bin) and puts files where
                                // the MOTIS binary can't find them.
                                val isTz = name.startsWith("tzdata/")
                                val target = when {
                                    name == "israel.map" -> extractedMapFile
                                    isTz -> File(stagingTzdata, name.removePrefix("tzdata/"))
                                    else -> File(stagingGraph, name)
                                }
                                val targetDir = if (isTz) stagingTzdata else stagingGraph
                                if (target != extractedMapFile &&
                                    !target.canonicalPath.startsWith(targetDir.canonicalPath + File.separator)
                                ) {
                                    throw IOException("Zip entry escapes target directory: ${entry.name}")
                                }
                                target.parentFile?.mkdirs()
                                target.outputStream().use { out -> zip.copyTo(out) }
                                entryCount++
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            } ?: return Result.Failure(context.getString(R.string.data_import_error_open_failed))

            if (!sawConfig && !sawLite) {
                staging.deleteRecursively()
                return Result.Failure(context.getString(R.string.data_import_error_invalid_package))
            }
            if (liteOnly && !sawLite) {
                // An old full package from before the lite engine existed.
                staging.deleteRecursively()
                return Result.Failure(context.getString(R.string.data_import_error_no_lite_data))
            }

            // Only touch the live directory once the new package is verified.
            MotisForegroundService.stop(context)

            val liveGraph = File(motisRoot, "data")
            val liveTzdata = File(motisRoot, "tzdata")
            val liveMap = File(motisRoot, "israel.map")
            if (liveGraph.exists() && !liveGraph.deleteRecursively()) {
                throw IOException("Could not remove the previous graph at ${liveGraph.absolutePath}")
            }
            if (!stagingGraph.renameTo(liveGraph)) {
                throw IOException("Could not move the new graph into place at ${liveGraph.absolutePath}")
            }
            if (stagingTzdata.isDirectory) {
                if (liveTzdata.exists() && !liveTzdata.deleteRecursively()) {
                    throw IOException("Could not remove the previous tzdata at ${liveTzdata.absolutePath}")
                }
                if (!stagingTzdata.renameTo(liveTzdata)) {
                    throw IOException("Could not move the new tzdata into place at ${liveTzdata.absolutePath}")
                }
            }
            if (extractedMapFile.isFile) {
                liveMap.delete()
                extractedMapFile.renameTo(liveMap)
            }
            staging.deleteRecursively()

            LiteEngine.reload()
            MotisForegroundService.start(context)
            return Result.Success(entryCount)
        } catch (e: IOException) {
            Log.e(TAG, "Data import failed", e)
            staging.deleteRecursively()
            return Result.Failure(e.message ?: context.getString(R.string.data_import_error_unknown))
        }
    }

    /**
     * Keeping the old data until the new package is verified needs room for
     * both copies at once. On a small device that room may simply not exist —
     * then drop the old data up front (the map stays: it rarely changes and a
     * package may not include it).
     */
    private fun freeSpaceIfTight(liteOnly: Boolean) {
        val needed = if (liteOnly) LITE_PACKAGE_BYTES else FULL_PACKAGE_BYTES
        if (context.filesDir.usableSpace >= needed) return
        Log.w(TAG, "Low storage (${context.filesDir.usableSpace / 1_000_000}MB free) — removing old data before import")
        MotisForegroundService.stop(context)
        LiteEngine.reload()
        File(motisRoot, "data").deleteRecursively()
    }

    companion object {
        private const val TAG = "DataImportManager"

        /** What the lite engine (and the line-times screen and map) read. */
        private val LITE_FILES = setOf(LiteEngine.FILE_NAME, "line_schedules.sqlite", "israel.map")

        // Rough extracted sizes, with headroom.
        private const val LITE_PACKAGE_BYTES = 700L * 1024 * 1024
        private const val FULL_PACKAGE_BYTES = 3_000L * 1024 * 1024
    }
}
