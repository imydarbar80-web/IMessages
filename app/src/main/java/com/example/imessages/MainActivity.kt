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
open class MainActivity : ComponentActivity() {
    private var tick by mutableIntStateOf(0)
    private var target by mutableStateOf<Pair<String, String>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handle(intent)
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(if (dark) darkColorScheme(primary = Blue) else lightColorScheme(primary = Blue)) {
                Surface(color = if (dark) Color.Black else Color.White, contentColor = if (dark) Color.White else Color.Black) {
                    DisposableEffect(Unit) {
                        val receiver = object : BroadcastReceiver() {
                            override fun onReceive(c: Context, i: Intent) { tick++ }
                        }
                        ContextCompat.registerReceiver(this@MainActivity, receiver, IntentFilter(REFRESH),
                            ContextCompat.RECEIVER_NOT_EXPORTED)
                        onDispose { unregisterReceiver(receiver) }
                    }
                    App(tick, target) { target = null }
                }
            }
        }
    }
    override fun onResume() { super.onResume(); tick++ }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }
    private fun handle(i: Intent) {
        if (i.action == Intent.ACTION_MAIN) return
        val number = i.data?.schemeSpecificPart?.substringBefore('?').orEmpty()
        val body = i.getStringExtra("sms_body") ?: i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
        target = number to body
    }
}
class ComposeSmsActivity : MainActivity()

val Blue = Color(0xFF0A84FF)
val Red = Color(0xFFFF3B30)
val Grey = Color(0xFF8E8E93)

@Composable
fun Modifier.glass(shape: Shape = CircleShape): Modifier {
    val dark = isSystemInDarkTheme()
    val rim = if (dark) listOf(Color.White.copy(0.45f), Color.White.copy(0.10f))
              else listOf(Color.White, Color(0xFFD4D4DC))
    return shadow(8.dp, shape).clip(shape)
        .background((if (dark) Color(0xFF2C2C2E) else Color.White).copy(alpha = 0.90f))
        .border(1.5.dp, Brush.verticalGradient(rim), shape)
}

@Composable
fun GlassButton(onClick: () -> Unit, content: @Composable () -> Unit) =
    Box(Modifier.defaultMinSize(44.dp, 44.dp).glass().clickable(onClick = onClick).padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center) { content() }

@Composable
fun Avatar(name: String, size: Dp) = Box(
    Modifier.size(size).clip(CircleShape).background(Brush.verticalGradient(listOf(Color(0xFFA5ABB9), Color(0xFF858A96)))),
    contentAlignment = Alignment.Center) {
    val initials = name.split(" ").filter { it.firstOrNull()?.isLetter() == true }.take(2).joinToString("") { it.take(1) }
    Text(initials.uppercase().ifEmpty { "#" }, color = Color.White, fontSize = (size.value * 0.38f).sp, fontWeight = FontWeight.SemiBold)
}

@Composable
fun BoxScope.Scrim(top: Boolean, height: Dp) {
    val bg = MaterialTheme.colorScheme.let { if (isSystemInDarkTheme()) Color.Black else Color.White }
    val colors = listOf(bg, bg.copy(0.95f), bg.copy(0f))
    Box(Modifier.align(if (top) Alignment.TopCenter else Alignment.BottomCenter).fillMaxWidth().height(height)
        .background(Brush.verticalGradient(if (top) colors else colors.reversed())))
}

