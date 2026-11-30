package com.metavitae.wizzar

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The test diary: one line per thing worth measuring, kept on the phone only (no internet in this build).
 * CC reads it over adb: /sdcard/Android/data/com.metavitae.wizzar/files/diary.csv
 */
class Diary(private val ctx: Context) {
    private val file = File(ctx.getExternalFilesDir(null), "diary.csv")
    private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    init { if (!file.exists()) file.writeText("time,kind,detail\n") }

    @Synchronized fun add(kind: String, detail: String) {
        file.appendText("${clock.format(Date())},$kind,\"${detail.replace("\"", "'")}\"\n")
    }

    /** Battery temperature in °C (the phone's own heat reading). */
    fun tempC(): Float {
        val i: Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    }
}
