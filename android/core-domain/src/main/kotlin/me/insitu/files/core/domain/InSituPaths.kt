package me.insitu.files.core.domain

/** 全应用共享存储路径与 Pending Action 约束唯一来源。 */
object InSituPaths {
    const val APP_BRAND: String = "原位 · InSitu"
    const val PACKAGE_NAME: String = "me.insitu.files"
    const val INBOX_RELATIVE_DIR: String = "Documents/InSitu/收件箱"
    const val LEGACY_INBOX_RELATIVE_DIR: String = "Documents/SFM/收件箱"
    const val RECYCLE_DIR_NAME: String = ".insitu_recycle"
    const val TMP_DIR_PREFIX: String = ".insitu_tmp_"
    const val MAX_BATCH_ITEMS: Int = 500
    const val PENDING_TTL_MS: Long = 30L * 60L * 1000L
    const val CLEAN_BATCH_TTL_MS: Long = 24L * 60L * 60L * 1000L
    const val RECYCLE_DEFAULT_RETAIN_DAYS: Int = 7

    fun inboxPath(externalStorageRoot: String = "/storage/emulated/0"): String =
        externalStorageRoot.trimEnd('/') + "/" + INBOX_RELATIVE_DIR

    fun recycleDirName(): String = RECYCLE_DIR_NAME

    fun tmpDirName(actionId: String): String {
        require(actionId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "Invalid actionId for temporary directory" }
        return TMP_DIR_PREFIX + actionId
    }
}
