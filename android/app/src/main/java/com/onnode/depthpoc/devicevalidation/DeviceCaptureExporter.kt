package com.onnode.depthpoc.devicevalidation

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * PHASE 8-D / 8-D.1 / 8-D.1.1 — Safe streaming ZIP exporter + full inner/outer integrity verifier.
 *
 * Guarantees:
 * - Streams files with fixed 8 KB buffer (never loads full ZIP or raw session into RAM).
 * - Never overwrites existing files.
 * - Clearly separates **outer ZIP archive SHA-256** from **inner per-file SHA-256** in `checksums.sha256`.
 * - Detects missing files, duplicate ZIP entries, and corrupted inner file streams.
 * - Cleans up partial ZIP files on I/O or capacity errors.
 */
object DeviceCaptureExporter {

    data class ZipVerificationResult(
        val ok: Boolean,
        val entryCount: Int,
        /** Outer ZIP archive SHA-256 (hash of the `.zip` file itself). */
        val actualSha256: String?,
        val missingRequiredEntries: List<String>,
        val errorMessage: String?,
        /** Number of inner files verified against `session_<id>/checksums.sha256`. */
        val verifiedInnerFileCount: Int = 0,
        /** Inner files whose ZIP stream SHA-256 differed from `checksums.sha256` or were missing. */
        val innerChecksumMismatches: List<String> = emptyList(),
        /** Duplicate ZIP entry paths detected inside the archive. */
        val duplicateEntries: List<String> = emptyList()
    )

