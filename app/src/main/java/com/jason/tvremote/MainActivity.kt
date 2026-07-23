package com.jason.tvremote

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import okhttp3.*
import java.net.*
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class Device(val ip: String, val name: String)

class MainActivity : ComponentActivity() {

    private var multicastLock: WifiManager.MulticastLock? = null
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var socket: WebSocket? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("tvremote_lock").apply {
            setReferenceCounted(true)
            acquire()
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                RemoteApp(
                    onDiscover = { onFound -> discoverDevices(onFound) },
                    onConnect = { ip, onStatus -> connect(ip, onStatus) },
                    onSendKey = { key -> sendKey(key) }
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        multicastLock?.release()
        socket?.close(1000, "closing")
    }

    private fun discoverDevices(onFound: (Device) -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val socket = DatagramSocket().apply { soTimeout = 3000 }
                val group = InetAddress.getByName("239.255.255.250")
                val message = "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 3\r\n" +
                        "ST: ssdp:all\r\n\r\n"
                val data = message.toByteArray()
                val packet = DatagramPacket(data, data.size, group, 1900)
                socket.send(packet)

                val seen = mutableSetOf<String>()
                val end = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < end) {
                    try {
                        val buf = ByteArray(2048)
                        val resp = DatagramPacket(buf, buf.size)
                        socket.receive(resp)
                        val ip = resp.address.hostAddress ?: continue
                        val text = String(resp.data, 0, resp.length)
                        if (ip !in seen) {
                            seen.add(ip)
                            val location = extractHeader(text, "LOCATION")
                            val isSamsung = text.contains("samsung", ignoreCase = true) ||
                                    text.contains("tizen", ignoreCase = true)
                            if (isSamsung) {
                                val name = fetchFriendlyName(location) ?: guessName(text)
                                withContext(Dispatchers.Main) { onFound(Device(ip, name)) }
                            }
                        }
                    } catch (e: SocketTimeoutException) {
                        break
                    }
                }
                socket.close()
            } catch (e: Exception) {
            }
        }
    }

    private fun extractHeader(response: String, header: String): String? {
        val line = response.lines().firstOrNull { it.startsWith(header, ignoreCase = true) }
        return line?.substringAfter(":")?.trim()
    }

    private fun fetchFriendlyName(locationUrl: String?): String? {
        if (locationUrl == null) return null
        return try {
            val req = Request.Builder().url(locationUrl).build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return null
                val match = Regex("<friendlyName>(.*?)</friendlyName>").find(body)
                match?.groupValues?.get(1)?.trim()?.let { unescapeXml(it) }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun unescapeXml(s: String): String {
        return s.replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    private fun guessName(ssdpResponse: String): String {
        return when {
            ssdpResponse.contains("samsung", ignoreCase = true) -> "Samsung TV"
            ssdpResponse.contains("tizen", ignoreCase = true) -> "Samsung TV (Tizen)"
            else -> "Network device"
        }
    }

    private fun connect(ip: String, onStatus: (String, Boolean) -> Unit) {
        tryConnect(ip, 8001, false, onStatus)
    }

    private fun tryConnect(ip: String, port: Int, isRetry: Boolean, onStatus: (String, Boolean) -> Unit) {
        val rawName = Base64.encodeToString("TV Remote".toByteArray(), Base64.NO_WRAP)
        val name = URLEncoder.encode(rawName, "UTF-8")
        val scheme = if (port == 8002) "wss" else "ws"
        val url = "$scheme://$ip:$port/api/v2/channels/samsung.remote.control?name=$name"
        val request = Request.Builder().url(url).build()

        val clientToUse = if (port == 8002) {
            client.newBuilder()
                .hostnameVerifier { _, _ -> true }
                .sslSocketFactory(trustAllSslSocketFactory(), trustAllManager())
                .build()
        } else client

        socket = clientToUse.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onStatus("Connected on port $port — waiting for TV response...", true)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                onStatus("TV says: $text", true)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isRetry && port == 8001) {
                    onStatus("Port 8001 failed, trying 8002 (secure)...", false)
                    tryConnect(ip, 8002, true, onStatus)
                } else {
                    onStatus("Connection failed on both ports: ${t.message}", false)
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!isRetry && port == 8001 && code == 1005) {
                    onStatus("Port 8001 closed (code $code), trying 8002 (secure)...", false)
                    tryConnect(ip, 8002, true, onStatus)
                } else {
                    onStatus("Disconnected (code $code): $reason", false)
                }
            }
        })
    }

    private fun trustAllSslSocketFactory(): javax.net.ssl.SSLSocketFactory {
        val context = javax.net.ssl.SSLContext.getInstance("SSL")
        context.init(null, arrayOf(trustAllManager()), java.security.SecureRandom())
        return context.socketFactory
    }

    private fun trustAllManager(): javax.net.ssl.X509TrustManager {
        return object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        }
    }

    private fun sendKey(key: String) {
        val payload = """
            {"method":"ms.remote.control","params":{"Cmd":"Click","DataOfCmd":"$key","Option":"false","TypeOfRemote":"SendRemoteKey"}}
        """.trimIndent()
        socket?.send(payload)
    }
}

