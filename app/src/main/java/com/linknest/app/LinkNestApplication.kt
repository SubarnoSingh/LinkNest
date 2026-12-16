package com.linknest.app

import android.app.Application
import androidx.room.Room
import com.linknest.app.data.local.LinkNestDatabase
import com.linknest.app.data.backup.LinkNestBackupService
import com.linknest.app.data.metadata.DefaultPageMetadataFetcher
import com.linknest.app.data.metadata.PageMetadataFetcher
import com.linknest.app.data.metadata.PreviewImageStore
import com.linknest.app.data.repository.LinkNestRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

class LinkNestApplication : Application() {
    val database: LinkNestDatabase by lazy {
        Room.databaseBuilder(this, LinkNestDatabase::class.java, "linknest.db")
            .addMigrations(LinkNestDatabase.MIGRATION_1_2, LinkNestDatabase.MIGRATION_2_3)
            .build()
    }

    val repository: LinkNestRepository by lazy { LinkNestRepository(database) }
    val metadataFetcher: PageMetadataFetcher by lazy { DefaultPageMetadataFetcher() }
    // Outside Android's cloud backup: images would eat the 25 MB quota the library database needs.
    val previewImages: PreviewImageStore by lazy {
        PreviewImageStore(File(noBackupFilesDir, "previews"), metadataFetcher::fetchImage)
    }
    val backupService: LinkNestBackupService by lazy { LinkNestBackupService(database) }

    override fun onCreate() {
        super.onCreate()
        CoroutineScope(Dispatchers.IO).launch {
            previewImages.prune(repository.content.first().bookmarks.mapNotNull { it.imageUrl })
        }
    }
}