    private fun sha256Stream(input: java.io.InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifyExportedZip(
        zipFile: File,
        expectedSessionId: String,
        expectedSha256: String? = null
    ): ZipVerificationResult {
        if (!zipFile.exists() || !zipFile.isFile) {
            return ZipVerificationResult(false, 0, null, emptyList(), "zip file does not exist")
        }
        return try {
            // 1. Verify outer ZIP archive SHA-256
            val actualSha = DeviceCaptureStorage.sha256Hex(zipFile)
            if (expectedSha256 != null && !actualSha.equals(expectedSha256, ignoreCase = true)) {
                return ZipVerificationResult(
                    false, 0, actualSha, emptyList(),
                    "ZIP archive SHA-256 mismatch expected=$expectedSha256 actual=$actualSha"
                )
            }

            // 2. Scan entries, detect duplicates, and verify inner checksums.sha256
            val prefix = "session_$expectedSessionId/"
            val seenNames = HashSet<String>()
            val duplicates = ArrayList<String>()
            val innerMismatches = ArrayList<String>()
            var verifiedInnerCount = 0

            ZipFile(zipFile).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val name = en.nextElement().name
                    if (!seenNames.add(name)) {
                        duplicates.add(name)
                    }
                }

                val required = listOf(
                    "${prefix}manifest.json",
                    "${prefix}checksums.sha256",
                    "${prefix}ground_truth.json"
                )
                val missing = required.filter { it !in seenNames }
                if (missing.isNotEmpty() || duplicates.isNotEmpty()) {
                    return ZipVerificationResult(
                        ok = false,
                        entryCount = seenNames.size,
                        actualSha256 = actualSha,
                        missingRequiredEntries = missing,
                        errorMessage = buildString {
                            if (missing.isNotEmpty()) append("missing entries: $missing ")
                            if (duplicates.isNotEmpty()) append("duplicate entries: $duplicates")
                        }.trim(),
                        verifiedInnerFileCount = 0,
                        innerChecksumMismatches = emptyList(),
                        duplicateEntries = duplicates
                    )
                }

                // 3. Parse inner checksums.sha256 and verify EVERY listed file's stream SHA-256 inside the ZIP
                val checksumEntryName = "${prefix}checksums.sha256"
                val checksumEntry = zf.getEntry(checksumEntryName)
                val checksumLines = zf.getInputStream(checksumEntry).bufferedReader(Charsets.UTF_8).use { it.readLines() }
                val listedEntryNames = HashSet<String>()
                for (line in checksumLines.filter { it.isNotBlank() }) {
                    val parts = line.trim().split(Regex("\\s+"), limit = 2)
                    if (parts.size != 2) {
                        innerMismatches.add("malformed checksum line: $line")
                        continue
                    }
                    val expectedInnerSha = parts[0].lowercase()
                    val relPath = parts[1].trim()
                    val fullEntryName = "$prefix$relPath"
                    listedEntryNames.add(fullEntryName)
                    val entry = zf.getEntry(fullEntryName)
                    if (entry == null) {
                        innerMismatches.add("missing inner file: $relPath")
                    } else {
                        val actualInnerSha = zf.getInputStream(entry).use { sha256Stream(it) }
                        if (actualInnerSha != expectedInnerSha) {
                            innerMismatches.add("inner SHA-256 mismatch for $relPath: expected=$expectedInnerSha actual=$actualInnerSha")
                        } else {
                            verifiedInnerCount++
                        }
                    }
                }

                // 4. Bi-directional coverage (PHASE 8-D.1.2): every non-directory file in the ZIP
                //    (except checksums.sha256 itself) MUST be accounted for in checksums.sha256.
                for (entryName in seenNames) {
                    if (entryName.endsWith("/") || entryName == checksumEntryName) continue
                    if (entryName !in listedEntryNames) {
                        innerMismatches.add("unlisted file in zip (not covered by checksums.sha256): $entryName")
                    }
                }
            }

            ZipVerificationResult(
                ok = innerMismatches.isEmpty() && duplicates.isEmpty(),
                entryCount = seenNames.size,
                actualSha256 = actualSha,
                missingRequiredEntries = emptyList(),
                errorMessage = if (innerMismatches.isEmpty()) null else "inner checksum verification failed: ${innerMismatches.joinToString("; ")}",
                verifiedInnerFileCount = verifiedInnerCount,
                innerChecksumMismatches = innerMismatches,
                duplicateEntries = duplicates
            )
        } catch (e: Exception) {
            ZipVerificationResult(false, 0, null, emptyList(), e.message ?: e.javaClass.simpleName)
        }
    }

    data class ExportResult(
        val ok: Boolean,
        val zipFile: File?,
        val zipSha256: String?,
        val entryCount: Int,
        val totalBytes: Long,
        val errorCode: String,
        val errorMessage: String?
    )

    fun buildExportFileName(sessionId: String, nowMs: Long = System.currentTimeMillis()): String {
        val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val safeSid = sessionId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return "onnode_8d_session_${safeSid}_${sdf.format(Date(nowMs))}.zip"
    }

    fun exportSessionToZip(
        sessionDir: File,
        sessionId: String,
        outputDir: File,
        maxZipBytes: Long = DeviceCaptureStorage.DEFAULT_MAX_STORAGE_BYTES,
        nowMs: Long = System.currentTimeMillis()
    ): ExportResult {
        if (!sessionDir.exists() || !sessionDir.isDirectory) {
            return ExportResult(false, null, null, 0, 0L, "SESSION_DIR_MISSING", "session dir missing: ${sessionDir.absolutePath}")
        }
        val manifest = File(sessionDir, "manifest.json")
        if (!manifest.exists()) {
            return ExportResult(false, null, null, 0, 0L, "MANIFEST_MISSING", "manifest.json missing in ${sessionDir.name}")
        }
        val checksums = File(sessionDir, "checksums.sha256")
        if (!checksums.exists()) {
            return ExportResult(false, null, null, 0, 0L, "FINALIZATION_INCOMPLETE", "checksums.sha256 missing in ${sessionDir.name} — session not finalized")
        }

        if (!outputDir.exists() && !outputDir.mkdirs()) {
            return ExportResult(false, null, null, 0, 0L, "OUTPUT_DIR_ERROR", "cannot create outputDir: ${outputDir.absolutePath}")
        }

        val outFile = File(outputDir, buildExportFileName(sessionId, nowMs))
        if (outFile.exists()) {
            return ExportResult(false, null, null, 0, 0L, "FILE_EXISTS", "refusing to overwrite existing ZIP: ${outFile.name}")
        }

        val files = sessionDir.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".tmp") }
            .sortedBy { it.relativeTo(sessionDir).invariantSeparatorsPath }
            .toList()
        val totalRawBytes = files.sumOf { it.length() }
        if (totalRawBytes > maxZipBytes) {
            return ExportResult(false, null, null, 0, 0L, "CAPACITY_EXCEEDED", "session raw size $totalRawBytes > cap $maxZipBytes")
        }

        var entries = 0
        return try {
            ZipOutputStream(FileOutputStream(outFile)).use { zos ->
                val buf = ByteArray(8192)
                for (f in files) {
                    val rel = f.relativeTo(sessionDir).invariantSeparatorsPath
                    val entryPath = "session_$sessionId/$rel"
                    zos.putNextEntry(ZipEntry(entryPath))
                    BufferedInputStream(f.inputStream()).use { bis ->
                        while (true) {
                            val n = bis.read(buf)
                            if (n <= 0) break
                            zos.write(buf, 0, n)
                        }
                    }
                    zos.closeEntry()
                    entries++
                }
            }
            if (outFile.length() > maxZipBytes) {
                outFile.delete()
                return ExportResult(false, null, null, 0, 0L, "CAPACITY_EXCEEDED", "zip exceeded cap $maxZipBytes")
            }
            val sha = DeviceCaptureStorage.sha256Hex(outFile)
            ExportResult(true, outFile, sha, entries, outFile.length(), "NONE", null)
        } catch (e: IOException) {
            try { outFile.delete() } catch (_: Exception) {}
            ExportResult(false, null, null, 0, 0L, "IO_ZIP_FAILED", e.message ?: "IOException")
        } catch (e: Exception) {
            try { outFile.delete() } catch (_: Exception) {}
            ExportResult(false, null, null, 0, 0L, "ZIP_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }
}
