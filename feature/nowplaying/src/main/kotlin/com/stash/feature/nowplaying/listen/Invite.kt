package com.stash.feature.nowplaying.listen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import com.stash.feature.nowplaying.R

/** The Android share sheet with a private session's invite link (`https://…/l/{code}`, an App Link). */
fun shareInvite(context: Context, url: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, context.getString(R.string.invite_share_text, url))
    val chooser = Intent.createChooser(send, context.getString(R.string.invite_friends)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(chooser) }
}

/** Copies the invite link. Android 13+ shows its own clipboard confirmation; older versions get a toast. */
fun copyInvite(context: Context, url: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.invite_clip), url))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, context.getString(R.string.invite_copied), Toast.LENGTH_SHORT).show()
}
