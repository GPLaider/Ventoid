package com.ventoid.app

internal enum class HelpTopic {
    QUICK_START,
    SECURE_BOOT_MOK,
    BOOT_COMPATIBILITY,
}

internal object OfflineGuides {
    fun titleRes(topic: HelpTopic): Int = when (topic) {
        HelpTopic.QUICK_START -> R.string.help_tab_quickstart
        HelpTopic.SECURE_BOOT_MOK -> R.string.help_tab_secure_boot
        HelpTopic.BOOT_COMPATIBILITY -> R.string.help_tab_boot_compat
    }

    fun bodyRes(topic: HelpTopic): Int = when (topic) {
        HelpTopic.QUICK_START -> R.string.help_body
        HelpTopic.SECURE_BOOT_MOK -> R.string.guide_secure_boot_mok_body
        HelpTopic.BOOT_COMPATIBILITY -> R.string.guide_boot_compatibility_body
    }

    /** Formats a plain-text summary that can be shared or saved before rebooting the PC. */
    fun buildShareableSummary(appVersionLine: String, topicTitle: String, body: String): String {
        return buildString {
            appendLine(appVersionLine.trim())
            appendLine(topicTitle.trim())
            appendLine()
            appendLine(body.trim())
        }.trimEnd()
    }
}
