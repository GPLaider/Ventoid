package com.ventoid.app

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.ventoid.app.install.InstallerAssets
import com.ventoid.app.install.LocalVentoyPackage

internal object InstallerSource {
    fun load(context: Context): InstallerAssets = LocalVentoyPackage.load(context)
    fun attach(activity: AppCompatActivity): PackagePanel = LocalPackagePanel(activity)
}
