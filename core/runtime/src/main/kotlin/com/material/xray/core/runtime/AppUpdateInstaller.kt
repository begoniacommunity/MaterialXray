package com.material.xray.core.runtime

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.material.xray.core.data.repository.AppUpdateRepository
import com.material.xray.core.data.repository.SettingsRepository
import com.material.xray.core.data.repository.githubMirrorUrls
import com.material.xray.core.model.AppUpdate
import com.material.xray.core.model.profileIdForUid
import com.material.xray.core.network.AppHttpClient
import com.material.xray.core.root.RootShell
import com.material.xray.core.root.shellQuote
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.koin.core.annotation.Singleton

enum class AppUpdateInstallStage {
    ResolvingRelease,
    Connecting,
    Downloading,
    Verifying,
    PreparingInstallation,
    OpeningInstaller,
    InstallingWithRoot,
}

data class AppUpdateInstallProgress(
    val stage: AppUpdateInstallStage,
    val fraction: Float?,
)

@Singleton
class AppUpdateInstaller(
    private val context: Context,
    private val httpClient: AppHttpClient,
    private val repository: AppUpdateRepository,
    private val settingsRepository: SettingsRepository,
    private val rootShell: RootShell,
    private val oemAutostartManager: OemAutostartManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val installMutex = Mutex()
    private val _installProgress = MutableStateFlow<AppUpdateInstallProgress?>(null)
    private val _installPermissionRationaleRequired = MutableStateFlow(false)
    private val updateFile = context.cacheDir.resolve("updates/MaterialXray-update.apk")
    private val currentVersionName = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    @Volatile private var waitingForInstallPermission = false

    val installProgress: StateFlow<AppUpdateInstallProgress?> = _installProgress.asStateFlow()
    val installPermissionRationaleRequired: StateFlow<Boolean> = _installPermissionRationaleRequired.asStateFlow()

    suspend fun install(update: AppUpdate) {
        if (!installMutex.tryLock()) return
        _installProgress.value = AppUpdateInstallProgress(
            stage = AppUpdateInstallStage.ResolvingRelease,
            fraction = null,
        )
        try {
            val downloadUrl = resolveInstallDownloadUrl(update) { repository.checkForUpdate() } ?: return
            val apk = httpClient.use { client -> withContext(ioDispatcher) { downloadApk(client, downloadUrl) } }
            _installProgress.value = AppUpdateInstallProgress(
                stage = AppUpdateInstallStage.PreparingInstallation,
                fraction = null,
            )
            if (settingsRepository.useRootService.first()) {
                installWithRoot(apk)
            } else {
                withContext(Dispatchers.Main) { requestInstall(apk) }
            }
        } finally {
            _installProgress.value = null
            installMutex.unlock()
        }
    }

    fun resumePendingInstall() {
        if (!waitingForInstallPermission || !canRequestPackageInstalls()) return
        waitingForInstallPermission = false
        updateFile.takeIf(File::isFile)?.let(::launchPackageInstaller)
    }

    fun confirmInstallPermissionRationale() {
        _installPermissionRationaleRequired.value = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startActivity(installPermissionIntent())
        } else {
            waitingForInstallPermission = false
            updateFile.takeIf(File::isFile)?.let(::launchPackageInstaller)
        }
    }

    fun dismissInstallPermissionRationale() {
        _installPermissionRationaleRequired.value = false
        waitingForInstallPermission = false
    }

    private fun downloadApk(client: OkHttpClient, officialUrl: String): File {
        var lastFailure: IOException? = null
        for (url in githubMirrorUrls(officialUrl)) {
            try {
                return downloadApkFrom(client, url)
            } catch (error: IOException) {
                lastFailure = error
            }
        }
        throw IOException("All app update download endpoints failed", lastFailure)
    }

    private fun downloadApkFrom(client: OkHttpClient, url: String): File {
        _installProgress.value = AppUpdateInstallProgress(
            stage = AppUpdateInstallStage.Connecting,
            fraction = null,
        )
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "MaterialXray/$currentVersionName")
            .build()
        val parent = updateCacheDirectory()
        val temporaryFile = parent.resolve("${updateFile.name}.download")

        try {
            client.newCall(request).execute().use { response ->
                validateDownloadResponse(response)
                writeApk(response.body.byteStream(), response.body.contentLength(), temporaryFile)
            }
            _installProgress.value = AppUpdateInstallProgress(
                stage = AppUpdateInstallStage.Verifying,
                fraction = null,
            )
            validateApk(temporaryFile)
            replaceCachedApk(temporaryFile)
            return updateFile
        } catch (error: IOException) {
            temporaryFile.delete()
            throw error
        }
    }

    private fun updateCacheDirectory(): File {
        val parent = updateFile.parentFile ?: throw IOException("Update cache is unavailable")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("Unable to create update cache")
        return parent
    }

    private fun validateDownloadResponse(response: Response) {
        if (!response.isSuccessful || !response.request.url.isHttps) {
            throw IOException("App update download failed with HTTP ${response.code}")
        }
    }

    private fun writeApk(input: InputStream, contentLength: Long, destination: File) {
        if (contentLength > MAX_APK_SIZE_BYTES) throw IOException("App update is too large")
        _installProgress.value = AppUpdateInstallProgress(
            stage = AppUpdateInstallStage.Downloading,
            fraction = contentLength.takeIf { it > 0L }?.let { 0f },
        )
        input.use {
            destination.outputStream().use { output -> copyApk(input, output, contentLength) }
        }
    }

    private fun copyApk(input: InputStream, output: OutputStream, contentLength: Long) {
        val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE_BYTES)
        var totalBytes = 0L
        var lastReportedBytes = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) {
                if (contentLength > 0L) {
                    _installProgress.value = AppUpdateInstallProgress(
                        stage = AppUpdateInstallStage.Downloading,
                        fraction = 1f,
                    )
                }
                return
            }
            totalBytes += read
            if (totalBytes > MAX_APK_SIZE_BYTES) throw IOException("App update is too large")
            output.write(buffer, 0, read)
            if (contentLength > 0L && totalBytes - lastReportedBytes >= PROGRESS_UPDATE_BYTES) {
                _installProgress.value = AppUpdateInstallProgress(
                    stage = AppUpdateInstallStage.Downloading,
                    fraction = (totalBytes.toFloat() / contentLength).coerceIn(0f, 1f),
                )
                lastReportedBytes = totalBytes
            }
        }
    }

    private fun validateApk(file: File) {
        @Suppress("DEPRECATION")
        val archivePackage = context.packageManager.getPackageArchiveInfo(file.path, 0)?.packageName
        if (archivePackage != context.packageName) throw IOException("Downloaded file is not a Material Xray APK")
    }

    private fun replaceCachedApk(temporaryFile: File) {
        if (updateFile.exists() && !updateFile.delete()) throw IOException("Unable to replace cached app update")
        if (!temporaryFile.renameTo(updateFile)) throw IOException("Unable to cache app update")
    }

    private fun requestInstall(apk: File) {
        if (!canRequestPackageInstalls()) {
            waitingForInstallPermission = true
            _installPermissionRationaleRequired.value = true
            return
        }
        _installProgress.value = AppUpdateInstallProgress(
            stage = AppUpdateInstallStage.OpeningInstaller,
            fraction = null,
        )
        launchPackageInstaller(apk)
    }

    private fun canRequestPackageInstalls(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
        context.packageManager.canRequestPackageInstalls()

    private fun launchPackageInstaller(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME_TYPE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
    }

    private suspend fun installWithRoot(apk: File) {
        _installProgress.value = AppUpdateInstallProgress(
            stage = AppUpdateInstallStage.InstallingWithRoot,
            fraction = null,
        )
        if (settingsRepository.autoConnect.first() && !oemAutostartManager.prepareForRootUpdate()) {
            throw IOException("Unable to allow automatic startup before updating")
        }
        val result = rootShell.execute(
            command = rootInstallCommand(apk.path, profileIdForUid(Process.myUid())),
            namespace = RootShell.NetworkNamespace.CURRENT,
            timeoutMs = ROOT_INSTALL_TIMEOUT_MILLIS,
        )
        if (!result.isSuccess) {
            throw IOException(result.error.ifBlank { result.output.ifBlank { "Root package installation failed" } })
        }
    }

    private fun installPermissionIntent(): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        "package:${context.packageName}".toUri(),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private companion object {
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        const val MAX_APK_SIZE_BYTES = 200L * 1024 * 1024
        const val DOWNLOAD_BUFFER_SIZE_BYTES = 16 * 1024
        const val PROGRESS_UPDATE_BYTES = 256 * 1024L
        const val ROOT_INSTALL_TIMEOUT_MILLIS = 120_000L
    }
}

internal suspend fun resolveInstallDownloadUrl(
    cachedUpdate: AppUpdate,
    refreshLatestUpdate: suspend () -> AppUpdate?,
): String? {
    val latestUpdate = try {
        refreshLatestUpdate()
    } catch (error: IOException) {
        return cachedUpdate.apkDownloadUrl ?: throw error
    } ?: return null
    return latestUpdate.apkDownloadUrl
        ?: cachedUpdate.apkDownloadUrl
        ?: throw IOException("App update did not include an APK download URL")
}

internal fun rootInstallCommand(apkPath: String, userId: Int): String {
    val source = shellQuote(apkPath)
    val target = shellQuote("/data/local/tmp/MaterialXray-update.apk")
    val targetUserId = userId.coerceAtLeast(0)
    return "cp $source $target && chmod 0644 $target && pm install -r --user $targetUserId $target; " +
        "status=\$?; rm -f $target; test \$status -eq 0"
}
