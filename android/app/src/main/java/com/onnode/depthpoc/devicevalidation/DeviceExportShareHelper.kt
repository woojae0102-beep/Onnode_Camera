package com.onnode.depthpoc.devicevalidation

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * PHASE 8-D.1 — Android Sharesheet helper for user-initiated ZIP sharing (NO auto-upload).
 *
 * Uses Debug-only FileProvider authority `${applicationId}.debugvalidation.fileprovider`
 * and enforces `FLAG_GRANT_READ_URI_PERMISSION` + `ClipData` so receiving apps
 * (KakaoTalk, Google Drive, Files, Email, etc.) can read the exported ZIP safely.
 */
object DeviceExportShareHelper {

    const val FILE_PROVIDER_SUFFIX = ".debugvalidation.fileprovider"

    data class ShareIntentResult(
        val ok: Boolean,
        val chooserIntent: Intent?,
        val sendIntent: Intent?,
        val contentUri: Uri?,
        val authority: String,
        val requestedFlags: Int,
        val readPermissionGrantedFlag: Boolean,
        val errorCode: String,
        val errorMessage: String?
    )

    data class ShareSpec(
        val ok: Boolean,
        val action: String?,
        val mimeType: String?,
        val authority: String,
        val uriString: String?,
        val requestedFlags: Int,
        val readPermissionGrantedFlag: Boolean,
        val errorCode: String,
        val errorMessage: String?
    )

    fun authorityForPackage(packageName: String): String = "$packageName$FILE_PROVIDER_SUFFIX"

    /**
     * Pure JVM-testable validation of FileProvider authority, content:// URI scheme,
     * ZIP file presence, and `FLAG_GRANT_READ_URI_PERMISSION`.
     */
    fun buildShareSpec(
        packageName: String,
        zipFile: File,
        uriStringResolver: (String, File) -> String
    ): ShareSpec {
        val authority = authorityForPackage(packageName)
        if (!zipFile.exists() || !zipFile.isFile || zipFile.length() <= 0L) {
            return ShareSpec(
                ok = false, action = null, mimeType = null, authority = authority,
                uriString = null, requestedFlags = 0, readPermissionGrantedFlag = false,
                errorCode = "ZIP_FILE_INVALID",
                errorMessage = "ZIP file is missing or empty: ${zipFile.absolutePath}"
            )
        }
        val uriStr = try {
            uriStringResolver(authority, zipFile)
        } catch (e: Exception) {
            return ShareSpec(
                ok = false, action = null, mimeType = null, authority = authority,
                uriString = null, requestedFlags = 0, readPermissionGrantedFlag = false,
                errorCode = "SHARE_URI_ERROR",
                errorMessage = e.message ?: e.javaClass.simpleName
            )
        }
        if (!uriStr.startsWith("content://$authority/")) {
            return ShareSpec(
                ok = false, action = null, mimeType = null, authority = authority,
                uriString = uriStr, requestedFlags = 0, readPermissionGrantedFlag = false,
                errorCode = "UNSAFE_OR_MISMATCHED_URI",
                errorMessage = "Refusing URI not backed by debug FileProvider authority: $uriStr"
            )
        }
        val requiredFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        return ShareSpec(
            ok = true,
            action = Intent.ACTION_SEND,
            mimeType = "application/zip",
            authority = authority,
            uriString = uriStr,
            requestedFlags = requiredFlags,
            readPermissionGrantedFlag = (requiredFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0,
            errorCode = "NONE",
            errorMessage = null
        )
    }

    fun buildShareIntent(
        context: Context,
        zipFile: File,
        sessionId: String,
        zipSha256: String?,
        uriResolver: (Context, String, File) -> Uri = { ctx, auth, f ->
            FileProvider.getUriForFile(ctx, auth, f)
        }
    ): ShareIntentResult {
        val pkg = try { context.packageName } catch (_: Throwable) { "com.onnode.depthpoc" }
        val authority = authorityForPackage(pkg)

        if (!zipFile.exists() || !zipFile.isFile || zipFile.length() <= 0L) {
            return ShareIntentResult(
                ok = false,
                chooserIntent = null,
                sendIntent = null,
                contentUri = null,
                authority = authority,
                requestedFlags = 0,
                readPermissionGrantedFlag = false,
                errorCode = "ZIP_FILE_INVALID",
                errorMessage = "ZIP file is missing or empty: ${zipFile.absolutePath}"
            )
        }

        return try {
            val uri = uriResolver(context, authority, zipFile)
            val requiredFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "OnNode PHASE 8-D.1 Diagnostic Capture ($sessionId)")
                putExtra(
                    Intent.EXTRA_TEXT,
                    "Session: $sessionId\nFile: ${zipFile.name}\nSHA-256: ${zipSha256 ?: "N/A"}\nTag: DEVICE_CAPTURED_UNVERIFIED"
                )
                addFlags(requiredFlags)
                try {
                    clipData = ClipData.newRawUri("OnNode Diagnostic ZIP", uri)
                } catch (_: Throwable) {
                    // Stubbed in local JVM unit tests
                }
            }
            val chooser = Intent.createChooser(sendIntent, "Share OnNode Diagnostic ZIP")?.apply {
                addFlags(requiredFlags)
            }
            val hasReadFlag = (requiredFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
            ShareIntentResult(
                ok = true,
                chooserIntent = chooser,
                sendIntent = sendIntent,
                contentUri = uri,
                authority = authority,
                requestedFlags = requiredFlags,
                readPermissionGrantedFlag = hasReadFlag,
                errorCode = "NONE",
                errorMessage = null
            )
        } catch (e: Exception) {
            ShareIntentResult(
                ok = false,
                chooserIntent = null,
                sendIntent = null,
                contentUri = null,
                authority = authority,
                requestedFlags = 0,
                readPermissionGrantedFlag = false,
                errorCode = "SHARE_URI_ERROR",
                errorMessage = e.message ?: e.javaClass.simpleName
            )
        }
    }
}
