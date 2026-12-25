package com.neostream.app.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import com.neostream.app.runtime.Sessions
import org.json.JSONObject
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import com.google.android.material.card.MaterialCardView
import com.neostream.app.R
import com.neostream.app.data.NeoStreamSettingsStore
import com.neostream.app.model.StreamingService
import com.neostream.app.runtime.MicroRuntimeManager
import com.neostream.app.updater.GitHubUpdater
import com.neostream.app.updater.UpdateController

/**
 * Car-screen Hub: one big brand tile per streaming service (2x2 on phones portrait and on the
 * EX5 via layout-sw1200dp, 4-in-a-row on phones landscape), press-scale + brand focus glow, and a
 * live "▶ เล่นต่อได้ทันที (เหลือ M:SS)" badge on the service still parked in the runtime.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        /** Legacy Hub "Continue Watching" SharedPreferences file (removed feature). */
        private const val LEGACY_CONTINUE_PREFS = "neostream_continue_watching"
        private const val PRESS_SCALE = 0.96f
        private const val BADGE_TICK_MS = 1_000L
    }

    private data class ServiceCard(
        val service: StreamingService,
        val card: MaterialCardView,
        val badge: TextView,
        val accent: Int
    )

    private val cards = mutableListOf<ServiceCard>()
    private val handler = Handler(Looper.getMainLooper())
    private var strokeIdlePx = 1
    private var strokeFocusPx = 3
    private var updateUi: HubUpdateUi? = null

    private val badgeTicker = object : Runnable {
        override fun run() {
            refreshResumeBadges()
            handler.postDelayed(this, BADGE_TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge on pure black: DisplaySafeAreaHelper owns all safe-area padding (no double insets).
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        // Drop the stored playback history left over from the old Hub.
        runCatching { deleteSharedPreferences(LEGACY_CONTINUE_PREFS) }

        val settingsStore = NeoStreamSettingsStore.create(this)
        val resolver = MicroRuntimeManager.prepareRuntimeWorkspace(this)

        DisplaySafeAreaHelper.applyToActivity(
            activity = this,
            rootView = findViewById(R.id.mainRoot),
            forceEx5Profile = settingsStore.forceEx5SafeArea,
            detectedUserId = resolver.detectedUserId
        )

        strokeIdlePx = resources.getDimensionPixelSize(R.dimen.hub_card_stroke)
        strokeFocusPx = resources.getDimensionPixelSize(R.dimen.hub_card_stroke_focus)
        bindServiceCard(R.id.cardNetflix, StreamingService.NETFLIX, R.drawable.bg_card_netflix)
        bindServiceCard(R.id.cardDisneyPlus, StreamingService.DISNEY_PLUS, R.drawable.bg_card_disneyplus)
        bindServiceCard(R.id.cardHboMax, StreamingService.HBO_MAX, R.drawable.bg_card_hbomax)
        bindServiceCard(R.id.cardPrimeVideo, StreamingService.PRIME_VIDEO, R.drawable.bg_card_primevideo)

        // In-App Updater: keep /data clean (each update APK is ~137 MB) unless one is mid-flight.
        if (!UpdateController.holdsUpdateFile) {
            runCatching { GitHubUpdater.purgeStaleDownloads(this) }
        }
        updateUi = HubUpdateUi(this).also { it.bind() }

        handleLaunchIntentExtras(intent)
    }

    private var busy = false
    private fun updateMode() {
        findViewById<TextView>(R.id.hubOptions).apply {
            text = when {
                busy -> "กำลังจัดการพื้นที่…"
                Sessions.guest(context) -> "โหมดแขก  •  ออกจากโหมดแขก  ›"
                else -> "ตั้งค่า  •  โหมดแขก  •  พื้นที่จัดเก็บ  ›"
            }
            setOnClickListener { hubTools() }
        }
    }

    private fun hubTools() {
        if (busy) return
        val guest = Sessions.guest(this)
        val choices = arrayOf(if (guest) "ออกจากโหมดแขกและลบข้อมูลแขก" else "เริ่มโหมดแขก",
            "ล้างแคชเว็บและเก็บการเข้าสู่ระบบ", "ปิดเอนจินทันที")
        val dialog = AlertDialog.Builder(this).setTitle("${getString(R.string.app_name)}  •  ${com.neostream.app.BuildConfig.VERSION_NAME}")
            .setItems(choices) { _, index ->
                AlertDialog.Builder(this).setTitle(choices[index])
                    .setMessage("การเล่นปัจจุบันจะหยุดลง" + if (index == 0 && !guest)
                        "\nใช้โปรไฟล์แยกจนกว่าจะออกจากโหมดแขก ผู้ใช้ทุกคนสลับกลับได้" else "")
                    .setNegativeButton("ยกเลิก",null).setPositiveButton("ตกลง") { _,_ ->
                        busy = true
                        updateMode()
                        lifecycleScope.launch {
                            val result = withContext(Dispatchers.IO) { runCatching {
                                if (index == 2) MicroRuntimeManager.stopEngine()
                                else MicroRuntimeManager.maintain(applicationContext,index == 0)
                            } }
                            busy = false
                            updateMode()
                            refreshResumeBadges()
                            android.widget.Toast.makeText(this@MainActivity,
                                if (result.isSuccess) "เสร็จแล้ว" else "ทำรายการไม่สำเร็จ", 0).show()
                        }
                    }.show()
            }.setNegativeButton("ปิด",null).show()
        lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) {
                filesDir.walkTopDown().onEnter { it.absoluteFile == it.canonicalFile }
                    .filter { it.isFile }.sumOf { it.length() } / 1048576
            }
            if (dialog.isShowing) dialog.setTitle("ข้อมูลแอป $size MB  •  ว่าง " + filesDir.usableSpace / 1048576 + " MB")
        }
    }

    override fun onResume() {
        updateMode()
        super.onResume()
        cards.forEach { resetCardVisual(it) }
        handler.removeCallbacks(badgeTicker)
        handler.post(badgeTicker)
        updateUi?.onResume()
    }

    override fun onDestroy() {
        updateUi?.release()
        updateUi = null
        super.onDestroy()
    }

    override fun onPause() {
        handler.removeCallbacks(badgeTicker)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntentExtras(intent)
    }

    private fun handleLaunchIntentExtras(intent: Intent?) {
        val directUrl = intent?.getStringExtra(PlayerActivity.EXTRA_CONTENT_URL) ?: return
        if (busy || directUrl.isBlank()) return
        val service = StreamingService.fromId(intent.getStringExtra(PlayerActivity.EXTRA_SERVICE_ID))
        if (!Sessions.allowed(service, directUrl) && directUrl != service.homeUrl) return
        val title = intent.getStringExtra(PlayerActivity.EXTRA_TITLE).orEmpty().ifBlank { service.displayName }
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_SERVICE_ID, service.id)
            putExtra(PlayerActivity.EXTRA_CONTENT_URL, directUrl)
            putExtra(PlayerActivity.EXTRA_TITLE, title)
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindServiceCard(cardId: Int, service: StreamingService, @DrawableRes bgGradient: Int) {
        val card = findViewById<MaterialCardView>(cardId) ?: return
        val accent = Color.parseColor(service.accentColorHex)
        // Full-bleed brand surface: the gradient fills the whole tile and the card clips it to its
        // rounded outline (the gradient also carries hub_card_corner) -> no box-in-a-box.
        card.findViewById<View>(R.id.cardContent).background = ContextCompat.getDrawable(this, bgGradient)
        card.clipToOutline = true
        card.contentDescription = service.displayName
        card.findViewById<ImageView>(R.id.ivServiceLogo).setImageResource(service.cardDrawableRes)
        val entry = ServiceCard(service, card, card.findViewById(R.id.tvResumeBadge), accent)
        cards += entry
        resetCardVisual(entry)

        card.setOnClickListener { launchService(service) }
        // Press: soft 0.96 scale + brand-coloured edge glow (touch returns false -> click still fires).
        card.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(PRESS_SCALE).scaleY(PRESS_SCALE).setDuration(110L)
                        .setInterpolator(DecelerateInterpolator()).start()
                    applyGlow(entry, true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(160L)
                        .setInterpolator(DecelerateInterpolator()).start()
                    if (!v.isFocused) applyGlow(entry, false)
                }
            }
            false
        }
        // Rotary / D-pad focus ring in the service colour.
        card.setOnFocusChangeListener { _, hasFocus -> applyGlow(entry, hasFocus) }
    }

    private fun applyGlow(entry: ServiceCard, on: Boolean) {
        entry.card.strokeColor = if (on) entry.accent else ColorUtils.setAlphaComponent(entry.accent, 0x40)
        entry.card.strokeWidth = if (on) strokeFocusPx else strokeIdlePx
        entry.card.rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(entry.accent, 0x33))
    }

    private fun resetCardVisual(entry: ServiceCard) {
        entry.card.animate().cancel()
        entry.card.scaleX = 1f
        entry.card.scaleY = 1f
        applyGlow(entry, entry.card.isFocused)
    }

    /** P1-7: badge on the service parked in the runtime, counting down the 10-minute idle timer. */
    private fun refreshResumeBadges() {
        val parked = MicroRuntimeManager.parkedSession()
        cards.forEach { entry ->
            val isParked = parked != null && parked.first == entry.service.homeUrl
            if (isParked) {
                val totalSec = (parked!!.second + 999L) / 1000L
                val label = String.format(java.util.Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
                entry.badge.text = getString(R.string.hub_resume_badge, label)
                if (entry.badge.visibility != View.VISIBLE) {
                    entry.badge.alpha = 0f
                    entry.badge.visibility = View.VISIBLE
                    entry.badge.animate().alpha(1f).setDuration(220L).start()
                }
            } else if (Sessions.saved(this,entry.service) != null) {
                entry.badge.text = "▶  ดูต่อ"
                entry.badge.alpha = 1f
                entry.badge.visibility = View.VISIBLE
            } else if (entry.badge.visibility == View.VISIBLE) {
                entry.badge.visibility = View.GONE
            }
        }
    }

    private fun launchService(service: StreamingService) {
        if (busy) return
        val point = Sessions.saved(this,service)
        if (point == null || MicroRuntimeManager.parkedSession()?.first == service.homeUrl) {
            openService(service,null)
            return
        }
        val time = com.neostream.app.model.MediaStatsParser.formatTimecode(point.optLong("position"))
        AlertDialog.Builder(this).setTitle(point.optString("title").ifBlank { service.displayName })
            .setPositiveButton("ดูต่อ $time") { _,_ -> openService(service,point) }
            .setNegativeButton("หน้าแรก") { _,_ -> openService(service,null) }
            .setNeutralButton("ลบรายการ") { _,_ ->
                Sessions.options(this).edit().remove("last." + service.id).apply()
                refreshResumeBadges()
            }.show()
    }

    private fun openService(service: StreamingService, point: JSONObject?) {
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_SERVICE_ID, service.id)
            putExtra(PlayerActivity.EXTRA_CONTENT_URL, point?.optString("url") ?: service.homeUrl)
            putExtra(PlayerActivity.EXTRA_TITLE, service.displayName)
            putExtra(PlayerActivity.EXTRA_SUBTITLE, "")
            putExtra(PlayerActivity.EXTRA_INITIAL_POSITION_SEC, point?.optLong("position") ?: 0L)
            putExtra(PlayerActivity.EXTRA_INITIAL_DURATION_SEC, point?.optLong("duration") ?: 0L)
        })
    }
}