fun fmt(pattern: String, t: Long): String = SimpleDateFormat(pattern, Locale.getDefault()).format(Date(t))
fun daysAgo(t: Long): Int {
    fun midnight(x: Long) = Calendar.getInstance().apply {
        timeInMillis = x; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    return ((midnight(System.currentTimeMillis()) - midnight(t)) / 86_400_000.0).roundToInt()
}
fun dayLabel(t: Long) = when (daysAgo(t)) {
    0 -> "Today"; 1 -> "Yesterday"; in 2..6 -> fmt("EEEE", t); else -> fmt("d MMM yyyy", t)
}

@Composable
fun App(tick: Int, target: Pair<String, String>?, consumed: () -> Unit) {
    val context = LocalContext.current
    val store by produceState(Store(), tick) { value = withContext(Dispatchers.IO) { loadStore(context) } }
    var chat by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var composing by remember { mutableStateOf(false) }
    LaunchedEffect(target) {
        target?.let { (number, body) ->
            draft = body
            if (number.isBlank()) composing = true else chat = number
            consumed()
        }
    }
    val open = chat
    if (open == null) Conversations(store, tick, { draft = ""; chat = it }, { draft = ""; composing = true })
    else {
        BackHandler { chat = null }
        key(open) { Chat(open, store, draft) { chat = null } }
    }
    if (composing) NewMessage({ composing = false }) { composing = false; chat = it }
}

@Composable
fun Conversations(store: Store, tick: Int, open: (String) -> Unit, compose: () -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var doomed by remember { mutableStateOf(setOf<Long>()) }
    val threads = remember(store, query) {
        store.messages.groupBy { it.thread }.values.filter { list ->
            val address = list.first().address
            query.isBlank() || address.contains(query, true) || store.names[address].orEmpty().contains(query, true) ||
                list.any { it.body.contains(query, true) }
        }
    }
    BackHandler(editing) { editing = false; selected = emptySet() }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(top = 64.dp, bottom = 120.dp)) {
            item {
                Text("Messages", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 34.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp)
                SetupBanner(tick)
            }
            items(threads, key = { it.first().thread }) { list ->
                val m = list.first()
                ConversationRow(m, store.names[m.address] ?: m.address, list.any { !it.read }, editing,
                    m.thread in selected, onDelete = { doomed = setOf(m.thread) }) {
                    if (editing) selected = if (m.thread in selected) selected - m.thread else selected + m.thread
                    else open(m.address)
                }
            }
        }
        Scrim(true, 110.dp)
        Scrim(false, 110.dp)
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween) {
            GlassButton({ editing = !editing; selected = emptySet() }) {
                Text(if (editing) "Done" else "Edit", fontWeight = FontWeight.Medium)
            }
            GlassButton(compose) {
                val ink = LocalContentColor.current
                Canvas(Modifier.size(22.dp)) {
                    val u = size.width / 22f
                    fun line(a: Float, b: Float, c: Float, d: Float, w: Float = 1.8f) =
                        drawLine(ink, Offset(a * u, b * u), Offset(c * u, d * u), w * u, StrokeCap.Round)
                    line(3f, 5f, 11f, 5f); line(3f, 5f, 3f, 20f); line(3f, 20f, 18f, 20f); line(18f, 20f, 18f, 12f)
                    line(9f, 14f, 19f, 4f, 3.2f)
                }
            }
        }
        val bottom = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding()
            .padding(horizontal = 20.dp, vertical = 10.dp).fillMaxWidth().height(52.dp).glass()
        if (editing) Box(bottom.clickable(enabled = selected.isNotEmpty()) { doomed = selected }, Alignment.Center) {
            Text("Delete (${selected.size})", color = if (selected.isEmpty()) Grey else Red, fontWeight = FontWeight.SemiBold)
        } else Row(bottom.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Search, null, tint = Grey)
            Spacer(Modifier.width(8.dp))
            Field(query, { query = it }, "Search", Modifier.weight(1f), singleLine = true)
        }
    }
    if (doomed.isNotEmpty()) AlertDialog(
        onDismissRequest = { doomed = emptySet() },
        title = { Text("Delete ${doomed.size} conversation(s)?") },
        text = { Text("This permanently removes their SMS messages from this phone.") },
        confirmButton = {
            TextButton({
                if (context.isDefaultSms()) {
                    context.contentResolver.delete(Telephony.Sms.CONTENT_URI, "thread_id IN (${doomed.joinToString()})", null)
                    context.refresh()
                } else Toast.makeText(context, "Set as default SMS app first", Toast.LENGTH_SHORT).show()
                doomed = emptySet(); selected = emptySet(); editing = false
            }) { Text("Delete", color = Red) }
        },
        dismissButton = { TextButton({ doomed = emptySet() }) { Text("Cancel") } })
}

