package mobile.racemaster.appupdate

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File

/** Whether Android will let this app hand an APK to the package installer. Off until the user (or the lock-down
 *  script, scripts/lockdown-xcover4.sh) allows "install unknown apps" for this app. */
fun Context.canInstallApks(): Boolean = packageManager.canRequestPackageInstalls()

/** Opens Android's own "install unknown apps" switch for this app, for when [canInstallApks] is false. */
fun Context.allowInstallIntent(): Intent =
    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

/** The package installer's own confirm screen for the verified APK [file] (under cache/updates/, see res/xml/file_paths.xml).
 *  Installing replaces the app, which stops every process of it, including Bluetooth and the Mule/peer services. */
fun Context.installIntent(file: File): Intent {
    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    return Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
}
