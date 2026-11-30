package io.github.p3overlay

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.pow

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ACTION_USB_PERMISSION = "io.github.p3overlay.USB_PERMISSION"
        private val EMISSIVITY = doubleArrayOf(0.98, 0.95, 0.90, 0.80, 0.60, 0.30, 0.10)
        private val EMISSIVITY_NAMES = arrayOf(
            "0,98 – huid, water", "0,95 – matte verf, isolatietape, kunststof", "0,90 – hout, baksteen, PCB",
            "0,80 – geoxideerd metaal", "0,60 – ruw metaal", "0,30 – licht geoxideerd aluminium", "0,10 – blank metaal (onbetrouwbaar)",
        )
        private val BASELINES_CM = intArrayOf(2, 5, 10, 13, 15, 17, 20)
    }

    private lateinit var preview: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var statusText: TextView
    private lateinit var opacityLabel: TextView
    private lateinit var thresholdLabel: TextView
    private lateinit var distanceLabel: TextView
    private lateinit var thresholdRow: LinearLayout
    private lateinit var prefs: SharedPreferences
    private lateinit var usbManager: UsbManager

    private var cameraProvider: ProcessCameraProvider? = null
    private var capture: CaptureLoop? = null
    private var renderer: ThermalRenderer? = null
    private var permissionAsked = false

    private var mode = OverlayMode.OVERLAY
    private var paletteIndex = 0
    private var useFrontCamera = false
    private var gainHigh = true
    private var emissivity = 0.95
    private var rangeLocked = false
    private var threshold = 0.6
    private var deviceInfo = ""

    private val buttons = HashMap<String, Button>()

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) bindCamera() else toast("Zonder camera-toestemming werkt alleen de thermische weergave")
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) startCaptureIfPossible()
                    else setStatus("Geen USB-toestemming. Koppel de P3 los en weer aan om het opnieuw te proberen.")
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val dev = deviceFrom(intent)
                    if (dev == null || Model.isSupported(dev.vendorId, dev.productId)) {
                        stopCapture()
                        permissionAsked = false
                        overlay.clearFrame("P3 losgekoppeld")
                        setStatus("P3 losgekoppeld")
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        preview = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        statusText = findViewById(R.id.status)
        opacityLabel = findViewById(R.id.opacityLabel)
        thresholdLabel = findViewById(R.id.thresholdLabel)
        distanceLabel = findViewById(R.id.distanceLabel)
        thresholdRow = findViewById(R.id.thresholdRow)
        preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE

        prefs = getSharedPreferences("settings", MODE_PRIVATE)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        loadSettings()
        setupControls()
        overlay.onAlignmentChanged = { saveSettings() }

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        ProcessCameraProvider.getInstance(this).also { future ->
            future.addListener({
                cameraProvider = future.get()
                if (hasCameraPermission()) bindCamera() else cameraPermission.launch(Manifest.permission.CAMERA)
            }, ContextCompat.getMainExecutor(this))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            permissionAsked = false
            startCaptureIfPossible()
        }
    }

    override fun onResume() {
        super.onResume()
        startCaptureIfPossible()
    }

    override fun onPause() {
        super.onPause()
        stopCapture()
        saveSettings()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(usbReceiver)
    }

    // ---------------------------------------------------------------- phone camera
    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        provider.unbindAll()
        if (mode == OverlayMode.THERMAL || !hasCameraPermission()) return
        val p = Preview.Builder().build()
        p.setSurfaceProvider(preview.surfaceProvider)
        val selector = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            provider.bindToLifecycle(this, selector, p)
        } catch (e: Exception) {
            toast("Telefooncamera niet beschikbaar: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- thermal camera
    private fun deviceFrom(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)

    private fun findCamera(): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { Model.isSupported(it.vendorId, it.productId) }

    private fun startCaptureIfPossible() {
        if (capture != null) return
        val device = findCamera()
        if (device == null) {
            overlay.clearFrame("Sluit de P3 aan op de USB-C-poort")
            setStatus("Geen P3 gevonden")
            return
        }
        if (!usbManager.hasPermission(device)) {
            if (!permissionAsked) {
                permissionAsked = true
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags)
                usbManager.requestPermission(device, pi)
                setStatus("Wacht op USB-toestemming…")
            }
            return
        }
        val model = Model.fromPid(device.productId)
        overlay.setModel(model)
        val r = ThermalRenderer(model).also { applyRendererSettings(it) }
        renderer = r
        val loop = CaptureLoop(
            transportFactory = { AndroidUsbTransport.open(usbManager, device) },
            model = model,
            renderer = r,
            onFrame = { f -> overlay.setFrame(f) },
            onStatus = { s -> runOnUiThread { setStatus(s) } },
            onError = { e -> runOnUiThread { captureFailed(e) } },
        )
        capture = loop
        loop.start()
        if (!gainHigh) loop.requestGain(false)
        statusTicker()
    }

    private fun captureFailed(message: String) {
        stopCapture()
        overlay.clearFrame("Fout: $message")
        setStatus("Fout: $message — tik op ‘Verbind’ om opnieuw te proberen")
    }

    private fun stopCapture() {
        val loop = capture ?: return
        capture = null
        loop.shutdown()
        try { loop.join(2500) } catch (_: InterruptedException) { }
    }

    /** Refresh the status line twice a second while streaming. */
    private fun statusTicker() {
        statusText.postDelayed(object : Runnable {
            override fun run() {
                val loop = capture ?: return
                val f = overlay.currentFrame()
                if (f != null) {
                    deviceInfo = loop.deviceInfo
                    setStatus(String.format(Locale.getDefault(),
                        "%s · %.0f fps · ε %.2f · gain %s%s\nmidden %.1f °C   min %.1f   max %.1f",
                        deviceInfo, f.fps, emissivity, if (gainHigh) "hoog" else "laag",
                        if (rangeLocked) " · bereik vast" else "", f.centerC, f.minC, f.maxC))
                }
                statusText.postDelayed(this, 500)
            }
        }, 500)
    }

    // ---------------------------------------------------------------- controls
    private fun setupControls() {
        val opacity = findViewById<SeekBar>(R.id.opacity)
        opacity.progress = (overlay.opacity * 100).toInt()
        opacityLabel.text = "Dekking ${opacity.progress}%"
        opacity.setOnSeekBarChangeListener(seekListener { p ->
            overlay.opacity = p / 100f; opacityLabel.text = "Dekking $p%"
        })

        val thr = findViewById<SeekBar>(R.id.threshold)
        thr.progress = (threshold * 100).toInt()
        thresholdLabel.text = "Drempel ${thr.progress}%"
        thr.setOnSeekBarChangeListener(seekListener { p ->
            threshold = p / 100.0; renderer?.threshold = threshold; thresholdLabel.text = "Drempel $p%"
        })

        val dist = findViewById<SeekBar>(R.id.distance)
        dist.progress = prefs.getInt("distanceProgress", 60)
        applyDistance(dist.progress)
        dist.setOnSeekBarChangeListener(seekListener { p -> applyDistance(p) })

        addButton("mode", modeLabel()) {
            mode = OverlayMode.entries[(mode.ordinal + 1) % OverlayMode.entries.size]
            applyMode(); saveSettings()
        }
        addButton("palette", "Palet: ${Palettes.all[paletteIndex].name}") {
            paletteIndex = (paletteIndex + 1) % Palettes.all.size
            renderer?.palette = Palettes.all[paletteIndex]
            buttons["palette"]?.text = "Palet: ${Palettes.all[paletteIndex].name}"
            saveSettings()
        }
        addButton("align", "Uitlijnen") {
            overlay.alignMode = !overlay.alignMode
            buttons["align"]?.text = if (overlay.alignMode) "Klaar ✓" else "Uitlijnen"
            if (!overlay.alignMode) saveSettings()
        }
        addButton("rotate", "Draai ↻") { overlay.rotationQuarter += 1; saveSettings() }
        addButton("mirror", "Spiegel ⇋") { overlay.mirror = !overlay.mirror; saveSettings() }
        addButton("range", rangeLabel()) {
            rangeLocked = !rangeLocked
            renderer?.rangeLocked = rangeLocked
            buttons["range"]?.text = rangeLabel()
        }
        addButton("photo", "📷 Foto") { takeSnapshot() }
        addButton("nuc", "NUC / kalibreer") { capture?.requestShutter() ?: toast("Geen camera verbonden") }
        addButton("gain", gainLabel()) {
            gainHigh = !gainHigh
            capture?.requestGain(gainHigh)
            renderer?.resetRange()
            buttons["gain"]?.text = gainLabel()
            saveSettings()
        }
        addButton("eps", epsLabel()) { chooseEmissivity() }
        addButton("cam", camLabel()) {
            useFrontCamera = !useFrontCamera
            buttons["cam"]?.text = camLabel()
            bindCamera(); saveSettings()
        }
        addButton("baseline", baselineLabel()) { chooseBaseline() }
        addButton("spot", "Meetpunt wissen") { overlay.clearSpot() }
        addButton("connect", "Verbind") {
            permissionAsked = false
            stopCapture()
            startCaptureIfPossible()
        }
        applyMode()
    }

    private fun seekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) { if (fromUser) onChange(progress) }
        override fun onStartTrackingTouch(seekBar: SeekBar) {}
        override fun onStopTrackingTouch(seekBar: SeekBar) { saveSettings() }
    }

    private fun addButton(key: String, text: String, onClick: () -> Unit) {
        val b = Button(this).apply {
            this.text = text
            setAllCaps(false)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.btn_bg)
            minHeight = 0; minimumHeight = 0
            val pad = (10 * resources.displayMetrics.density).toInt()
            setPadding(pad * 3 / 2, pad, pad * 3 / 2, pad)
            setOnClickListener { onClick() }
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.marginEnd = (6 * resources.displayMetrics.density).toInt()
        findViewById<LinearLayout>(R.id.buttonBar).addView(b, lp)
        buttons[key] = b
    }

    private fun modeLabel() = "Modus: ${mode.label}"
    private fun rangeLabel() = if (rangeLocked) "Bereik: vast" else "Bereik: auto"
    private fun gainLabel() = if (gainHigh) "Gain: hoog (−20…150 °C)" else "Gain: laag (0…550 °C)"
    private fun epsLabel() = String.format(Locale.getDefault(), "ε %.2f", emissivity)
    private fun camLabel() = if (useFrontCamera) "Camera: voor" else "Camera: achter"
    private fun baselineLabel() = "Lensafstand ${(overlay.baselineM * 100).toInt()} cm"

    private fun applyMode() {
        renderer?.mode = mode
        overlay.thermalOnly = mode == OverlayMode.THERMAL
        thresholdRow.visibility = if (mode == OverlayMode.HOT || mode == OverlayMode.COLD) android.view.View.VISIBLE else android.view.View.GONE
        buttons["mode"]?.text = modeLabel()
        bindCamera()
    }

    private fun applyDistance(p: Int) {
        if (p >= 100) {
            overlay.invDistance = 0.0
            distanceLabel.text = "Afstand ∞"
        } else {
            val d = 0.2 * 10.0.pow(2.0 * p / 99.0)
            overlay.invDistance = 1.0 / d
            distanceLabel.text = if (d < 1) String.format(Locale.getDefault(), "Afstand %.0f cm", d * 100)
            else String.format(Locale.getDefault(), "Afstand %.1f m", d)
        }
    }

    private fun applyRendererSettings(r: ThermalRenderer) {
        r.palette = Palettes.all[paletteIndex]
        r.mode = mode
        r.threshold = threshold
        r.emissivity = emissivity
        r.rangeLocked = rangeLocked
    }

    private fun chooseEmissivity() {
        val current = EMISSIVITY.indexOfFirst { kotlin.math.abs(it - emissivity) < 0.001 }
        AlertDialog.Builder(this)
            .setTitle("Emissiviteit")
            .setSingleChoiceItems(EMISSIVITY_NAMES, current) { d, which ->
                emissivity = EMISSIVITY[which]
                renderer?.emissivity = emissivity
                buttons["eps"]?.text = epsLabel()
                saveSettings()
                d.dismiss()
            }
            .show()
    }

    private fun chooseBaseline() {
        val names = BASELINES_CM.map { "$it cm" }.toTypedArray()
        val current = BASELINES_CM.indexOfFirst { it == (overlay.baselineM * 100).toInt() }
        AlertDialog.Builder(this)
            .setTitle("Afstand telefooncamera ↔ P3-lens")
            .setSingleChoiceItems(names, current) { d, which ->
                overlay.baselineM = BASELINES_CM[which] / 100.0
                buttons["baseline"]?.text = baselineLabel()
                saveSettings()
                d.dismiss()
            }
            .show()
    }

    // ---------------------------------------------------------------- snapshot
    private fun takeSnapshot() {
        val f = overlay.currentFrame() ?: run { toast("Nog geen thermisch beeld"); return }
        val raw = f.raw.copyOf()
        val w = f.width; val h = f.height
        val eps = f.emissivity; val refl = f.reflectedC
        val out = Bitmap.createBitmap(overlay.width, overlay.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        if (mode != OverlayMode.THERMAL) preview.bitmap?.let { c.drawBitmap(it, 0f, 0f, null) }
        overlay.draw(c)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        thread(name = "P3-save") {
            try {
                val png = ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                val p = Saver.save(this, "P3_$stamp.png", "image/png", png, true)
                Saver.save(this, "P3_${stamp}_celsius.csv", "text/csv", Saver.csv(raw, w, h, eps, refl), false)
                Saver.save(this, "P3_${stamp}_raw16.pgm", "image/x-portable-graymap", Saver.pgm16(raw, w, h), false)
                runOnUiThread { toast("Opgeslagen: $p (+ CSV en PGM in Downloads/P3Overlay)") }
            } catch (e: Exception) {
                runOnUiThread { toast("Opslaan mislukt: ${e.message}") }
            }
        }
    }

    // ---------------------------------------------------------------- settings
    private fun loadSettings() {
        mode = OverlayMode.entries.getOrElse(prefs.getInt("mode", 0)) { OverlayMode.OVERLAY }
        paletteIndex = prefs.getInt("palette", 0).coerceIn(0, Palettes.all.size - 1)
        useFrontCamera = prefs.getBoolean("front", false)
        gainHigh = prefs.getBoolean("gainHigh", true)
        emissivity = prefs.getFloat("eps", 0.95f).toDouble()
        threshold = prefs.getFloat("threshold", 0.6f).toDouble()
        overlay.opacity = prefs.getFloat("opacity", 0.6f)
        overlay.rotationQuarter = prefs.getInt("rotation", 0)
        overlay.mirror = prefs.getBoolean("mirror", false)
        overlay.userScale = prefs.getFloat("scale", 0.8f)
        overlay.offsetX = prefs.getFloat("offX", 0f)
        overlay.offsetY = prefs.getFloat("offY", 0f)
        overlay.baselineM = prefs.getFloat("baseline", 0.15f).toDouble()
        overlay.calInvDistance = prefs.getFloat("calInvD", 0.0f).toDouble()
    }

    private fun saveSettings() {
        prefs.edit()
            .putInt("mode", mode.ordinal)
            .putInt("palette", paletteIndex)
            .putBoolean("front", useFrontCamera)
            .putBoolean("gainHigh", gainHigh)
            .putFloat("eps", emissivity.toFloat())
            .putFloat("threshold", threshold.toFloat())
            .putFloat("opacity", overlay.opacity)
            .putInt("rotation", overlay.rotationQuarter)
            .putBoolean("mirror", overlay.mirror)
            .putFloat("scale", overlay.userScale)
            .putFloat("offX", overlay.offsetX)
            .putFloat("offY", overlay.offsetY)
            .putFloat("baseline", overlay.baselineM.toFloat())
            .putFloat("calInvD", overlay.calInvDistance.toFloat())
            .putInt("distanceProgress", findViewById<SeekBar>(R.id.distance).progress)
            .apply()
    }

    private fun setStatus(s: String) { statusText.text = s }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
