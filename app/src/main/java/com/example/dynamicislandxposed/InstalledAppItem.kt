package com.example.dynamicislandxposed

import android.graphics.drawable.Drawable

data class InstalledAppItem(
    val appName: String,
    val packageName: String,
    val icon: Drawable?,
    var isChecked: Boolean,
    var isBlocked: Boolean = false
)