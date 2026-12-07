package me.zhanghai.android.files.navigation

import android.content.Context
import android.os.Parcel
import android.util.Base64
import androidx.core.content.edit
import androidx.lifecycle.LiveData
import java8.nio.file.Path
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.Storage
import me.zhanghai.android.files.util.readValue
import me.zhanghai.android.files.util.use
import me.zhanghai.android.files.util.valueCompat

// Must only be used on the main thread.
object RecentDirectories : LiveData<List<RecentDirectory>>() {
    // Keep in sync with backup_rules.xml and data_extraction_rules.xml.
    private const val SHARED_PREFERENCES_NAME = "recent_directories"
    private const val KEY_PINNED = "pinned"
    private const val KEY_RECENT = "recent"

    private const val MAX_UNPINNED_SIZE = 50

    private val sharedPreferences =
        application.getSharedPreferences(SHARED_PREFERENCES_NAME, Context.MODE_PRIVATE)

    private val directories = mutableMapOf<Path, RecentDirectory>()

    // The current directory of each window is only a recent directory for as long as the window
    // stays there.
    private val windowDirectories = mutableMapOf<Any, WindowDirectory>()

    private val isEnabled: Boolean
        get() = Settings.TRACK_RECENT_DIRECTORIES.valueCompat

    private val isPersisted: Boolean
        get() = Settings.PERSIST_RECENT_DIRECTORIES.valueCompat

    init {
        for (directory in loadDirectories(KEY_PINNED)) {
            directories[directory.path] = directory
        }
        if (isEnabled && isPersisted) {
            for (directory in loadDirectories(KEY_RECENT)) {
                directories.getOrPut(directory.path) { directory }
            }
        }
        update()
        Settings.TRACK_RECENT_DIRECTORIES.observeForever { onEnabledChanged(it) }
        Settings.PERSIST_RECENT_DIRECTORIES.observeForever { update() }
    }

    fun setWindowDirectory(window: Any, path: Path) {
        if (windowDirectories[window]?.path == path) {
            return
        }
        windowDirectories[window] = WindowDirectory(path, System.currentTimeMillis())
        update()
    }

    fun closeWindow(window: Any) {
        val windowDirectory = windowDirectories.remove(window) ?: return
        if (windowDirectory.isRemoved) {
            update()
        } else {
            add(windowDirectory.path)
        }
    }

    fun add(path: Path) {
        add(listOf(path))
    }

    fun add(paths: Collection<Path>) {
        if (!isEnabled) {
            return
        }
        val time = System.currentTimeMillis()
        for (path in paths) {
            directories[path] = RecentDirectory(path, directories[path]?.isPinned == true, time)
        }
        val unpinnedDirectories = directories.values.filter { !it.isPinned }
        if (unpinnedDirectories.size > MAX_UNPINNED_SIZE) {
            unpinnedDirectories.sortedBy { it.lastUsedTime }
                .take(unpinnedDirectories.size - MAX_UNPINNED_SIZE)
                .forEach { directories.remove(it.path) }
        }
        update()
    }

    fun setPinned(directory: RecentDirectory, isPinned: Boolean) {
        directories[directory.path] = directory.copy(isPinned = isPinned)
        update()
    }

    fun remove(path: Path) {
        removeIf { it == path }
    }

    fun removeStorage(storage: Storage) {
        val storagePath = storage.path ?: return
        if (storagePath.isLinuxPath) {
            return
        }
        val fileSystem = storagePath.fileSystem
        removeIf {
            var path = it
            while (path.isArchivePath) {
                path = path.archiveFile
            }
            path.fileSystem == fileSystem
        }
    }

    fun clear() {
        directories.values.removeAll { !it.isPinned }
        windowDirectories.values.forEach { it.isRemoved = true }
        update()
    }

    private fun removeIf(predicate: (Path) -> Boolean) {
        directories.keys.removeAll(predicate)
        windowDirectories.values.forEach {
            if (predicate(it.path)) {
                it.isRemoved = true
            }
        }
        update()
    }

    private fun onEnabledChanged(isEnabled: Boolean) {
        if (!isEnabled) {
            directories.values.removeAll { !it.isPinned }
        }
        update()
    }

    private fun update() {
        val allDirectories = directories.toMutableMap()
        for (windowDirectory in windowDirectories.values) {
            if (windowDirectory.isRemoved) {
                continue
            }
            val path = windowDirectory.path
            val directory = allDirectories[path]
            if (directory == null || directory.lastUsedTime < windowDirectory.time) {
                allDirectories[path] =
                    RecentDirectory(path, directory?.isPinned == true, windowDirectory.time)
            }
        }
        val sortedDirectories = allDirectories.values.sortedByDescending { it.lastUsedTime }
        val pinnedDirectories = sortedDirectories.filter { it.isPinned }
        val unpinnedDirectories = if (isEnabled) {
            sortedDirectories.filter { !it.isPinned }.take(MAX_UNPINNED_SIZE)
        } else {
            emptyList()
        }
        val newValue = if (isEnabled) pinnedDirectories + unpinnedDirectories else emptyList()
        if (newValue != value) {
            value = newValue
        }
        saveDirectories(KEY_PINNED, pinnedDirectories)
        saveDirectories(KEY_RECENT, if (isPersisted) unpinnedDirectories else emptyList())
    }

    private fun loadDirectories(key: String): List<RecentDirectory> =
        try {
            val bytes = Base64.decode(sharedPreferences.getString(key, null), Base64.DEFAULT)
            Parcel.obtain().use { parcel ->
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                parcel.readValue<List<RecentDirectory>>()!!
            }
        } catch (e: Exception) {
            if (sharedPreferences.contains(key)) {
                e.printStackTrace()
            }
            emptyList()
        }

    private fun saveDirectories(key: String, directories: List<RecentDirectory>) {
        val value = if (directories.isNotEmpty()) {
            val bytes = Parcel.obtain().use { parcel ->
                parcel.writeValue(directories)
                parcel.marshall()
            }
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } else {
            null
        }
        if (value != sharedPreferences.getString(key, null)) {
            sharedPreferences.edit { putString(key, value) }
        }
    }

    private class WindowDirectory(val path: Path, val time: Long, var isRemoved: Boolean = false)
}
