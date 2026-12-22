package com.example.imessages

import android.Manifest
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material3.ExperimentalMaterial3Api
import android.app.*
import android.app.role.RoleManager
import android.content.*
import android.database.Cursor
import android.database.DatabaseUtils
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.*
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.PhoneLookup
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.TelephonyManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import com.google.android.mms.pdu_alt.*
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.*

const val REFRESH = "com.example.imessages.REFRESH"
const val MIXED = "application/vnd.wap.multipart.mixed"

data class Msg(val id: Long, val thread: Long, val sender: String, val body: String, val date: Long,
               val type: Int, val read: Boolean, val status: Int, val mms: Boolean, val image: String? = null)
data class Contact(val name: String, val photo: String?)
data class Store(val messages: List<Msg> = emptyList(), val people: Map<Long, List<String>> = emptyMap(),
                 val contacts: Map<String, Contact> = emptyMap()) {
    fun name(number: String) = contacts[number]?.name ?: number
}

fun Context.refresh() = sendBroadcast(Intent(REFRESH).setPackage(packageName))
fun Context.isDefaultSms() = Telephony.Sms.getDefaultSmsPackage(this) == packageName
fun Context.each(uri: Uri, cols: Array<String>?, where: String? = null, order: String? = null, row: (Cursor) -> Unit) {
    runCatching { contentResolver.query(uri, cols, where, null, order)?.use { while (it.moveToNext()) row(it) } }
}

fun contact(c: Context, number: String): Contact {
    var found = Contact(number, null)
    val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
    c.each(uri, arrayOf(PhoneLookup.DISPLAY_NAME, PhoneLookup.PHOTO_URI)) {
        found = Contact(it.getString(0) ?: number, it.getString(1))
    }
    return found
}

fun recipients(c: Context, thread: Long): List<String> {
    var ids = ""
    c.each(Uri.parse("content://mms-sms/conversations?simple=true"), arrayOf("recipient_ids"), "_id=$thread") {
        ids = it.getString(0).orEmpty()
    }
    val out = mutableListOf<String>()
    ids.split(" ").filter { it.isNotBlank() }.forEach { id ->
        c.each(Uri.parse("content://mms-sms/canonical-address/$id"), null) {
            out += it.getString(it.getColumnIndexOrThrow("address"))
        }
    }
    return out
}

fun loadStore(c: Context): Store {
    val list = mutableListOf<Msg>()
    c.each(Telephony.Sms.CONTENT_URI, arrayOf("_id", "thread_id", "address", "body", "date", "type", "read", "status")) {
        list += Msg(it.getLong(0), it.getLong(1), it.getString(2).orEmpty(), it.getString(3).orEmpty(),
            it.getLong(4), it.getInt(5), it.getInt(6) == 1, it.getInt(7), false)
    }
    val texts = mutableMapOf<Long, String>()
    val images = mutableMapOf<Long, String>()
    c.each(Uri.parse("content://mms/part"), arrayOf("_id", "mid", "ct", "text")) {
        val part = "content://mms/part/${it.getLong(0)}"
        val mid = it.getLong(1)
        val type = it.getString(2).orEmpty()
        if (type == "text/plain") {
            val text = it.getString(3) ?: runCatching {
                c.contentResolver.openInputStream(Uri.parse(part))?.use { s -> s.reader().readText() }
            }.getOrNull().orEmpty()
            texts[mid] = texts[mid].orEmpty() + text
        } else if (type.startsWith("image/")) images[mid] = part
    }
    c.each(Telephony.Mms.CONTENT_URI, arrayOf("_id", "thread_id", "date", "msg_box", "read"), "m_type IN (128,132)") {
        val id = it.getLong(0)
        var from = ""
        if (it.getInt(3) == 1) c.each(Uri.parse("content://mms/$id/addr"), arrayOf("address"), "type=137") { a ->
            from = a.getString(0).orEmpty()
        }
        list += Msg(id, it.getLong(1), from, texts[id].orEmpty(), it.getLong(2) * 1000, it.getInt(3),
            it.getInt(4) == 1, -1, true, images[id])
    }
    list.sortByDescending { it.date }
    val people = list.map { it.thread }.distinct().associateWith { thread ->
        recipients(c, thread).ifEmpty { listOfNotNull(list.firstOrNull { it.thread == thread }?.sender) }
    }
    val numbers = (people.values.flatten() + list.map { it.sender }).filter { it.isNotBlank() }.distinct()
    return Store(list, people, numbers.associateWith { contact(c, it) })
}

