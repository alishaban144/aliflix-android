package com.aliflix.app.update

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.aliflix.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

internal object ApkShareHelper {
    private const val SHARED_DIR = "shared"
    private const val APK_MIME = "application/vnd.android.package-archive"

    suspend fun prepareInstalledApk(context: Context): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val sourcePath = context.applicationInfo?.sourceDir?.takeIf(String::isNotBlank)
                ?: error("APK unavailable")
            val sourceFile = File(sourcePath)
            check(sourceFile.isFile && sourceFile.length() > 0L) { "APK unavailable" }

            val dir = File(context.cacheDir, SHARED_DIR).apply { mkdirs() }
            val safeVersion = BuildConfig.VERSION_NAME.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val targetName = "Aliflix-$safeVersion.apk"
            val targetFile = File(dir, targetName)

            dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("Aliflix-") && it.name.endsWith(".apk") && it.name != targetName }
                ?.forEach { runCatching { it.delete() } }

            if (targetFile.isFile && targetFile.length() == sourceFile.length() &&
                targetFile.lastModified() >= sourceFile.lastModified()
            ) {
                return@runCatching targetFile
            }

            val temp = File(dir, "$targetName.part")
            try {
                sourceFile.inputStream().buffered(64 * 1024).use { input ->
                    temp.outputStream().buffered(64 * 1024).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (targetFile.exists()) targetFile.delete()
                check(temp.renameTo(targetFile)) { "APK copy failed" }
                targetFile.setLastModified(sourceFile.lastModified())
                targetFile
            } catch (error: Throwable) {
                temp.delete()
                throw error
            }
        }
    }

    fun buildShareChooserIntent(
        context: Context,
        apkFile: File,
        uriProvider: (Context, String, File) -> android.net.Uri = FileProvider::getUriForFile,
    ): Intent {
        val uri = uriProvider(context, "${context.packageName}.update-files", apkFile)
        val label = apkFile.nameWithoutExtension
        val send = Intent(Intent.ACTION_SEND).apply {
            type = APK_MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, label)
            putExtra(Intent.EXTRA_TITLE, apkFile.name)
            clipData = ClipData.newRawUri(apkFile.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, label).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    suspend fun shareInstalledApk(context: Context): Result<Unit> {
        val staged = prepareInstalledApk(context).getOrElse { return Result.failure(it) }
        return withContext(Dispatchers.Main.immediate) {
            runCatching {
                context.startActivity(buildShareChooserIntent(context, staged))
                Unit
            }
        }
    }
}
