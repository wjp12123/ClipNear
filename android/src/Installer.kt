package app.clipnear

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import java.io.File

const val APK_TYPE="application/vnd.android.package-archive"

fun Context.fetchUpdate(release:Release,local:Boolean):Uri {
    val file=File.createTempFile("clipnear-", ".apk",cacheDir)
    try {
        file.outputStream().use {
            if(local) Remote.localUpdate(release,it) else downloadPackage(release,it)
        }
        val flags=PackageManager.GET_SIGNING_CERTIFICATES
        val installed=packageManager.getPackageInfo(packageName,flags)
        val candidate=requireNotNull(packageManager.getPackageArchiveInfo(file.path,flags))
        val signers=requireNotNull(installed.signingInfo).apkContentsSigners
        val incoming=requireNotNull(candidate.signingInfo).apkContentsSigners
        require(matchesUpdate(release,installed.longVersionCode,packageName,candidate.packageName,
            candidate.longVersionCode,candidate.versionName,signers.isNotEmpty() && signers.contentEquals(incoming)))

        // Publish only the verified APK. It remains available if installation is cancelled.
        val values=ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME,"ClipNear-${release.version}.apk")
            put(MediaStore.Downloads.MIME_TYPE,APK_TYPE)
            put(MediaStore.Downloads.IS_PENDING,1)
        }
        val uri=checkNotNull(contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values))
        try {
            checkNotNull(contentResolver.openOutputStream(uri)).use { output ->
                file.inputStream().use { it.copyTo(output) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING,0)
            check(contentResolver.update(uri,values,null,null)==1)
            return uri
        } catch(e:Exception) {
            contentResolver.delete(uri,null,null)
            throw e
        }
    } finally { file.delete() }
}