fun searchContacts(c: Context, q: String): List<Pair<String, String>> {
    val out = mutableListOf<Pair<String, String>>()
    if (q.isNotBlank()) c.each(Uri.withAppendedPath(Phone.CONTENT_FILTER_URI, Uri.encode(q)),
        arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER)) { out += it.getString(0).orEmpty() to it.getString(1).orEmpty() }
    return out.distinct().take(20)
}

fun smsManager(c: Context, sub: Int = -1): SmsManager = when {
    sub >= 0 -> SmsManager.getSmsManagerForSubscriptionId(sub)
    Build.VERSION.SDK_INT >= 31 -> c.getSystemService(SmsManager::class.java)
    else -> SmsManager.getDefault()
}

fun statusIntent(c: Context, action: String, data: Uri, extras: Bundle = Bundle()): PendingIntent =
    PendingIntent.getBroadcast(c, 0, Intent(action, data, c, StatusReceiver::class.java).putExtras(extras),
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

fun fileUri(c: Context, name: String): Uri = Uri.parse("content://${c.packageName}.MmsFileProvider/$name")

fun sendSms(c: Context, to: String, body: String): Boolean {
    if (!c.isDefaultSms() || to.isBlank() || body.isBlank()) return false
    return runCatching {
        val values = ContentValues().apply {
            put("address", to); put("body", body); put("date", System.currentTimeMillis())
            put("type", 4); put("read", 1)
        }
        val uri = c.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)!!
        try {
            val sms = smsManager(c)
            val parts = sms.divideMessage(body)
            val sent = statusIntent(c, "SENT", uri)
            val delivered = statusIntent(c, "DELIVERED", uri)
            sms.sendMultipartTextMessage(to, null, parts,
                ArrayList(parts.map { sent }), ArrayList(parts.map { delivered }))
        } catch (e: Exception) {
            c.contentResolver.update(uri, ContentValues().apply { put("type", 5) }, null, null)
        }
        c.refresh()
    }.isSuccess
}

fun pduPart(type: String, name: String, bytes: ByteArray) = PduPart().apply {
    setContentType(type.toByteArray()); setName(name.toByteArray())
    setContentLocation(name.toByteArray()); setContentId(name.toByteArray())
    if (type == "text/plain") setCharset(106)
    setData(bytes)
}

fun saveMms(c: Context, thread: Long, box: Int, from: String, to: List<String>,
            parts: List<PduPart>, location: String? = null): Uri {
    val values = ContentValues().apply {
        put("thread_id", thread); put("date", System.currentTimeMillis() / 1000); put("msg_box", box)
        put("read", if (box == 1) 0 else 1); put("m_type", if (box == 1) 132 else 128)
        put("v", 18); put("ct_t", MIXED); location?.let { put("ct_l", it) }
    }
    val uri = c.contentResolver.insert(Telephony.Mms.CONTENT_URI, values)!!
    val id = ContentUris.parseId(uri)
    fun addr(number: String, type: Int) {
        c.contentResolver.insert(Uri.parse("content://mms/$id/addr"), ContentValues().apply {
            put("address", number); put("type", type); put("charset", 106)
        })
    }
    addr(from.ifBlank { "insert-address-token" }, 137)
    to.forEach { addr(it, 151) }
    parts.forEach { p ->
        val type = String(p.contentType ?: "application/octet-stream".toByteArray())
        val data = p.data ?: return@forEach
        val row = ContentValues().apply {
            put("ct", type); put("cl", p.contentLocation?.let { String(it) } ?: "part")
            if (type == "text/plain") {
                put("chset", 106)
                put("text", EncodedStringValue(p.charset.takeIf { it != 0 } ?: 106, data).string)
            }
        }
        val partUri = c.contentResolver.insert(Uri.parse("content://mms/$id/part"), row)!!
        if (type != "text/plain") c.contentResolver.openOutputStream(partUri)?.use { it.write(data) }
    }
    return uri
}

fun jpeg(c: Context, uri: Uri): ByteArray {
    var bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val scale = min(1f, 1280f / max(info.size.width, info.size.height))
        decoder.setTargetSize((info.size.width * scale).toInt(), (info.size.height * scale).toInt())
    }
    while (true) {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        if (out.size() <= 280_000) return out.toByteArray()
        bitmap = Bitmap.createScaledBitmap(bitmap, (bitmap.width * 0.8f).toInt(), (bitmap.height * 0.8f).toInt(), true)
    }
}

