package com.xnotes.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.xnotes.R
import com.xnotes.platform.AppUpdate
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * "Update app": looks on GitHub for a newer version of this build, downloads it and hands it to
 * Android, which asks before installing. Nothing is looked for until it is tapped. Leaving the page stops it.
 */
@Composable
internal fun UpdateButton() {
    val ctx = LocalContext.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf("") }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledButton(XnotesIcons.download, stringResource(R.string.update_app), enabled = !busy) {
            busy = true
            line = ctx.getString(R.string.update_looking)
            scope.launch {
                line = try {
                    update(ctx) { line = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("xnotes.update", "no update: $e")
                    ctx.getString(
                        when {
                            e is AppUpdate.Refused || e !is IOException -> R.string.update_failed
                            else -> R.string.update_failed_connection
                        },
                    )
                } finally {
                    busy = false
                }
            }
        }
        if (line.isNotEmpty()) {
            Spacer(androidx.compose.ui.Modifier.height(8.dp))
            Text(line, color = palette.textDim.toComposeColor(), fontSize = 12.sp, textAlign = TextAlign.Center)
        }
    }
}

/** Finds, downloads and offers the update, telling [say] how far it is; returns the line to leave on the page. */
private suspend fun update(ctx: Context, say: (String) -> Unit): String {
    val github = AppUpdate()
    val here = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) here.longVersionCode else @Suppress("DEPRECATION") here.versionCode.toLong()
    val release = withContext(Dispatchers.IO) { github.newest() }
    if (release == null || release.code <= installed) return ctx.getString(R.string.update_none)

    // One name, so an update never installed is replaced by the next rather than kept beside it.
    val apk = File(File(ctx.cacheDir, "update").apply { mkdirs() }, "xnotes.apk")
    say(ctx.getString(R.string.update_downloading, release.version, 0))
    withContext(Dispatchers.IO) {
        var shown = 0
        github.download(release, apk) { got ->
            ensureActive()
            val percent = (got * 100 / release.size).toInt()
            if (percent != shown) {
                shown = percent
                launch(Dispatchers.Main) { say(ctx.getString(R.string.update_downloading, release.version, percent)) }
            }
        }
    }
    @Suppress("DEPRECATION")
    val inside = ctx.packageManager.getPackageArchiveInfo(apk.path, 0)
    if (inside?.packageName != ctx.packageName) {
        apk.delete()
        return ctx.getString(R.string.update_other_app)
    }
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
    ctx.startActivity(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    val ready = ctx.getString(R.string.update_ready, release.version)
    return if (release.notes.isEmpty()) ready else "$ready\n${release.notes}"
}
