/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import java8.nio.file.FileSystem
import me.zhanghai.android.files.navigation.RecentDirectories
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.removeFirst
import me.zhanghai.android.files.util.valueCompat

object Storages {
    fun addOrReplace(storage: Storage) {
        val storages = Settings.STORAGES.valueCompat.toMutableList().apply {
            val index = indexOfFirst { it.id == storage.id }
            if (index != -1) {
                this[index] = storage
            } else {
                this += storage
            }
        }
        Settings.STORAGES.putValue(storages)
    }

    fun addOrReplace(storage: Storage, isReadOnly: Boolean) {
        setReadOnly(storage, isReadOnly)
        addOrReplace(storage)
    }

    fun isReadOnly(storage: Storage): Boolean =
        storage.id in Settings.READ_ONLY_STORAGES.valueCompat

    fun isReadOnly(fileSystem: FileSystem): Boolean {
        val ids = Settings.READ_ONLY_STORAGES.valueCompat
        if (ids.isEmpty()) {
            return false
        }
        return Settings.STORAGES.valueCompat.any {
            it.id in ids && it.path?.fileSystem == fileSystem
        }
    }

    private fun setReadOnly(storage: Storage, isReadOnly: Boolean) {
        val ids = Settings.READ_ONLY_STORAGES.valueCompat
        val newIds = if (isReadOnly) ids - storage.id + storage.id else ids - storage.id
        if (newIds != ids) {
            Settings.READ_ONLY_STORAGES.putValue(newIds)
        }
    }

    fun replace(storage: Storage) {
        val storages = Settings.STORAGES.valueCompat.toMutableList()
            .apply { this[indexOfFirst { it.id == storage.id }] = storage }
        Settings.STORAGES.putValue(storages)
    }

    fun move(fromPosition: Int, toPosition: Int) {
        val bookmarkDirectories = Settings.STORAGES.valueCompat.toMutableList()
            .apply { add(toPosition, removeAt(fromPosition)) }
        Settings.STORAGES.putValue(bookmarkDirectories)
    }

    fun remove(storage: Storage) {
        val bookmarkDirectories = Settings.STORAGES.valueCompat.toMutableList()
            .apply { removeFirst { it.id == storage.id } }
        Settings.STORAGES.putValue(bookmarkDirectories)
        setReadOnly(storage, false)
        RecentDirectories.removeStorage(storage)
    }
}