fun sendMms(c: Context, to: List<String>, text: String, image: Uri?): Boolean {
    if (!c.isDefaultSms() || to.isEmpty() || (text.isBlank() && image == null)) return false
    return runCatching {
        val parts = mutableListOf<PduPart>()
        image?.let { parts += pduPart("image/jpeg", "photo.jpg", jpeg(c, it)) }
        if (text.isNotBlank()) parts += pduPart("text/plain", "text.txt", text.toByteArray())
        val request = SendReq().apply {
            setTo(to.map { EncodedStringValue(it) }.toTypedArray())
            setBody(PduBody().also { body -> parts.forEach { body.addPart(it) } })
            setContentType(MIXED.toByteArray())
        }
        val file = File(c.cacheDir, "send_${System.nanoTime()}.dat")
        file.writeBytes(PduComposer(c, request).make())
        val uri = saveMms(c, Telephony.Threads.getOrCreateThreadId(c, to.toSet()), 4, "", to, parts)
        try {
            smsManager(c).sendMultimediaMessage(c, fileUri(c, file.name), null, null,
                statusIntent(c, "MMS_SENT", uri, Bundle().apply { putString("file", file.name) }))
        } catch (e: Exception) {
            c.contentResolver.update(uri, ContentValues().apply { put("msg_box", 5) }, null, null)
        }
        c.refresh()
    }.isSuccess
}

fun notifyMessage(c: Context, people: List<String>, title: String, body: String) {
    val nm = c.getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel("sms", "Messages", NotificationManager.IMPORTANCE_HIGH))
    val id = people.sorted().hashCode()
    val open = PendingIntent.getActivity(c, id,
        Intent(Intent.ACTION_VIEW, Uri.fromParts("smsto", people.joinToString(";"), null), c, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    nm.notify(id, Notification.Builder(c, "sms").setSmallIcon(android.R.drawable.sym_action_chat)
        .setContentTitle(title).setContentText(body).setContentIntent(open).setAutoCancel(true).build())
}

fun receiveMms(c: Context, ok: Boolean, file: File, location: String, notifiedFrom: String) {
    var duplicate = false
    c.each(Telephony.Mms.CONTENT_URI, arrayOf("_id"), "ct_l=${DatabaseUtils.sqlEscapeString(location)}") { duplicate = true }
    if (duplicate) return
    val pdu = if (ok && file.exists()) PduParser(file.readBytes(), true).parse() as? RetrieveConf else null
    val from = pdu?.from?.string ?: notifiedFrom
        val others = pdu?.let { (it.to?.toList().orEmpty() + it.cc?.toList().orEmpty()).map { v -> v.string } }.orEmpty()

    val mine = runCatching { c.getSystemService(TelephonyManager::class.java).line1Number }.getOrNull().orEmpty()
    val people = if (others.size <= 1) listOf(from) else
        (listOf(from) + others.filterNot { mine.isNotBlank() && PhoneNumberUtils.compare(c, it, mine) }).distinct()
    val body = pdu?.body
    val parts = if (body != null) (0 until body.partsNum).map { body.getPart(it) }
        else listOf(pduPart("text/plain", "text.txt", "Picture message couldn't be downloaded. Ask the sender to resend.".toByteArray()))
    val thread = Telephony.Threads.getOrCreateThreadId(c, people.toSet())
    saveMms(c, thread, 1, from, others, parts, if (pdu != null) location else null)
    notifyMessage(c, people, contact(c, from).name, if (pdu != null) "Multimedia message" else "MMS download failed")
    file.delete()
    c.refresh()
}

class StatusReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val uri = i.data ?: return
        val ok = resultCode == Activity.RESULT_OK
        val v = ContentValues()
        when (i.action) {
            "SENT" -> {
                v.put("type", if (ok) 2 else 5)
                c.contentResolver.update(uri, v, if (ok) "type=4" else null, null)
            }
            "DELIVERED" -> {
                val pdu = i.getByteArrayExtra("pdu") ?: return
                if (SmsMessage.createFromPdu(pdu, i.getStringExtra("format"))?.status == 0) {
                    v.put("status", 0)
                    c.contentResolver.update(uri, v, null, null)
                }
            }
            "MMS_SENT" -> {
                v.put("msg_box", if (ok) 2 else 5)
                c.contentResolver.update(uri, v, null, null)
                File(c.cacheDir, i.getStringExtra("file").orEmpty()).delete()
            }
            "DOWNLOADED" -> {
                val pending = goAsync()
                Thread {
                    runCatching {
                        receiveMms(c, ok, File(c.cacheDir, uri.lastPathSegment.orEmpty()),
                            i.getStringExtra("location").orEmpty(), i.getStringExtra("from").orEmpty())
                    }
                    pending.finish()
                }.start()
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
        notifyMessage(c, listOf(from), contact(c, from).name, body)
    }
}

class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val data = i.getByteArrayExtra("data") ?: return
        val pdu = PduParser(data, true).parse() as? NotificationInd ?: return
        val location = String(pdu.contentLocation)
        val from = pdu.from?.string.orEmpty()
        val uri = fileUri(c, "download_${System.nanoTime()}.dat")
        val extras = Bundle().apply { putString("location", location); putString("from", from) }
        try {
            smsManager(c, i.getIntExtra("subscription", -1))
                .downloadMultimediaMessage(c, location, uri, null, statusIntent(c, "DOWNLOADED", uri, extras))
        } catch (e: Exception) {
            notifyMessage(c, listOf(from), "MMS download failed", from)
        }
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
}val Inter = FontFamily(Font(R.font.inter_regular, FontWeight.Normal), Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold), Font(R.font.inter_bold, FontWeight.Bold))
val Blue = Color(0xFF007AFF)
val Red = Color(0xFFFF3B30)
val Grey = Color(0xFF8E8E93)

