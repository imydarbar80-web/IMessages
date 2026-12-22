@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.example.imessages

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.role.RoleManager
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.PhoneLookup
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

const val REFRESH = "com.example.imessages.REFRESH"

data class Msg(val id: Long, val thread: Long, val address: String, val body: String,
               val date: Long, val type: Int, val read: Boolean, val status: Int)
data class Store(val messages: List<Msg> = emptyList(), val names: Map<String, String> = emptyMap())

fun Context.refresh() = sendBroadcast(Intent(REFRESH).setPackage(packageName))
fun Context.isDefaultSms() = Telephony.Sms.getDefaultSmsPackage(this) == packageName

fun contactName(c: Context, number: String): String = runCatching {
    val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
    c.contentResolver.query(uri, arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
}.getOrNull() ?: number

fun loadStore(c: Context): Store = runCatching {
    val list = mutableListOf<Msg>()
    val cols = arrayOf("_id", "thread_id", "address", "body", "date", "type", "read", "status")
    c.contentResolver.query(Telephony.Sms.CONTENT_URI, cols, null, null, "date DESC")?.use {
        while (it.moveToNext()) list += Msg(it.getLong(0), it.getLong(1), it.getString(2).orEmpty(),
            it.getString(3).orEmpty(), it.getLong(4), it.getInt(5), it.getInt(6) == 1, it.getInt(7))
    }
    Store(list, list.map { it.address }.distinct().associateWith { contactName(c, it) })
}.getOrDefault(Store())

fun searchContacts(c: Context, q: String): List<Pair<String, String>> = if (q.isBlank()) emptyList() else runCatching {
    val out = mutableListOf<Pair<String, String>>()
    val uri = Uri.withAppendedPath(Phone.CONTENT_FILTER_URI, Uri.encode(q))
    c.contentResolver.query(uri, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER), null, null, null)?.use {
        while (it.moveToNext() && out.size < 20) out += it.getString(0).orEmpty() to it.getString(1).orEmpty()
    }
    out.distinct()
}.getOrDefault(emptyList())

fun sendSms(c: Context, to: String, body: String): Boolean {
    if (!c.isDefaultSms() || to.isBlank() || body.isBlank()) return false
    return runCatching {
        val values = ContentValues().apply {
            put("address", to); put("body", body); put("date", System.currentTimeMillis())
            put("type", Telephony.Sms.MESSAGE_TYPE_OUTBOX); put("read", 1)
        }
        val uri = c.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)!!
        fun pending(action: String) = PendingIntent.getBroadcast(c, 0,
            Intent(action, uri, c, StatusReceiver::class.java),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            val sms = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(SmsManager::class.java)
                      else SmsManager.getDefault()
            val parts = sms.divideMessage(body)
            val sent = pending("SENT")
            val delivered = pending("DELIVERED")
            sms.sendMultipartTextMessage(to, null, parts,
                ArrayList(parts.map { sent }), ArrayList(parts.map { delivered }))
        } catch (e: Exception) {
            c.contentResolver.update(uri, ContentValues().apply { put("type", Telephony.Sms.MESSAGE_TYPE_FAILED) }, null, null)
        }
        c.refresh()
    }.isSuccess
}

class StatusReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val uri = i.data ?: return
        val v = ContentValues()
        if (i.action == "SENT") {
            if (resultCode == Activity.RESULT_OK) {
                v.put("type", Telephony.Sms.MESSAGE_TYPE_SENT)
                c.contentResolver.update(uri, v, "type=${Telephony.Sms.MESSAGE_TYPE_OUTBOX}", null)
            } else {
                v.put("type", Telephony.Sms.MESSAGE_TYPE_FAILED)
                c.contentResolver.update(uri, v, null, null)
            }
        } else {
            val pdu = i.getByteArrayExtra("pdu") ?: return
            if (SmsMessage.createFromPdu(pdu, i.getStringExtra("format"))?.status == 0) {
                v.put("status", Telephony.Sms.STATUS_COMPLETE)
                c.contentResolver.update(uri, v, null, null)
            }
        }
        c.refresh()
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(i)
        val from = parts.firstOrNull()?.displayOriginatingAddress ?: return
        val body = parts.joinToString("") { it.displayMessageBody.orEmpty() }
        c.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, ContentValues().apply {
            put("address", from); put("body", body); put("date", System.currentTimeMillis()); put("read", 0)
        })
        c.refresh()
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sms", "Messages", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(c, from.hashCode(),
            Intent(Intent.ACTION_VIEW, Uri.fromParts("smsto", from, null), c, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(from.hashCode(), Notification.Builder(c, "sms")
            .setSmallIcon(android.R.drawable.sym_action_chat).setContentTitle(contactName(c, from))
            .setContentText(body).setContentIntent(open).setAutoCancel(true).build())
    }
}

class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Toast.makeText(c, "MMS received. This app cannot download it.", Toast.LENGTH_LONG).show()
    }
}

class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val to = intent?.data?.schemeSpecificPart?.substringBefore('?').orEmpty()
        sendSms(this, to, intent?.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
