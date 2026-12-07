package me.zhanghai.android.files.navigation

import android.os.Parcelable
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.util.ParcelableParceler

@Parcelize
data class RecentDirectory(
    val path: @WriteWith<ParcelableParceler> Path,
    val isPinned: Boolean,
    val lastUsedTime: Long
) : Parcelable