fun interTypography() = Typography().run {
    fun TextStyle.i() = copy(fontFamily = Inter)
    Typography(displayLarge.i(), displayMedium.i(), displaySmall.i(), headlineLarge.i(), headlineMedium.i(),
        headlineSmall.i(), titleLarge.i(), titleMedium.i(), titleSmall.i(), bodyLarge.i(), bodyMedium.i(),
        bodySmall.i(), labelLarge.i(), labelMedium.i(), labelSmall.i())
}

open class MainActivity : ComponentActivity() {
    private var tick by mutableIntStateOf(0)
    private var target by mutableStateOf<Pair<List<String>, String>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handle(intent)
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(if (dark) darkColorScheme(primary = Blue) else lightColorScheme(primary = Blue),
                typography = interTypography()) {
                Surface(color = background(), contentColor = if (dark) Color.White else Color.Black) {
                    DisposableEffect(Unit) {
                        val receiver = object : BroadcastReceiver() {
                            override fun onReceive(c: Context, i: Intent) { tick++ }
                        }
                        ContextCompat.registerReceiver(this@MainActivity, receiver, IntentFilter(REFRESH),
                            ContextCompat.RECEIVER_NOT_EXPORTED)
                        onDispose { unregisterReceiver(receiver) }
                    }
                    ProvideTextStyle(TextStyle(fontFamily = Inter)) { App(tick, target) { target = null } }
                }
            }
        }
    }
    override fun onResume() { super.onResume(); tick++ }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }
    private fun handle(i: Intent) {
        if (i.action == Intent.ACTION_MAIN) return
        val numbers = i.data?.schemeSpecificPart?.substringBefore('?').orEmpty()
            .split(';', ',').filter { it.isNotBlank() }
        target = numbers to (i.getStringExtra("sms_body") ?: i.getStringExtra(Intent.EXTRA_TEXT) ?: "")
    }
}
class ComposeSmsActivity : MainActivity()

@Composable
fun background() = if (isSystemInDarkTheme()) Color.Black else Color.White

@Composable
fun Modifier.plumpGlass(shape: Shape = CircleShape): Modifier {
    val dark = isSystemInDarkTheme()
    val base = if (dark) Color(0xFF2C2C2E).copy(0.90f) else Color.White.copy(0.92f)
    val rim = if (dark) Brush.verticalGradient(0f to Color.White.copy(0.45f), 0.35f to Color.White.copy(0.2f), 1f to Color.White.copy(0.1f))
        else Brush.verticalGradient(0f to Color.White, 0.35f to Color.White.copy(0.55f), 1f to Color(0xFFD0D0DA).copy(0.65f))
    val sheen = Brush.verticalGradient(0f to Color.White.copy(if (dark) 0.09f else 0.7f), 0.45f to Color.Transparent)
    return shadow(10.dp, shape, ambientColor = Color.Black.copy(0.35f), spotColor = Color.Black.copy(0.35f))
        .clip(shape).background(base).background(sheen).border(1.5.dp, rim, shape)
}

