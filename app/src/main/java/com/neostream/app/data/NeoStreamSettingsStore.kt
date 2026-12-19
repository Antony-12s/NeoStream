package com.neostream.app.data

import android.content.Context
import com.neostream.app.model.UiScaleOption
import com.neostream.app.model.ViewportPreset

class NeoStreamSettingsStore(private val storage: KeyValueStorage) {
    companion object {
        private const val KEY_DEFAULT_UI_SCALE = "default_ui_scale"
        private const val KEY_DEFAULT_VIEWPORT = "default_viewport"
        private const val KEY_FORCE_EX5_SAFE_AREA = "force_ex5_safe_area"
        private const val KEY_GEAR_X_RATIO = "gear_x_ratio"
        private const val KEY_GEAR_Y_RATIO = "gear_y_ratio"
        private const val KEY_MOBILE_UI_ENABLED = "mobile_ui_enabled"

        fun create(context: Context): NeoStreamSettingsStore {
            val prefs = context.getSharedPreferences("neostream_settings", Context.MODE_PRIVATE)
            return NeoStreamSettingsStore(SharedPrefsStorage(prefs))
        }
    }

    var defaultUiScale: UiScaleOption
        get() = UiScaleOption.fromId(storage.getString(KEY_DEFAULT_UI_SCALE))
        set(value) = storage.putString(KEY_DEFAULT_UI_SCALE, value.id)

    var defaultViewport: ViewportPreset
        get() = ViewportPreset.fromId(storage.getString(KEY_DEFAULT_VIEWPORT))
        set(value) = storage.putString(KEY_DEFAULT_VIEWPORT, value.id)

    var forceEx5SafeArea: Boolean
        get() = storage.getBoolean(KEY_FORCE_EX5_SAFE_AREA, false)
        set(value) = storage.putBoolean(KEY_FORCE_EX5_SAFE_AREA, value)

    var gearXRatio: Float
        get() = storage.getString(KEY_GEAR_X_RATIO)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0.94f
        set(value) = storage.putString(KEY_GEAR_X_RATIO, value.coerceIn(0f, 1f).toString())

    /** Responsive Mobile-Touch CSS injected via WebExtension (default ON). */
    var mobileUiEnabled: Boolean
        get() = storage.getBoolean(KEY_MOBILE_UI_ENABLED, true)
        set(value) = storage.putBoolean(KEY_MOBILE_UI_ENABLED, value)

    var gearYRatio: Float
        get() = storage.getString(KEY_GEAR_Y_RATIO)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0.06f
        set(value) = storage.putString(KEY_GEAR_Y_RATIO, value.coerceIn(0f, 1f).toString())
}
