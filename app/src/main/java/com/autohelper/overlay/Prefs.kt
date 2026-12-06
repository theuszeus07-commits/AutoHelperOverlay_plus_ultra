package com.autohelper.overlay

import android.content.Context
import java.io.File

object Prefs {
    private const val FILE = "autohelper_prefs"
    private const val KEY_THRESHOLD = "threshold"

    const val DEFAULT_THRESHOLD = 0.80f

    fun threshold(ctx: Context): Float =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getFloat(KEY_THRESHOLD, DEFAULT_THRESHOLD)

    fun setThreshold(ctx: Context, value: Float) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putFloat(KEY_THRESHOLD, value).apply()
    }

    /** Template escolhido pelo usuário na galeria (copiado para o armazenamento interno). */
    fun templateFile(ctx: Context): File = File(ctx.filesDir, "template.png")
}