@Composable
fun GlassButton(onClick: () -> Unit, size: Dp = 44.dp, content: @Composable () -> Unit) =
    Box(Modifier.defaultMinSize(size, size).plumpGlass().clickable(onClick = onClick).padding(horizontal = 10.dp),
        Alignment.Center) { content() }

@Composable
fun Avatar(name: String, photo: String?, size: Dp) = Box(
    Modifier.size(size).clip(CircleShape).background(Brush.verticalGradient(listOf(Color(0xFFA9B4D0), Color(0xFF7C85A8)))),
    Alignment.Center) {
    val initials = name.split(" ").filter { it.firstOrNull()?.isLetter() == true }.take(2).joinToString("") { it.take(1) }
    Text(initials.uppercase().ifEmpty { "#" }, color = Color.White, fontSize = (size.value * 0.38f).sp, fontWeight = FontWeight.SemiBold)
    if (photo != null) AsyncImage(photo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
}

@Composable
fun BoxScope.Scrim(top: Boolean, height: Dp, solid: Dp) {
    val bg = background()
    val stop = (solid / height).coerceIn(0f, 1f)
    val brush = if (top) Brush.verticalGradient(0f to bg, stop to bg, 1f to bg.copy(0f))
        else Brush.verticalGradient(0f to bg.copy(0f), 1f - stop to bg, 1f to bg)
    Box(Modifier.align(if (top) Alignment.TopCenter else Alignment.BottomCenter).fillMaxWidth().height(height).background(brush))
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
fun App(tick: Int, target: Pair<List<String>, String>?, consumed: () -> Unit) {
    val context = LocalContext.current
    val store by produceState(Store(), tick) { value = withContext(Dispatchers.IO) { loadStore(context) } }
    var chat by remember { mutableStateOf<List<String>?>(null) }
    var draft by remember { mutableStateOf("") }
    var composing by remember { mutableStateOf(false) }
    LaunchedEffect(target) {
        target?.let { (numbers, body) ->
            draft = body
            if (numbers.isEmpty()) composing = true else chat = numbers
            consumed()
        }
    }
    val open = chat
    if (open == null) Conversations(store, tick, { draft = ""; chat = it }, { draft = ""; composing = true })
    else {
        BackHandler { chat = null }
        key(open) { Chat(open, store, draft) { chat = null } }
    }
    if (composing) NewMessage({ composing = false }) { composing = false; chat = listOf(it) }
}

@Composable
fun Conversations(store: Store, tick: Int, open: (List<String>) -> Unit, compose: () -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var unreadOnly by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var doomed by remember { mutableStateOf(setOf<Long>()) }
    val threads = store.messages.groupBy { it.thread }.values.filter { list ->
        val people = store.people[list.first().thread].orEmpty()
        (!unreadOnly || list.any { !it.read }) && (query.isBlank() ||
            people.any { it.contains(query, true) || store.name(it).contains(query, true) } ||
            list.any { it.body.contains(query, true) })
    }
    BackHandler(editing) { editing = false; selected = emptySet() }
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = status + 60.dp, bottom = nav + 92.dp)) {
            item {
                Text("Messages", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 34.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp)
                SetupBanner(tick)
            }
            items(threads, key = { it.first().thread }) { list ->
                val m = list.first()
                val people = store.people[m.thread].orEmpty()
                ConversationRow(m, people.joinToString { store.name(it) }, store.contacts[people.singleOrNull()]?.photo,
                    list.any { !it.read }, editing, m.thread in selected, onDelete = { doomed = setOf(m.thread) }) {
                    if (editing) selected = if (m.thread in selected) selected - m.thread else selected + m.thread
                    else if (people.isNotEmpty()) open(people)
                }
            }
        }
        Scrim(true, status + 96.dp, status + 60.dp)
        Scrim(false, nav + 92.dp, nav + 68.dp)
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 6.dp),
            Arrangement.SpaceBetween) {
            GlassButton({ editing = !editing; selected = emptySet() }) {
                Text(if (editing) "Done" else "Edit", fontWeight = FontWeight.Medium)
            }
            GlassButton({ unreadOnly = !unreadOnly }) {
                val ink = if (unreadOnly) Blue else LocalContentColor.current
                Canvas(Modifier.size(22.dp)) {
                    listOf(0.3f to 0.1f, 0.5f to 0.22f, 0.7f to 0.35f).forEach { (y, x) ->
                        drawLine(ink, Offset(size.width * x, size.height * y),
                            Offset(size.width * (1 - x), size.height * y), 2.dp.toPx(), StrokeCap.Round)
                    }
                }
            }
        }
        Row(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding()
            .padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            val pill = Modifier.weight(1f).height(52.dp).plumpGlass()
            if (editing) Box(pill.clickable(enabled = selected.isNotEmpty()) { doomed = selected }, Alignment.Center) {
                Text("Delete (${selected.size})", color = if (selected.isEmpty()) Grey else Red, fontWeight = FontWeight.SemiBold)
            } else {
                Row(pill.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Search, null, tint = Grey)
                    Spacer(Modifier.width(8.dp))
                    Field(query, { query = it }, "Search", Modifier.weight(1f), singleLine = true)
                }
                Spacer(Modifier.width(10.dp))
                GlassButton(compose, 52.dp) {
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
        }
    }
    if (doomed.isNotEmpty()) AlertDialog(
        onDismissRequest = { doomed = emptySet() },
        title = { Text("Delete ${doomed.size} conversation(s)?") },
        text = { Text("This permanently removes their messages from this phone.") },
        confirmButton = {
            TextButton({
                if (context.isDefaultSms()) {
                    doomed.forEach {
                        context.contentResolver.delete(Uri.parse("content://mms-sms/conversations/$it"), null, null)
                    }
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
    if (!ready) Row(Modifier.padding(16.dp).fillMaxWidth().plumpGlass(RoundedCornerShape(22.dp)).padding(16.dp),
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
fun ConversationRow(m: Msg, name: String, photo: String?, unread: Boolean, editing: Boolean, checked: Boolean,
                    onDelete: () -> Unit, onClick: () -> Unit) {
    val reveal = with(LocalDensity.current) { 88.dp.toPx() }
    val x = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(editing) { x.snapTo(0f) }
    Box(Modifier.fillMaxWidth().height(80.dp)) {
        if (x.value < 0f) Box(Modifier.align(Alignment.CenterEnd).padding(end = 10.dp).size(70.dp, 48.dp)
            .clip(CircleShape).background(Red).clickable { scope.launch { x.animateTo(0f) }; onDelete() },
            Alignment.Center) { Icon(Icons.Default.Delete, "Delete", tint = Color.White) }
        Row(Modifier.offset { IntOffset(x.value.roundToInt(), 0) }.fillMaxSize().background(background())
            .draggable(rememberDraggableState { d -> scope.launch { x.snapTo((x.value + d).coerceIn(-reveal, 0f)) } },
                Orientation.Horizontal, enabled = !editing,
                onDragStopped = { x.animateTo(if (x.value < -reveal / 2) -reveal else 0f) })
            .clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(22.dp), Alignment.Center) {
                if (unread) Box(Modifier.size(10.dp).background(Color(0xFF0A84FF), CircleShape))
            }
            if (editing) Checkbox(checked, { onClick() })
            Avatar(name, photo, 52.dp)
            Box(Modifier.padding(start = 12.dp).fillMaxSize()) {
                Column(Modifier.align(Alignment.CenterStart).padding(end = 14.dp)) {
                    Row {
                        Text(name, Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text((if (daysAgo(m.date) == 0) fmt("h:mm a", m.date) else dayLabel(m.date)) + "  ›",
                            color = Grey, fontSize = 14.sp)
                    }
                    Text(m.body.ifBlank { "Attachment" }, color = Grey, fontSize = 14.sp, lineHeight = 18.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider(Modifier.align(Alignment.BottomCenter), 0.5.dp, Grey.copy(0.35f))
            }
        }
    }
}

@Composable
fun Field(value: String, change: (String) -> Unit, hint: String, modifier: Modifier, singleLine: Boolean = false) =
    BasicTextField(value, change, modifier, singleLine = singleLine, maxLines = if (singleLine) 1 else 5,
        textStyle = TextStyle(color = LocalContentColor.current, fontSize = 16.sp, fontFamily = Inter),
        cursorBrush = SolidColor(Blue),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, color = Grey, fontSize = 16.sp); inner() } })

@Composable
fun Chat(people: List<String>, store: Store, initial: String, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val thread = remember(people, store) {
        runCatching { Telephony.Threads.getOrCreateThreadId(context, people.toSet()) }.getOrDefault(-1L)
    }
    val messages = store.messages.filter { it.thread == thread }
    val group = people.size > 1
    val title = people.joinToString { store.contacts[it]?.name ?: it }
    var text by remember { mutableStateOf(initial) }
    var photo by remember { mutableStateOf<Uri?>(null) }
    var viewing by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var composerHeight by remember { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { photo = it }
    val latestOut = messages.firstOrNull { it.type != 1 }
    val bottom = with(LocalDensity.current) { composerHeight.toDp() }
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    LaunchedEffect(messages) {
        if (context.isDefaultSms() && messages.any { !it.read }) {
            val read = ContentValues().apply { put("read", 1) }
            context.contentResolver.update(Telephony.Sms.CONTENT_URI, read, "thread_id=$thread AND read=0", null)
            context.contentResolver.update(Telephony.Mms.CONTENT_URI, read, "thread_id=$thread AND read=0", null)
            context.refresh()
        }
    }

    Box(Modifier.fillMaxSize().imePadding()) {
        LazyColumn(Modifier.fillMaxSize(), reverseLayout = true,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = status + 66.dp, bottom = bottom + 8.dp)) {
            itemsIndexed(messages, key = { _, m -> "${m.mms}-${m.id}" }) { i, m ->
                val older = messages.getOrNull(i + 1)
                val newer = messages.getOrNull(i - 1)
                val mine = m.type != 1
                val header = older == null || m.date - older.date > 900_000 || daysAgo(m.date) != daysAgo(older.date)
                val tail = newer == null || (newer.type == 1) == mine || newer.sender != m.sender && !mine ||
                    newer.date - m.date > 300_000
                Column(Modifier.fillMaxWidth().padding(bottom = if (tail) 8.dp else 2.dp),
                    horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                    if (header) Text("${dayLabel(m.date)} ${fmt("h:mm a", m.date)}",
                        Modifier.align(Alignment.CenterHorizontally).padding(10.dp), color = Grey,
                        fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    if (group && !mine) Row(verticalAlignment = Alignment.Bottom) {
                        if (tail) Avatar(store.name(m.sender), store.contacts[m.sender]?.photo, 30.dp)
                        else Spacer(Modifier.width(30.dp))
                        Column(Modifier.padding(start = 10.dp)) {
                            Text(store.name(m.sender), color = Grey, fontSize = 11.sp)
                            Bubble(m, false, tail) { viewing = it }
                        }
                    } else Bubble(m, mine, tail) { viewing = it }
                    val label = when {
                        m.type == 5 -> "Not Delivered"
                        m != latestOut -> null
                        m.type == 4 -> "Sending…"
                        m.status == 0 -> "Delivered"
                        else -> "Sent"
                    }
                    label?.let { Text(it, color = if (m.type == 5) Red else Grey, fontSize = 11.sp, fontWeight = FontWeight.Medium) }
                }
            }
        }
        Scrim(true, status + 96.dp, status + 58.dp)
        Scrim(false, maxOf(92.dp, bottom + 20.dp), bottom)
        Box(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 6.dp)) {
            Box(Modifier.align(Alignment.CenterStart)) { GlassButton(back) { Text("‹", fontSize = 30.sp) } }
            Row(Modifier.align(Alignment.Center).widthIn(max = 230.dp).height(44.dp).plumpGlass()
                .padding(start = 5.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(title, store.contacts[people.singleOrNull()]?.photo, 34.dp)
                Text(title, Modifier.padding(start = 8.dp), fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.3).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!group) Box(Modifier.align(Alignment.CenterEnd)) {
                GlassButton({ context.startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", people.first(), null))) }) {
                    Icon(Icons.Default.Call, "Call", tint = Blue)
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).onSizeChanged { composerHeight = it.height }
            .navigationBarsPadding().padding(10.dp)) {
            photo?.let {
                Box(Modifier.padding(start = 48.dp, bottom = 8.dp)) {
                    AsyncImage(it, "Attached photo", Modifier.size(110.dp).clip(RoundedCornerShape(20.dp)),
                        contentScale = ContentScale.Crop)
                    Icon(Icons.Default.Close, "Remove photo", Modifier.align(Alignment.TopEnd).padding(6.dp)
                        .size(24.dp).background(Color.Black.copy(0.6f), CircleShape).clickable { photo = null }, Color.White)
                }
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Box(Modifier.size(40.dp).plumpGlass().clickable {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }, Alignment.Center) { Icon(Icons.Default.Add, "Add photo") }
                Spacer(Modifier.width(8.dp))
                Row(Modifier.weight(1f).heightIn(min = 40.dp).plumpGlass(RoundedCornerShape(22.dp))
                    .padding(start = 16.dp, end = 5.dp), verticalAlignment = Alignment.Bottom) {
                    Field(text, { text = it }, "Text Message · " + if (group || photo != null) "MMS" else "SMS",
                        Modifier.weight(1f).align(Alignment.CenterVertically).padding(vertical = 9.dp))
                    if (text.isNotBlank() || photo != null) Box(Modifier.padding(bottom = 5.dp).size(30.dp)
                        .clip(CircleShape).background(if (sending) Grey else Blue).clickable(enabled = !sending) {
                            sending = true
                            val body = text
                            val image = photo
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    if (group || image != null) sendMms(context, people, body, image)
                                    else sendSms(context, people.first(), body)
                                }
                                if (ok) { text = ""; photo = null }
                                else Toast.makeText(context, "Could not send. Check default app setup.", Toast.LENGTH_SHORT).show()
                                sending = false
                            }
                        }, Alignment.Center) { Text("↑", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
    viewing?.let {
        Dialog({ viewing = null }, DialogProperties(usePlatformDefaultWidth = false)) {
            AsyncImage(it, "Photo", Modifier.fillMaxSize().background(Color.Black).clickable { viewing = null },
                contentScale = ContentScale.Fit)
        }
    }
}
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun Bubble(m: Msg, mine: Boolean, tail: Boolean, view: (String) -> Unit) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val corner = if (tail) 4.dp else 20.dp
    val shape = RoundedCornerShape(20.dp, 20.dp, if (mine) corner else 20.dp, if (mine) 20.dp else corner)
    val incoming = if (isSystemInDarkTheme()) Color(0xFF262629) else Color(0xFFE9E9EB)
    val fill = if (mine) Brush.verticalGradient(listOf(Color(0xFF1A8CFF), Color(0xFF007AFF))) else SolidColor(incoming)
    val tailColor = if (mine) Color(0xFF007AFF) else incoming
    Box {
        Column(horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
            m.image?.let { image ->
                AsyncImage(image, "Photo", Modifier.width(240.dp).heightIn(max = 320.dp).clip(RoundedCornerShape(20.dp))
                    .combinedClickable(onClick = { view(image) }, onLongClick = { menu = true }),
                    contentScale = ContentScale.Crop)
            }
            if (m.body.isNotBlank() || m.image == null) Text(m.body.ifBlank { "Unsupported attachment" },
                Modifier.padding(top = if (m.image != null) 2.dp else 0.dp).widthIn(max = 290.dp)
                    .drawBehind {
                        if (tail) {
                            val d = 1.dp.toPx()
                            val edge = if (mine) size.width else 0f
                            val s = if (mine) d else -d
                            val h = size.height
                            drawPath(Path().apply {
                                moveTo(edge, h - 13 * d)
                                quadraticBezierTo(edge, h - 3 * d, edge + 6 * s, h)
                                quadraticBezierTo(edge - 4 * s, h + d, edge - 12 * s, h - 4 * d)
                                close()
                            }, tailColor)
                        }
                    }
                    .clip(shape).background(fill)
                    .combinedClickable(onClick = {}, onLongClick = { menu = true })
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                color = if (mine) Color.White else LocalContentColor.current,
                fontSize = 16.5.sp, lineHeight = 21.sp, letterSpacing = (-0.3).sp)
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Copy") }, {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Message", m.body))
                menu = false
            })
            DropdownMenuItem({ Text("Delete Message", color = Red) }, {
                if (context.isDefaultSms()) {
                    val base = if (m.mms) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI
                    context.contentResolver.delete(ContentUris.withAppendedId(base, m.id), null, null)
                    context.refresh()
                }
                menu = false
            })
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewMessage(dismiss: () -> Unit, pick: (String) -> Unit) {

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
            Row(Modifier.padding(vertical = 14.dp).fillMaxWidth().plumpGlass(RoundedCornerShape(22.dp)).padding(14.dp)) {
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
                        Avatar(name, null, 40.dp)
                        Column(Modifier.padding(start = 12.dp)) { Text(name); Text(number, color = Grey, fontSize = 13.sp) }
                    }
                }
            }
        }
    }
}
