package com.streamer.android.ui.util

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
        val uri = Uri.parse(streamUrl)
        val intent = Intent(Intent.ACTION_VIEW).apply {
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
                context.startActivity(intent)
            } else {
                val chooser = Intent.createChooser(intent, "Open stream with…").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
            }
        } catch (_: Exception) {
            // Fallback to generic chooser if specific package isn't installed
            if (preferredPackage != null) {
                launchExternalPlayer(context, streamUrl, title, null)
            } else {
                Toast.makeText(
                    context,
                    "No compatible external video player found on this device",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun shareOrCastStream(context: Context, streamUrl: String, title: String) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, streamUrl)
        }
        val chooser = Intent.createChooser(shareIntent, "Cast or send stream URL").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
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
