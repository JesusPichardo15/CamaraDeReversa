package com.example.camaradereversa

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Paint
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.Detection
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.PatternMatcher
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private val TRADUCCIONES_OBJETOS = mapOf(
    "person" to "Persona",
    "car" to "Auto",
    "truck" to "Camioneta / Camión",
    "bus" to "Autobús",
    "motorcycle" to "Moto",
    "bicycle" to "Bicicleta",
    "dog" to "Perro",
    "cat" to "Gato",
    "chair" to "Silla",
    "bench" to "Banca",
    "fire hydrant" to "Hidrante",
    "stop sign" to "Señal de alto",
    "backpack" to "Mochila",
    "suitcase" to "Maleta",
    "potted plant" to "Maceta",
    "bottle" to "Botella",
    "cup" to "Vaso / Taza",
    "cell phone" to "Celular",
    "laptop" to "Laptop"
)

private fun obtenerObjetoMasCercano(
    detections: List<Detection>,
    imageWidth: Int,
    imageHeight: Int
): Pair<Detection, String>? {
    if (detections.isEmpty() || imageWidth <= 0 || imageHeight <= 0) return null

    // Prioriza objetos dentro del cono horizontal central donde apunta el sensor ultrasónico
    val enConoCentral = detections.filter { detection ->
        val box = detection.boundingBox()
        val centroXNorm = ((box.left + box.right) / 2f) / imageWidth.toFloat()
        centroXNorm in 0.15f..0.85f
    }

    val candidatos = enConoCentral.ifEmpty { detections }

    // Por perspectiva de cámara de reversa, el borde inferior más bajo corresponde al objeto más próximo
    val masCercano = candidatos.maxByOrNull { it.boundingBox().bottom } ?: return null
    val rawName = masCercano.categories().firstOrNull()?.categoryName() ?: return null
    val nombreTraducido = TRADUCCIONES_OBJETOS[rawName.lowercase(Locale.ROOT)] ?: rawName

    return Pair(masCercano, nombreTraducido)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            PermissionWrapper()
        }
    }
}

@Composable
fun PermissionWrapper() {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted -> hasCameraPermission = granted }
    )

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            launcher.launch(Manifest.permission.CAMERA)
        }
    }

    if (hasCameraPermission) {
        MainCameraScreen()
    } else {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(text = "Se necesita permiso de cámara para iniciar.")
        }
    }
}

private fun readHeaderLine(input: InputStream): String? {
    val sb = StringBuilder(64)
    while (true) {
        val b = input.read()
        if (b == -1) return if (sb.isEmpty()) null else sb.toString()
        if (b == '\n'.code) break
        if (b != '\r'.code) sb.append(b.toChar())
    }
    return sb.toString()
}

private fun findWifiNetwork(context: Context): Network? {
    val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
    val activeNet = connectivityManager.activeNetwork
    if (activeNet != null) {
        val caps = connectivityManager.getNetworkCapabilities(activeNet)
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            return activeNet
        }
    }
    return connectivityManager.allNetworks.firstOrNull { net ->
        val caps = connectivityManager.getNetworkCapabilities(net)
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
}

