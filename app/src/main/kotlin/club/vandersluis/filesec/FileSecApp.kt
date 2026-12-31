package club.vandersluis.filesec

import android.app.Application
import club.vandersluis.filesec.backup.BackupManager
import club.vandersluis.filesec.camera.EncryptedRecording
import club.vandersluis.filesec.media.vaultImageLoader
import club.vandersluis.filesec.security.AutoLock
import club.vandersluis.filesec.security.VaultManager
import club.vandersluis.filesec.share.ShareRegistry
import club.vandersluis.filesec.transfer.TransferManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class FileSecApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val vaults by lazy { VaultManager(this) }
    val transfers by lazy { TransferManager(this, scope) }
    val backups by lazy { BackupManager(this, vaults, transfers) }
    val shares by lazy { ShareRegistry(this) }
    val images by lazy { vaultImageLoader(this, vaults) }
    lateinit var autoLock: AutoLock
        private set

    override fun onCreate() {
        super.onCreate()
        EncryptedRecording.removeLeftovers(this)
        autoLock = AutoLock(this, scope, vaults) { images.memoryCache?.clear() }
    }
}
