package me.zhanghai.android.files.provider.common

import java8.nio.file.FileSystem
import java8.nio.file.Path

object ReadOnlyFileSystems {
    @Volatile
    var isReadOnly: (FileSystem) -> Boolean = { false }
}

@Throws(ReadOnlyFileSystemException::class)
fun Path.checkWritable() {
    if (fileSystem.isReadOnly) {
        throw ReadOnlyFileSystemException(toString())
    }
}
