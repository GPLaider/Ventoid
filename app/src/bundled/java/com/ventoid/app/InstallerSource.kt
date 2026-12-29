package com.ventoid.app

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.ventoid.app.install.InstallerAssets

internal object InstallerSource {
    fun load(context: Context): InstallerAssets = InstallerAssets.load(context.assets)
    fun attach(@Suppress("UNUSED_PARAMETER") activity: AppCompatActivity): PackagePanel? = null
}
