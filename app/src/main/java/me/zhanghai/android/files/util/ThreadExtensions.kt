package me.zhanghai.android.files.util

// For cleanup that has to happen even when cancelled, since blocking operations fail right away on
// an interrupted thread.
inline fun <R> withInterruptCleared(block: () -> R): R {
    val interrupted = Thread.interrupted()
    try {
        return block()
    } finally {
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
    }
}
