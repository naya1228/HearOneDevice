package com.naya.hod

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.lang.ref.WeakReference

// docs/FEATURES.md: 폰 화면
class MainActivity : Activity() {

    companion object {
        private const val REQ_HISTORY = 1
        private const val KEY_PENDING_ID = "pending_id"
        private const val BASE_PADDING = 48
    }

    private lateinit var visualizer: CircleVisualizer
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView
    private lateinit var listenButton: Button
    private lateinit var historyButton: Button
    private lateinit var updateButton: Button
    private var update: Updater.Release? = null

    private var pendingId: String? = null

    private val permissions: Array<String>
        get() = buildList {
            if (Build.VERSION.SDK_INT >= 31) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingId = savedInstanceState?.getString(KEY_PENDING_ID)

        val title = TextView(this).apply {
            text = "HearOneDevice"
            textSize = 28f
            setTextColor(Color.WHITE)
            setOnClickListener {
                val on = DevMode.onTap(this@MainActivity) ?: return@setOnClickListener
                Toast.makeText(this@MainActivity, if (on) "개발 모드 켜짐" else "개발 모드 꺼짐", Toast.LENGTH_SHORT).show()
                renderStats(AudioService.stats)
            }
        }
        val hint = TextView(this).apply {
            text = "PC 앱에서 '공유 시작'을 누르고 화면의 QR을 찍으세요."
            setTextColor(Color.GRAY)
            setPadding(0, 16, 0, 48)
        }
        visualizer = CircleVisualizer(this)
        val scanButton = Button(this).apply {
            text = "QR 스캔해서 연결"
            setOnClickListener { scanQr() }
        }
        listenButton = Button(this).apply { setOnClickListener { toggle() } }
        historyButton = Button(this).apply {
            text = "PC 연결 기록"
            @Suppress("DEPRECATION")
            setOnClickListener { startActivityForResult(Intent(this@MainActivity, HistoryActivity::class.java), REQ_HISTORY) }
        }
        updateButton = Button(this).apply { visibility = View.GONE }
        statusView = TextView(this).apply {
            setTextColor(Color.rgb(0xFD, 0x60, 0x00))
            setPadding(0, 48, 0, 0)
            gravity = Gravity.CENTER
        }
        statsView = TextView(this).apply {
            setTextColor(Color.GRAY)
            textSize = 12f
            setPadding(0, 16, 0, 0)
            gravity = Gravity.CENTER
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(BASE_PADDING, BASE_PADDING, BASE_PADDING, BASE_PADDING)
            addView(title)
            addView(hint)
            val size = (240 * resources.displayMetrics.density).toInt()
            addView(visualizer, LinearLayout.LayoutParams(size, size).apply {
                bottomMargin = (24 * resources.displayMetrics.density).toInt()
            })
            addView(scanButton)
            addView(listenButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (16 * resources.displayMetrics.density).toInt() })
            addView(historyButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(updateButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(statusView)
            addView(statsView)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(0x1F, 0x1F, 0x1E))
            addView(content)
            setOnApplyWindowInsetsListener { _, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    content.setPadding(
                        BASE_PADDING + bars.left,
                        BASE_PADDING + bars.top,
                        BASE_PADDING + bars.right,
                        BASE_PADDING + bars.bottom,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    content.setPadding(
                        BASE_PADDING + insets.systemWindowInsetLeft,
                        BASE_PADDING + insets.systemWindowInsetTop,
                        BASE_PADDING + insets.systemWindowInsetRight,
                        BASE_PADDING + insets.systemWindowInsetBottom,
                    )
                }
                insets
            }
        }
        setContentView(scroll)

        handleLink(intent)
        val self = WeakReference(this)
        Updater.check(this) { release ->
            if (release == null) return@check
            val act = self.get() ?: return@check
            if (act.isFinishing || act.isDestroyed) return@check
            act.runOnUiThread {
                if (!act.isFinishing && !act.isDestroyed) act.showUpdate(release)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingId?.let { outState.putString(KEY_PENDING_ID, it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLink(intent)
    }

    override fun onResume() {
        super.onResume()
        AudioService.onStatus = { s -> runOnUiThread { render(s) } }
        AudioService.onStats = { s -> runOnUiThread { renderStats(s) } }
        render(AudioService.status)
        renderStats(AudioService.stats)
        update?.let { showUpdate(it) }
        visualizer.wake()
    }

    override fun onPause() {
        AudioService.onStatus = null
        AudioService.onStats = null
        super.onPause()
    }

    private fun showUpdate(release: Updater.Release) {
        update = release
        updateButton.isEnabled = true
        updateButton.text = "새 버전 v${release.version} 설치"
        updateButton.visibility = View.VISIBLE
        updateButton.setOnClickListener {
            updateButton.isEnabled = false
            updateButton.text = "받는 중..."
            val self = WeakReference(this)
            Updater.install(this, release) { error ->
                val act = self.get() ?: return@install
                if (act.isFinishing || act.isDestroyed) return@install
                act.runOnUiThread {
                    if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                    act.render("업데이트를 받지 못했어요: $error")
                    act.showUpdate(release)
                }
            }
        }
    }

    private fun renderStats(stats: String?) {
        val show = stats != null && DevMode.isOn(this)
        statsView.text = if (show) stats else ""
        statsView.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun render(status: String) {
        statusView.text = status
        val last = SavedPcs.last(this)
        listenButton.visibility = if (AudioService.isRunning || last != null) View.VISIBLE else View.GONE
        historyButton.visibility = if (last != null) View.VISIBLE else View.GONE
        listenButton.text = if (AudioService.isRunning) "정지" else "마지막 PC(${last?.label})로 듣기"
        if (AudioService.isRunning) visualizer.wake()
    }

    private fun handleLink(intent: Intent?) {
        val link = Protocol.parseLink(intent?.dataString) ?: return
        intent?.data = null
        if (link.key == null) {
            render("PC 앱이 옛 버전이에요. PC 앱을 업데이트해 주세요")
            return
        }
        val existing = SavedPcs.find(this, link.id)
        if (existing != null && existing.key == link.key) {
            connectLink(link)
            return
        }
        val title: String
        val message: String
        if (existing != null && existing.key.isNotEmpty()) {
            title = "연결 열쇠 변경"
            message = "이미 저장된 ${existing.label}의 열쇠가 다릅니다. 새 열쇠로 덮어쓰고 연결할까요?"
        } else {
            title = "새 PC 연결"
            val label = link.name?.ifBlank { null } ?: "PC ${link.id}"
            message = "${label}을(를) 추가하고 연결할까요?"
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("연결") { _, _ -> connectLink(link) }
            .setNegativeButton("취소", null)
            .show()
    }

    // docs/PROTOCOL.md: 찾기
    private fun connectLink(link: Protocol.Link) {
        if (link.key == null) {
            render("PC 앱이 옛 버전이에요. PC 앱을 업데이트해 주세요")
            return
        }
        SavedPcs.remember(this, link)
        connect(link.id)
    }

    private fun scanQr() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { code ->
                val link = Protocol.parseLink(code.rawValue)
                if (link != null) connectLink(link) else render("HearOneDevice QR이 아니에요")
            }
            .addOnFailureListener { render("QR 스캐너를 열 수 없어요: ${it.message}") }
    }

    private fun toggle() {
        if (AudioService.isRunning) {
            startService(Intent(this, AudioService::class.java).setAction(AudioService.ACTION_STOP))
        } else {
            SavedPcs.last(this)?.let { connect(it.id) }
        }
    }

    @Deprecated("Activity 기본 API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val id = data?.getStringExtra(HistoryActivity.EXTRA_ID)
        if (requestCode == REQ_HISTORY && resultCode == RESULT_OK && id != null) connect(id)
    }

    private fun connect(id: String) {
        if (SavedPcs.find(this, id)?.canConnect != true) {
            render("이 PC는 QR을 다시 찍어야 해요 (연결 방식이 바뀜)")
            return
        }
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            pendingId = id
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        SavedPcs.touch(this, id)
        startForegroundService(
            Intent(this, AudioService::class.java)
                .setAction(AudioService.ACTION_START)
                .putExtra(AudioService.EXTRA_ID, id)
        )
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        val id = pendingId
        pendingId = null
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) {
            id?.let { connect(it) }
        } else {
            render("블루투스·알림 권한이 있어야 들을 수 있어요")
        }
    }
}
