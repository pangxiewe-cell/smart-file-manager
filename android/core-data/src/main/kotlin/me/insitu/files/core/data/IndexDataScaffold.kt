package me.insitu.files.core.data

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import me.insitu.files.core.domain.repo.IndexRepository

/**
 * M0 scaffold metadata for the local index store.
 * Room schema/DAO generation is wired in M1 once entities and DAOs are added.
 */
object IndexDataScaffold {
    const val DATABASE_NAME: String = "insitu_index.db"
    const val FTS_TABLE_NAME: String = "files_fts"
    const val SCHEMA_VERSION: Int = 1

    /** Bundled SQLite driver so libsqliteJni.so is packaged and 16KB-aligned. */
    fun bundledDriverFactory(): () -> SQLiteDriver = { BundledSQLiteDriver() }

    /** Typed token for future Hilt binding of IndexRepository. */
    val repositoryContractName: String = IndexRepository::class.qualifiedName.orEmpty()
}

/** Explicit note: BYOK API keys are stored only encrypted via Tink + Android Keystore in M1. */
object KeyVaultScaffold {
    const val KEYSTORE_KEY_ALIAS: String = "insitu_master_key"
    const val DATASTORE_PREFERENCE_NAME: String = "insitu_settings"
}
