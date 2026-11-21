package com.streamer.android.ui.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

object ExternalPlayerHelper {

    fun launchExternalPlayer(
        context: Context,
        streamUrl: String,
        title: String,
        preferredPackage: String? = null
    ) {
        val cleanUrl = streamUrl.trim()
        if (cleanUrl.isBlank()) {
            Toast.makeText(context, "الرابط غير متاح للتشغيل الخارجي", Toast.LENGTH_SHORT).show()
            return
        }

        val uri = Uri.parse(cleanUrl)

        if (cleanUrl.startsWith("magnet:", ignoreCase = true)) {
            val magnetIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(magnetIntent)
                return
            } catch (_: Exception) {
                copyToClipboard(context, cleanUrl, "تم نسخ رابط المغناطيس (Magnet) — اضغط «تشغيل» للمشاهدة داخل التطبيق")
                return
            }
        }

        val videoIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            putExtra("title", title)
            putExtra(Intent.EXTRA_TITLE, title)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!preferredPackage.isNullOrBlank()) {
                setPackage(preferredPackage)
            }
        }

        try {
            if (preferredPackage != null) {
                context.startActivity(videoIntent)
            } else {
                val chooser = Intent.createChooser(videoIntent, "فتح البث عبر…").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
            }
        } catch (_: Exception) {
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(browserIntent)
            } catch (_: Exception) {
                copyToClipboard(context, cleanUrl, "تم نسخ رابط البث إلى الحافظة")
            }
        }
    }

    fun shareOrCastStream(context: Context, streamUrl: String, title: String) {
        val cleanUrl = streamUrl.trim()
        if (cleanUrl.isBlank()) return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, cleanUrl)
        }
        val chooser = Intent.createChooser(shareIntent, "مشاركة أو بث الرابط").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
    }

    fun copyToClipboard(context: Context, text: String, toastMessage: String) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Stream URL", text))
            Toast.makeText(context, toastMessage, Toast.LENGTH_LONG).show()
        }
    }

    fun openWebUrl(context: Context, url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