@Composable
fun RemoteApp(
    onDiscover: ((Device) -> Unit) -> Unit,
    onConnect: (String, (String, Boolean) -> Unit) -> Unit,
    onSendKey: (String) -> Unit
) {
    var devices by remember { mutableStateOf(listOf<Device>()) }
    var manualIp by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Not connected") }
    var connected by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }

    fun scan() {
        devices = emptyList()
        scanning = true
        onDiscover { dev ->
            if (devices.none { it.ip == dev.ip }) devices = devices + dev
        }
        CoroutineScope(Dispatchers.Main).launch {
            delay(3200)
            scanning = false
        }
    }

    LaunchedEffect(Unit) { scan() }

    val bgGradient = Brush.verticalGradient(
        colors = listOf(
            Color(0xFF0F1229),
            Color(0xFF1F2A56),
            Color(0xFF3A2360)
        )
    )

    Box(modifier = Modifier.fillMaxSize().background(bgGradient)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(12.dp))
            Text("TV Remote", fontSize = 22.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))

            AssistChip(
                onClick = {},
                label = {
                    Text(
                        if (scanning) "Searching for devices…" else status,
                        maxLines = 2,
                        modifier = Modifier.widthIn(max = 260.dp)
                    )
                }
            )
            Spacer(Modifier.height(16.dp))

            if (!connected) {
                Card(
                    shape = RoundedCornerShape(28.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(20.dp)) {
                        Text("Found on network", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Supported devices: Samsung (Tizen) TVs only, for now",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(10.dp))
                        LazyColumn(modifier = Modifier.heightIn(max = 220.dp)) {
                            items(devices) { dev ->
                                Card(
                                    shape = RoundedCornerShape(20.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    onClick = {
                                        onConnect(dev.ip) { s, ok ->
                                            status = s
                                            connected = ok
                                        }
                                    }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column {
                                            Text(dev.name, fontWeight = FontWeight.Medium)
                                            Text(dev.ip, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                        TextButton(onClick = { scan() }) { Text("↻ Scan again") }

                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = manualIp,
                                onValueChange = { manualIp = it },
                                label = { Text("Or enter IP manually") },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(16.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = {
                                    onConnect(manualIp) { s, ok ->
                                        status = s
                                        connected = ok
                                    }
                                },
                                shape = RoundedCornerShape(16.dp)
                            ) { Text("Go") }
                        }
                    }
                }
            } else {
                RemoteControls(onSendKey)
            }
        }
    }
}

@Composable
fun RemoteControls(onSendKey: (String) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        NumpadCard(modifier = Modifier.weight(1f), onSendKey = onSendKey)

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ControlsCard(onSendKey)
            NavigationCard(onSendKey)
        }
    }

    Spacer(Modifier.height(12.dp))

    MediaCard(onSendKey)

    Spacer(Modifier.height(24.dp))
}

@Composable
fun NumpadCard(modifier: Modifier = Modifier, onSendKey: (String) -> Unit) {
    Card(shape = RoundedCornerShape(24.dp), modifier = modifier) {
        Column(Modifier.padding(14.dp)) {
            Text("Number pad", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            val keys = listOf("1","2","3","4","5","6","7","8","9","⚙","0","≡")
            val keyCodes = listOf(
                "KEY_1","KEY_2","KEY_3","KEY_4","KEY_5","KEY_6",
                "KEY_7","KEY_8","KEY_9","KEY_TOOLS","KEY_0","KEY_CH_LIST"
            )
            for (row in keys.indices step 3) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    for (i in row until row + 3) {
                        Button(
                            onClick = { onSendKey(keyCodes[i]) },
                            modifier = Modifier.weight(1f).padding(2.dp).height(36.dp),
                            contentPadding = PaddingValues(0.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) { Text(keys[i], fontSize = 12.sp) }
                    }
                }
            }
        }
    }
}

@Composable
fun NavigationCard(onSendKey: (String) -> Unit) {
    Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(14.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "Navigation",
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Start)
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { onSendKey("KEY_UP") },
                modifier = Modifier.size(50.dp),
                contentPadding = PaddingValues(0.dp),
                shape = RoundedCornerShape(14.dp)
            ) { Text("▲", fontSize = 16.sp) }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { onSendKey("KEY_LEFT") },
                    modifier = Modifier.size(50.dp),
                    contentPadding = PaddingValues(0.dp),
                    shape = RoundedCornerShape(14.dp)
                ) { Text("◀", fontSize = 16.sp) }
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = { onSendKey("KEY_ENTER") },
                    modifier = Modifier.size(50.dp),
                    contentPadding = PaddingValues(0.dp),
                    shape = RoundedCornerShape(50)
                ) { Text("OK", fontSize = 12.sp) }
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = { onSendKey("KEY_RIGHT") },
                    modifier = Modifier.size(50.dp),
                    contentPadding = PaddingValues(0.dp),
                    shape = RoundedCornerShape(14.dp)
                ) { Text("▶", fontSize = 16.sp) }
            }
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = { onSendKey("KEY_DOWN") },
                modifier = Modifier.size(50.dp),
                contentPadding = PaddingValues(0.dp),
                shape = RoundedCornerShape(14.dp)
            ) { Text("▼", fontSize = 16.sp) }
        }
    }
}