@Composable
fun MainCameraScreen() {
    val context = LocalContext.current

    val urlStreamEsp32 = "http://192.168.4.1/stream"
    val urlDistanceEsp32 = "http://192.168.4.1:81/distance"

    var usarCamaraLocal by remember { mutableStateOf(false) }
    var soundMuted by remember { mutableStateOf(false) }
    var currentFrame by remember { mutableStateOf<Bitmap?>(null) }
    var detectionResults by remember { mutableStateOf<ObjectDetectorResult?>(null) }
    var imageSize by remember { mutableStateOf(Pair(1, 1)) }
    var distanceCm by remember { mutableIntStateOf(-1) }
    var videoFps by remember { mutableIntStateOf(0) }

    val detectorHelper = remember {
        ObjectDetectorHelper(
            context = context,
            onResults = { result, width, height ->
                imageSize = Pair(width, height)
                detectionResults = result
            }
        )
    }

    val toneGenerator = remember {
        try {
            ToneGenerator(AudioManager.STREAM_ALARM, 100)
        } catch (_: Exception) {
            null
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            detectorHelper.close()
            toneGenerator?.stopTone()
            toneGenerator?.release()
        }
    }

    var wifiNetworkState by remember { mutableStateOf<Network?>(null) }

    // 0. Forzar que el tráfico de la app use la red Wi-Fi del ESP32 (Crucial para Samsung / Android 10+ cuando la Wi-Fi no tiene Internet)
    DisposableEffect(context) {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

        fun updateWifiNetwork(network: Network?) {
            if (network == null) {
                wifiNetworkState = null
                try { connectivityManager?.bindProcessToNetwork(null) } catch (_: Exception) {}
                return
            }
            val caps = connectivityManager?.getNetworkCapabilities(network)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                Log.d("CamaraDeReversa", "Vinculando proceso a red Wi-Fi: $network")
                wifiNetworkState = network
                try { connectivityManager.bindProcessToNetwork(network) } catch (_: Exception) {}
            }
        }

        connectivityManager?.activeNetwork?.let { activeNet ->
            updateWifiNetwork(activeNet)
        }

        connectivityManager?.allNetworks?.forEach { net ->
            val caps = connectivityManager.getNetworkCapabilities(net)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                updateWifiNetwork(net)
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                Log.d("CamaraDeReversa", "Red Wi-Fi disponible: $network")
                updateWifiNetwork(network)
            }

            override fun onLost(network: Network) {
                super.onLost(network)
                Log.d("CamaraDeReversa", "Red Wi-Fi perdida: $network")
                if (connectivityManager?.boundNetworkForProcess == network || wifiNetworkState == network) {
                    wifiNetworkState = null
                    try { connectivityManager?.bindProcessToNetwork(null) } catch (_: Exception) {}
                }
            }
        }

        val requestBuilder = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val connectedSsid = try {
                @Suppress("DEPRECATION")
                wifiManager?.connectionInfo?.ssid?.replace("\"", "")?.trim()
            } catch (_: SecurityException) {
                null
            }

            if (!connectedSsid.isNullOrEmpty() && connectedSsid != "<unknown ssid>") {
                Log.d("CamaraDeReversa", "Configurando WifiNetworkSpecifier para SSID: $connectedSsid")
                val specifier = WifiNetworkSpecifier.Builder()
                    .setSsid(connectedSsid)
                    .build()
                requestBuilder.setNetworkSpecifier(specifier)
            }
        } catch (e: Exception) {
            Log.w("CamaraDeReversa", "Error creando WifiNetworkSpecifier", e)
        }

        val request = requestBuilder.build()

        try {
            connectivityManager?.requestNetwork(request, callback)
        } catch (e: Exception) {
            Log.e("CamaraDeReversa", "Error en requestNetwork con WifiNetworkSpecifier, usando fallback", e)
            try {
                val fallbackRequest = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                connectivityManager?.requestNetwork(fallbackRequest, callback)
            } catch (e2: Exception) {
                Log.e("CamaraDeReversa", "Error al registrar fallback NetworkCallback", e2)
            }
        }

        onDispose {
            try {
                connectivityManager?.unregisterNetworkCallback(callback)
                connectivityManager?.bindProcessToNetwork(null)
            } catch (_: Exception) {}
        }
    }

    // 1. Lector de bloques de alta velocidad para el stream MJPEG de la ESP32-S3 usando Socket directo
    LaunchedEffect(usarCamaraLocal, wifiNetworkState) {
        if (!usarCamaraLocal) {
            val candidateEndpoints = listOf(
                Pair(80, "/stream"),
                Pair(81, "/stream"),
                Pair(81, "/"),
                Pair(80, "/")
            )
            val reusableBuffer = ByteArray(512 * 1024)

            while (isActive) {
                withContext(Dispatchers.IO) {
                    val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val wifiNet = wifiNetworkState ?: findWifiNetwork(context)
                    if (wifiNet != null) {
                        try {
                            connectivityManager?.bindProcessToNetwork(wifiNet)
                        } catch (_: Exception) {}
                    }

                    var connected = false

                    for (endpoint in candidateEndpoints) {
                        if (!isActive) break
                        var socket: Socket? = null
                        try {
                            socket = Socket()
                            if (wifiNet != null) {
                                try { wifiNet.bindSocket(socket) } catch (_: Exception) {}
                            }
                            socket.connect(InetSocketAddress("192.168.4.1", endpoint.first), 5000)

                            val writer = socket.getOutputStream()
                            val requestStr = "GET ${endpoint.second} HTTP/1.1\r\nHost: 192.168.4.1\r\nConnection: close\r\n\r\n"
                            writer.write(requestStr.toByteArray(Charsets.US_ASCII))
                            writer.flush()

                            val dataInput = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))

                            val statusLine = readHeaderLine(dataInput) ?: continue
                            if (!statusLine.contains("200")) {
                                Log.w("CamaraDeReversa", "Respuesta HTTP no exitosa en puerto ${endpoint.first}${endpoint.second}: $statusLine")
                                continue
                            }

                            Log.d("CamaraDeReversa", "¡Stream Socket conectado exitosamente en puerto ${endpoint.first}${endpoint.second}!")
                            connected = true

                            var frameCount = 0
                            var lastFpsTime = SystemClock.elapsedRealtime()

                            while (isActive) {
                                var contentLength = -1
                                while (isActive) {
                                    val line = readHeaderLine(dataInput) ?: break
                                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                        contentLength = line.substringAfter(":").trim().toIntOrNull() ?: -1
                                    }
                                    if (line.isEmpty()) break
                                }

                                if (contentLength in 100..reusableBuffer.size) {
                                    dataInput.readFully(reusableBuffer, 0, contentLength)

                                    dataInput.mark(2)
                                    val b1 = dataInput.read()
                                    if (b1 == '\r'.code) {
                                        val b2 = dataInput.read()
                                        if (b2 != '\n'.code) dataInput.reset()
                                    } else if (b1 != '\n'.code && b1 != -1) {
                                        dataInput.reset()
                                    }

                                    val bitmap = BitmapFactory.decodeByteArray(reusableBuffer, 0, contentLength)
                                    if (bitmap != null) {
                                        frameCount++
                                        val now = SystemClock.elapsedRealtime()
                                        if (now - lastFpsTime >= 1000L) {
                                            videoFps = frameCount
                                            frameCount = 0
                                            lastFpsTime = now
                                        }

                                        currentFrame = bitmap
                                        detectorHelper.detectLiveStream(bitmap)
                                    }
                                } else {
                                    var bufferPos = 0
                                    var prevByte = 0
                                    var inJpeg = false

                                    while (isActive && bufferPos < reusableBuffer.size) {
                                        val b = dataInput.read()
                                        if (b == -1) break

                                        if (!inJpeg) {
                                            if (prevByte == 0xFF && b == 0xD8) {
                                                inJpeg = true
                                                reusableBuffer[0] = 0xFF.toByte()
                                                reusableBuffer[1] = 0xD8.toByte()
                                                bufferPos = 2
                                            }
                                        } else {
                                            reusableBuffer[bufferPos++] = b.toByte()
                                            if (prevByte == 0xFF && b == 0xD9) {
                                                break
                                            }
                                        }
                                        prevByte = b
                                    }

                                    if (bufferPos > 100) {
                                        val bitmap = BitmapFactory.decodeByteArray(reusableBuffer, 0, bufferPos)
                                        if (bitmap != null) {
                                            frameCount++
                                            val now = SystemClock.elapsedRealtime()
                                            if (now - lastFpsTime >= 1000L) {
                                                videoFps = frameCount
                                                frameCount = 0
                                                lastFpsTime = now
                                            }

                                            currentFrame = bitmap
                                            detectorHelper.detectLiveStream(bitmap)
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.e("CamaraDeReversa", "Error en Socket stream (${endpoint.first}${endpoint.second}): ${e.message}")
                        } finally {
                            try { socket?.close() } catch (_: Exception) {}
                        }
                        if (connected) break
                    }
                }
                delay(1000)
            }
        }
    }

    // 2. Consulta de distancia del sensor ultrasónico cada 1.5 segundos usando Socket directo
    LaunchedEffect(usarCamaraLocal, wifiNetworkState) {
        if (!usarCamaraLocal) {
            val candidateEndpoints = listOf(
                Pair(81, "/distance"),
                Pair(80, "/distance")
            )

            while (isActive) {
                withContext(Dispatchers.IO) {
                    val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val wifiNet = wifiNetworkState ?: findWifiNetwork(context)
                    if (wifiNet != null) {
                        try {
                            connectivityManager?.bindProcessToNetwork(wifiNet)
                        } catch (_: Exception) {}
                    }

                    var success = false

                    for (endpoint in candidateEndpoints) {
                        var socket: Socket? = null
                        try {
                            socket = Socket()
                            if (wifiNet != null) {
                                try { wifiNet.bindSocket(socket) } catch (_: Exception) {}
                            }
                            socket.connect(InetSocketAddress("192.168.4.1", endpoint.first), 3000)

                            val writer = socket.getOutputStream()
                            val requestStr = "GET ${endpoint.second} HTTP/1.1\r\nHost: 192.168.4.1\r\nConnection: close\r\n\r\n"
                            writer.write(requestStr.toByteArray(Charsets.US_ASCII))
                            writer.flush()

                            val dataInput = DataInputStream(BufferedInputStream(socket.getInputStream(), 1024))
                            val statusLine = readHeaderLine(dataInput) ?: continue
                            if (statusLine.contains("200")) {
                                while (isActive) {
                                    val header = readHeaderLine(dataInput) ?: break
                                    if (header.isEmpty()) break
                                }
                                val bodyLine = readHeaderLine(dataInput) ?: ""
                                val parsed = bodyLine.trim().toIntOrNull()
                                if (parsed != null) {
                                    distanceCm = parsed
                                    success = true
                                }
                            }
                        } catch (_: Exception) {
                        } finally {
                            try { socket?.close() } catch (_: Exception) {}
                        }
                        if (success) break
                    }
                    if (!success) {
                        distanceCm = -1
                    }
                }
                delay(1500)
            }
        } else {
            distanceCm = -1
        }
    }

    // 3. Alerta sonora progresiva en el celular (<= 65 cm pita más rápido, <= 20 cm continuo)
    LaunchedEffect(soundMuted, usarCamaraLocal) {
        var isContinuousPlaying = false

        try {
            while (isActive) {
                val dist = distanceCm
                if (soundMuted || usarCamaraLocal || dist !in 5..65 || toneGenerator == null) {
                    if (isContinuousPlaying) {
                        toneGenerator?.stopTone()
                        isContinuousPlaying = false
                    }
                    delay(100)
                } else if (dist <= 20) {
                    if (!isContinuousPlaying) {
                        toneGenerator.startTone(ToneGenerator.TONE_DTMF_8)
                        isContinuousPlaying = true
                    }
                    delay(100)
                } else {
                    if (isContinuousPlaying) {
                        toneGenerator.stopTone()
                        isContinuousPlaying = false
                    }
                    val factor = (dist - 21) / 44f
                    val pausaMs = (45L + (factor * 455f).toLong()).coerceIn(45L, 500L)
                    val duracionPitidoMs = 65

                    toneGenerator.startTone(ToneGenerator.TONE_PROP_BEEP, duracionPitidoMs)
                    delay(duracionPitidoMs + pausaMs)
                }
            }
        } finally {
            if (isContinuousPlaying) {
                toneGenerator?.stopTone()
            }
        }
    }

    val detections = detectionResults?.detections().orEmpty()
    val closestInfo = if (distanceCm in 5..350) {
        obtenerObjetoMasCercano(detections, imageSize.first, imageSize.second)
    } else {
        null
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (usarCamaraLocal) {
            CameraXView(
                onFrameCaptured = { bitmap ->
                    detectorHelper.detectLiveStream(bitmap)
                }
            )
        } else {
            currentFrame?.let { bitmap ->
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Stream ESP32",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        BoundingBoxOverlay(
            detections = detections,
            closestDetection = closestInfo?.first,
            imageWidth = imageSize.first,
            imageHeight = imageSize.second,
            distanceCm = distanceCm
        )

        // Barra superior: FPS, control de sonido y selector de cámara
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (usarCamaraLocal) "Cámara Celular" else "ESP32-S3 • $videoFps FPS",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .background(Color(0xAA000000), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!usarCamaraLocal) {
                    Button(
                        onClick = { soundMuted = !soundMuted },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (soundMuted) Color(0xCC757575) else Color(0xCC43A047)
                        )
                    ) {
                        Text(
                            text = if (soundMuted) "Sonido: OFF" else "Sonido: ON",
                            color = Color.White,
                            fontSize = 12.sp
                        )
                    }
                }

                Button(
                    onClick = {
                        detectionResults = null
                        currentFrame = null
                        usarCamaraLocal = !usarCamaraLocal
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xCC1E88E5))
                ) {
                    Text(
                        text = if (usarCamaraLocal) "Usar ESP32" else "Usar Celular",
                        color = Color.White,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // Alerta inferior: muestra distancia y el posible objeto detectado en ese rango
        if (distanceCm in 5..350) {
            val metros = String.format(Locale.US, "%.2f", distanceCm / 100f)
            val nombreObjeto = closestInfo?.second
            val sujeto = nombreObjeto ?: "Obstáculo"

            val alertColor = when {
                distanceCm <= 20 -> Color(0xE6D32F2F)
                distanceCm <= 65 -> Color(0xDDF57C00)
                else -> Color(0xCC2E7D32)
            }
            val mensaje = when {
                distanceCm <= 20 -> "¡ALTO! $sujeto a $metros m ($distanceCm cm)"
                distanceCm <= 65 -> "¡PRECAUCIÓN! $sujeto a $metros m ($distanceCm cm)"
                nombreObjeto != null -> "$nombreObjeto detectado a $metros m"
                else -> "Distancia libre: $metros m"
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 24.dp)
                    .background(alertColor, RoundedCornerShape(12.dp))
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Text(
                    text = mensaje,
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
fun CameraXView(onFrameCaptured: (Bitmap) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = context as LifecycleOwner
    val executor = remember { Executors.newSingleThreadExecutor() }

    AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)

            cameraProviderFuture.addListener({
                val cameraProvider = cameraProviderFuture.get()

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                val imageAnalyzer = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                    .also { analysis ->
                        analysis.setAnalyzer(executor) { imageProxy ->
                            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
                            val rawBitmap = imageProxy.toBitmap()

                            val bitmap = if (rotationDegrees != 0) {
                                val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                                Bitmap.createBitmap(
                                    rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true
                                )
                            } else {
                                rawBitmap
                            }

                            onFrameCaptured(bitmap)
                            imageProxy.close()
                        }
                    }

                try {
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageAnalyzer
                    )
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }, ContextCompat.getMainExecutor(ctx))

            previewView
        },
        modifier = Modifier.fillMaxSize()
    )
}

@Composable
fun BoundingBoxOverlay(
    detections: List<Detection>,
    closestDetection: Detection?,
    imageWidth: Int,
    imageHeight: Int,
    distanceCm: Int
) {
    val textPaint = remember {
        Paint().apply {
            color = android.graphics.Color.YELLOW
            textSize = 44f
            style = Paint.Style.FILL
            isFakeBoldText = true
            setShadowLayer(4f, 2f, 2f, android.graphics.Color.BLACK)
        }
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val scaleX = size.width / imageWidth.toFloat()
        val scaleY = size.height / imageHeight.toFloat()

        detections.forEach { detection ->
            val box = detection.boundingBox()
            val left = box.left * scaleX
            val top = box.top * scaleY
            val right = box.right * scaleX
            val bottom = box.bottom * scaleY

            val isClosest = (detection == closestDetection)
            val boxColor = when {
                isClosest && distanceCm <= 20 -> Color.Red
                isClosest && distanceCm <= 65 -> Color(0xFFFF9800)
                isClosest -> Color.Green
                else -> Color.Red
            }

            drawRect(
                color = boxColor,
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
                style = Stroke(width = 8f)
            )

            detection.categories().firstOrNull()?.let { category ->
                val rawName = category.categoryName().lowercase(Locale.ROOT)
                val label = TRADUCCIONES_OBJETOS[rawName] ?: category.categoryName()

                val textoDistancia = if (isClosest) {
                    val metros = String.format(Locale.US, "%.2f", distanceCm / 100f)
                    " • $metros m"
                } else {
                    ""
                }

                val texto = "$label$textoDistancia"
                drawContext.canvas.nativeCanvas.drawText(
                    texto,
                    left,
                    (top - 12f).coerceAtLeast(48f),
                    textPaint
                )
            }
        }
    }
}

class ObjectDetectorHelper(
    context: Context,
    private val onResults: (ObjectDetectorResult, Int, Int) -> Unit
) {
    private var objectDetector: ObjectDetector? = null
    private var lastTimestamp = 0L
    private val isBusy = AtomicBoolean(false)

    init {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("efficientdet_lite2.tflite")
            .build()

        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setMaxResults(6)
            .setScoreThreshold(0.40f)
            .setResultListener { result, inputImage ->
                isBusy.set(false)
                onResults(result, inputImage.width, inputImage.height)
            }
            .setErrorListener { e ->
                isBusy.set(false)
                e.printStackTrace()
            }
            .build()

        objectDetector = ObjectDetector.createFromOptions(context, options)
    }

    fun detectLiveStream(bitmap: Bitmap) {
        if (!isBusy.compareAndSet(false, true)) return

        try {
            val now = SystemClock.uptimeMillis()
            val timestamp = if (now <= lastTimestamp) lastTimestamp + 1 else now
            lastTimestamp = timestamp

            val mpImage = BitmapImageBuilder(bitmap).build()
            objectDetector?.detectAsync(mpImage, timestamp)
        } catch (e: Exception) {
            isBusy.set(false)
            e.printStackTrace()
        }
    }

    fun close() {
        objectDetector?.close()
    }
}