@Composable
fun SetupBanner(tick: Int) {
    val context = LocalContext.current
    val permissions = remember {
        listOfNotNull(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS,
            Manifest.permission.RECEIVE_MMS, Manifest.permission.READ_CONTACTS,
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null).toTypedArray()
    }
    var result by remember { mutableIntStateOf(0) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        result++; context.refresh()
    }
    val role = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { ask.launch(permissions) }
    val ready = remember(tick, result) {
        context.isDefaultSms() && permissions.all { context.checkSelfPermission(it) == 0 }
    }
    if (!ready) Row(Modifier.padding(16.dp).fillMaxWidth().glass(RoundedCornerShape(22.dp)).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("Finish setting up Messages", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
        Button({
            val manager = context.getSystemService(RoleManager::class.java)
            if (manager.isRoleHeld(RoleManager.ROLE_SMS)) ask.launch(permissions)
            else role.launch(manager.createRequestRoleIntent(RoleManager.ROLE_SMS))
        }) { Text("Set Default") }
    }
}

@Composable
fun ConversationRow(m: Msg, name: String, unread: Boolean, editing: Boolean, checked: Boolean,
                    onDelete: () -> Unit, onClick: () -> Unit) {
    val reveal = with(LocalDensity.current) { 88.dp.toPx() }
    val x = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(editing) { x.snapTo(0f) }
    Box(Modifier.fillMaxWidth().height(80.dp)) {
        if (x.value < 0f) Box(Modifier.align(Alignment.CenterEnd).padding(end = 10.dp).size(70.dp, 48.dp)
            .clip(CircleShape).background(Red).clickable { scope.launch { x.animateTo(0f) }; onDelete() },
            Alignment.Center) { Icon(Icons.Default.Delete, "Delete", tint = Color.White) }
        Row(Modifier.offset { IntOffset(x.value.roundToInt(), 0) }.fillMaxSize()
            .background(MaterialTheme.colorScheme.let { if (isSystemInDarkTheme()) Color.Black else Color.White })
            .draggable(rememberDraggableState { d -> scope.launch { x.snapTo((x.value + d).coerceIn(-reveal, 0f)) } },
                Orientation.Horizontal, enabled = !editing,
                onDragStopped = { x.animateTo(if (x.value < -reveal / 2) -reveal else 0f) })
            .clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(22.dp), Alignment.Center) {
                if (unread) Box(Modifier.size(10.dp).background(Blue, CircleShape))
            }
            if (editing) Checkbox(checked, { onClick() })
            Avatar(name, 52.dp)
            Box(Modifier.padding(start = 12.dp).fillMaxSize()) {
                Column(Modifier.align(Alignment.CenterStart).padding(end = 14.dp)) {
                    Row {
                        Text(name, Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text((if (daysAgo(m.date) == 0) fmt("H:mm", m.date) else dayLabel(m.date)) + "  ›",
                            color = Grey, fontSize = 14.sp)
                    }
                    Text(m.body, color = Grey, fontSize = 14.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider(Modifier.align(Alignment.BottomCenter), 0.5.dp, Grey.copy(0.35f))
            }
        }
    }
}

@Composable
fun Field(value: String, change: (String) -> Unit, hint: String, modifier: Modifier, singleLine: Boolean = false) =
    BasicTextField(value, change, modifier, singleLine = singleLine, maxLines = if (singleLine) 1 else 5,
        textStyle = TextStyle(color = LocalContentColor.current, fontSize = 16.sp), cursorBrush = SolidColor(Blue),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, color = Grey, fontSize = 16.sp); inner() } })