@Composable
fun ControlsCard(onSendKey: (String) -> Unit) {
    Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text("Controls", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            val controls = listOf(
                "Vol+" to "KEY_VOLUP", "Vol-" to "KEY_VOLDOWN",
                "Home" to "KEY_HOME", "Back" to "KEY_RETURN",
                "Menu" to "KEY_MENU", "Mute" to "KEY_MUTE",
                "Source" to "KEY_SOURCE", "Power" to "KEY_POWER"
            )
            for (row in controls.indices step 2) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    for (i in row until minOf(row + 2, controls.size)) {
                        Button(
                            onClick = { onSendKey(controls[i].second) },
                            modifier = Modifier.weight(1f).padding(2.dp).height(42.dp),
                            contentPadding = PaddingValues(0.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) { Text(controls[i].first, fontSize = 11.sp) }
                    }
                }
            }
        }
    }
}

@Composable
fun MediaCard(onSendKey: (String) -> Unit) {
    Card(shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp)) {
            Text("Media", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            val media = listOf(
                "Rewind" to "KEY_REWIND", "Play/Pause" to "KEY_PLAY",
                "Fast Fwd" to "KEY_FF", "Stop" to "KEY_STOP",
                "Ch Up" to "KEY_CHUP", "Ch Down" to "KEY_CHDOWN",
                "Info" to "KEY_INFO", "Guide" to "KEY_GUIDE"
            )
            for (row in media.indices step 4) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    for (i in row until minOf(row + 4, media.size)) {
                        Button(
                            onClick = { onSendKey(media[i].second) },
                            modifier = Modifier.weight(1f).padding(2.dp),
                            shape = RoundedCornerShape(16.dp)
                        ) { Text(media[i].first, fontSize = 11.sp) }
                    }
                }
            }
        }
    }
}
