package com.openminis.app.proactive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.openminis.app.logging.AppLogger

/** 一条短信收件箱记录。只在内存中用于当次模型请求，不落盘。 */
data class SmsInput(
    val id: Long,
    val address: String,
    val body: String,
    val dateMs: Long,
)

/**
 * 读取短信收件箱中 `cutoffMs` 之后的短信，供晨间总结使用。
 * 无 `READ_SMS` 权限时静默返回空列表——调用方不把未授权当失败。
 */
object SmsInboxReader {

    private const val TAG = "SmsInboxReader"
    const val MAX_MESSAGES = 100
    const val MAX_BODY_CHARS = 500

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    fun readSince(
        context: Context,
        cutoffMs: Long,
        limit: Int = MAX_MESSAGES,
    ): List<SmsInput> {
        if (!hasPermission(context)) {
            AppLogger.info(TAG, "READ_SMS not granted; skipping sms source")
            return emptyList()
        }
        return runCatching {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
            )
            val out = ArrayList<SmsInput>()
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                "${Telephony.Sms.DATE} >= ?",
                arrayOf(cutoffMs.toString()),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                val addrIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                while (cursor.moveToNext() && out.size < limit) {
                    out += SmsInput(
                        id = cursor.getLong(idIdx),
                        address = cursor.getString(addrIdx).orEmpty(),
                        body = cursor.getString(bodyIdx).orEmpty(),
                        dateMs = cursor.getLong(dateIdx),
                    )
                }
            }
            toCandidates(out, cutoffMs, limit)
        }.onFailure {
            AppLogger.warning(TAG, "sms read failed: ${it.message}")
        }.getOrDefault(emptyList())
    }

    internal fun toCandidates(
        messages: List<SmsInput>,
        cutoffMs: Long,
        limit: Int = MAX_MESSAGES,
        maxBodyChars: Int = MAX_BODY_CHARS,
    ): List<SmsInput> = messages
        .filter { it.dateMs >= cutoffMs }
        .sortedByDescending { it.dateMs }
        .take(limit)
        .map { it.copy(body = it.body.take(maxBodyChars)) }
}
