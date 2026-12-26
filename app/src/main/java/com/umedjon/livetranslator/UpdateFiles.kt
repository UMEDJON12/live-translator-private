package com.umedjon.livetranslator

import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import com.android.apksig.ApkVerifier
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

const val UPDATE_FOLDER = "Download/Live Translator"
fun Context.readUpdate(json: String): Update? = if (json.isBlank()) null else runCatching {
    Update.parse(json,packageName,BuildConfig.VERSION_CODE.toLong(),Build.VERSION.SDK_INT)
}.onFailure { Diagnostics.log(Event.UPDATE_ERROR,"parse",it) }.getOrNull()
val Context.savedUpdate get() = readUpdate(value("savedRelease"))
fun Context.partial(info: Update) = File(filesDir,"updates/${info.hash}.part.apk")

object UpdateFiles {
    fun verify(c: Context, file: File, info: Update) {
        require(file.length() in 1..MAX_APK && (info.size == 0L || info.size == file.length()))
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                digest.update(buffer,0,n)
            }
        }
        require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == info.hash)
        val pm = c.packageManager
        val apk = requireNotNull(pm.getPackageArchiveInfo(file.path,0))
        val installed = pm.getPackageInfo(c.packageName,PackageManager.GET_SIGNING_CERTIFICATES)
        require(apk.packageName == c.packageName && apk.longVersionCode == info.code && apk.longVersionCode > installed.longVersionCode)
        val result = ApkVerifier.Builder(file).setMinCheckedPlatformVersion(29)
            .setMaxCheckedPlatformVersion(Build.VERSION.SDK_INT).build().verify()
        require(result.isVerified && result.signerCertificates.single().encoded.contentEquals(
            installed.signingInfo!!.apkContentsSigners.single().toByteArray()))
    }

    private fun copy(input: InputStream, output: OutputStream, size: Long, checkActive: ()->Unit) {
        val buffer = ByteArray(65536)
        var length = 0L
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            length += count
            require(length <= size && length <= MAX_APK)
            output.write(buffer,0,count)
        }
        require(length == size)
    }

    fun publish(c: Context, file: File, info: Update, checkActive: ()->Unit) {
        val resolver = c.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,info.filename)
            put(MediaStore.MediaColumns.MIME_TYPE,"application/vnd.android.package-archive")
            put(MediaStore.MediaColumns.RELATIVE_PATH,UPDATE_FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values))
        var success = false
        try {
            checkNotNull(resolver.openOutputStream(uri,"w")).use { out ->
                file.inputStream().use { copy(it,out,file.length(),checkActive) }
            }
            checkActive()
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) }
            check(resolver.update(uri,ready,null,null) == 1)
            check(c.prefs.edit().putString("savedUri",uri.toString()).putString("savedRelease",info.json)
                .putLong("savedLength",file.length()).commit())
            success = true
        } finally {
            if (!success) runCatching { resolver.delete(uri,null,null) }.onFailure { Diagnostics.log(Event.UPDATE_ERROR,"delete",it) }
        }
    }

    // The public file can change. Verify an isolated copy and install from this same copy.
    fun snapshot(c: Context, info: Update): File {
        val uri = Uri.parse(c.value("savedUri"))
        require(uri.scheme=="content" && uri.authority == MediaStore.AUTHORITY)
        val target = File.createTempFile("live-",".apk",c.cacheDir)
        try {
            requireNotNull(c.contentResolver.openInputStream(uri)).use { input ->
                target.outputStream().use { copy(input,it,c.prefs.getLong("savedLength",0L)) {} }
            }
            verify(c,target,info)
            return target
        } catch (e: Exception) { target.delete(); throw e }
    }

    fun open(a: Activity) {
        val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents","primary:$UPDATE_FOLDER")
        runCatching {
            a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,DocumentsContract.Document.MIME_TYPE_DIR)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure {
            Diagnostics.log(Event.UPDATE_ERROR,"openFolder",it)
            runCatching { a.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                .onFailure { e -> Diagnostics.log(Event.UPDATE_ERROR,"downloads",e) }
            Toast.makeText(a,a.tr("Откройте папку","Open folder")+" $UPDATE_FOLDER",Toast.LENGTH_LONG).show()
        }
    }
}