@Composable
fun Chat(address: String, store: Store, initial: String, back: () -> Unit) {
    val context = LocalContext.current
    val thread = remember(address, store) {
        runCatching { Telephony.Threads.getOrCreateThreadId(context, address) }.getOrDefault(-1L)
    }
    val messages = store.messages.filter { it.thread == thread || it.address == address }
    val name = store.names[address] ?: remember(address) { contactName(context, address) }
    var text by remember { mutableStateOf(initial) }
    val latestOut = messages.firstOrNull { it.type != Telephony.Sms.MESSAGE_TYPE_INBOX }?.id
    LaunchedEffect(messages) {
        if (context.isDefaultSms() && messages.any { !it.read }) {
            context.contentResolver.update(Telephony.Sms.CONTENT_URI,
                ContentValues().apply { put("read", 1) }, "thread_id=$thread AND read=0", null)
            context.refresh()
        }
    }

    Box(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth().statusBarsPadding(), reverseLayout = true,
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 76.dp, bottom = 8.dp)) {
                itemsIndexed(messages, key = { _, m -> m.id }) { i, m ->
                    val older = messages.getOrNull(i + 1)
                    val newer = messages.getOrNull(i - 1)
                    val mine = m.type != Telephony.Sms.MESSAGE_TYPE_INBOX
                    val header = older == null || m.date - older.date > 900_000 || daysAgo(m.date) != daysAgo(older.date)
                    val tail = newer == null || newer.type != m.type || newer.date - m.date > 300_000
                    Column(Modifier.fillMaxWidth().padding(bottom = if (tail) 8.dp else 2.dp),
                        horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                        if (header) Text("${dayLabel(m.date)} ${fmt("H:mm", m.date)}",
                            Modifier.align(Alignment.CenterHorizontally).padding(10.dp), color = Grey, fontSize = 12.sp)
                        Bubble(m, mine, tail)
                        val status = when {
                            m.type == Telephony.Sms.MESSAGE_TYPE_FAILED -> "Not Delivered"
                            m.id != latestOut -> null
                            m.type == Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "Sending…"
                            m.status == Telephony.Sms.STATUS_COMPLETE -> "Delivered"
                            else -> "Sent"
                        }
                        status?.let { Text(it, color = if (it == "Not Delivered") Red else Grey, fontSize = 11.sp) }
                    }
                }
            }
            Row(Modifier.navigationBarsPadding().padding(10.dp), verticalAlignment = Alignment.Bottom) {
                Box(Modifier.size(40.dp).glass().clickable {
                    Toast.makeText(context, "Attachments need MMS, which is not supported", Toast.LENGTH_SHORT).show()
                }, Alignment.Center) { Icon(Icons.Default.Add, "Add") }
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f).heightIn(min = 40.dp).glass(RoundedCornerShape(22.dp))
                    .padding(horizontal = 16.dp, vertical = 9.dp), Alignment.CenterStart) {
                    Field(text, { text = it }, "Text Message · SMS", Modifier.fillMaxWidth())
                }
                AnimatedVisibility(text.isNotBlank()) {
                    Box(Modifier.padding(start = 8.dp).size(40.dp).clip(CircleShape).background(Blue).clickable {
                        if (sendSms(context, address, text)) text = ""
                        else Toast.makeText(context, "Could not send. Check default app setup.", Toast.LENGTH_SHORT).show()
                    }, Alignment.Center) { Text("↑", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }
        Scrim(true, 130.dp)
        Box(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Box(Modifier.align(Alignment.CenterStart)) { GlassButton(back) { Text("‹", fontSize = 30.sp) } }
            Row(Modifier.align(Alignment.Center).widthIn(max = 230.dp).glass().padding(start = 4.dp, end = 14.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Avatar(name, 36.dp)
                Text(name, Modifier.padding(start = 8.dp), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Box(Modifier.align(Alignment.CenterEnd)) {
                GlassButton({ context.startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", address, null))) }) {
                    Icon(Icons.Default.Call, "Call", tint = Blue)
                }
            }
        }
    }
}

@Composable
fun Bubble(m: Msg, mine: Boolean, tail: Boolean) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val corner = if (tail) 4.dp else 19.dp
    val shape = RoundedCornerShape(19.dp, 19.dp, if (mine) corner else 19.dp, if (mine) 19.dp else corner)
    val fill = if (mine) Blue else if (isSystemInDarkTheme()) Color(0xFF262629) else Color(0xFFE9E9EB)
    Box {
        Text(m.body, Modifier.widthIn(max = 290.dp).clip(shape).background(fill)
            .combinedClickable(onClick = {}, onLongClick = { menu = true }).padding(horizontal = 14.dp, vertical = 8.dp),
            color = if (mine) Color.White else LocalContentColor.current, fontSize = 16.sp)
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Copy") }, {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Message", m.body))
                menu = false
            })
            DropdownMenuItem({ Text("Delete Message", color = Red) }, {
                if (context.isDefaultSms()) {
                    context.contentResolver.delete(ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, m.id), null, null)
                    context.refresh()
                }
                menu = false
            })
        }
    }
}

@Composable
fun NewMessage(dismiss: () -> Unit, pick: (String) -> Unit) {
    val context = LocalContext.current
    var to by remember { mutableStateOf("") }
    val results by produceState(emptyList<Pair<String, String>>(), to) {
        value = withContext(Dispatchers.IO) { searchContacts(context, to) }
    }
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f).imePadding().padding(horizontal = 16.dp)) {
            Text("New Message", Modifier.align(Alignment.CenterHorizontally), fontWeight = FontWeight.SemiBold)
            Row(Modifier.padding(vertical = 14.dp).fillMaxWidth().glass(RoundedCornerShape(22.dp)).padding(14.dp)) {
                Text("To:  ", color = Grey)
                Field(to, { to = it }, "Name or number", Modifier.weight(1f), singleLine = true)
            }
            LazyColumn {
                if (to.count { it.isDigit() } >= 3 && to.all { it.isDigit() || it in "+-() " }) item {
                    Text("Send to $to", Modifier.fillMaxWidth().clickable { pick(to.trim()) }.padding(14.dp), color = Blue)
                }
                items(results) { (name, number) ->
                    Row(Modifier.fillMaxWidth().clickable { pick(number) }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Avatar(name, 40.dp)
                        Column(Modifier.padding(start = 12.dp)) { Text(name); Text(number, color = Grey, fontSize = 13.sp) }
                    }
                }
            }
        }
    }
}
