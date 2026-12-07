package me.zhanghai.android.files.filelist

import android.content.Context
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import java8.nio.file.Path
import me.zhanghai.android.files.databinding.RecentDirectoryItemBinding
import me.zhanghai.android.files.navigation.NavigationRootMapLiveData
import me.zhanghai.android.files.navigation.RecentDirectory
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.ui.CheckableItemBackground
import me.zhanghai.android.files.ui.SimpleAdapter
import me.zhanghai.android.files.util.layoutInflater
import me.zhanghai.android.files.util.valueCompat

class RecentDirectoryListAdapter(
    private val listener: Listener
) : SimpleAdapter<RecentDirectory, RecentDirectoryListAdapter.ViewHolder>() {
    override val hasStableIds: Boolean
        get() = true

    override fun getItemId(position: Int): Long = getItem(position).path.hashCode().toLong()

    var selectedPaths: Set<Path> = emptySet()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE_CHANGED)
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(
            RecentDirectoryItemBinding.inflate(parent.context.layoutInflater, parent, false)
        ).apply {
            binding.itemLayout.background =
                CheckableItemBackground.create(0f, 0f, binding.itemLayout.context)
        }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        throw UnsupportedOperationException()
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: List<Any>) {
        val directory = getItem(position)
        val path = directory.path
        val binding = holder.binding
        val isSelected = path in selectedPaths
        binding.itemLayout.isChecked = isSelected
        if (payloads.isNotEmpty()) {
            return
        }
        // Only directories that aren't pinned can be selected, since the only action is to pin.
        binding.itemLayout.setOnClickListener {
            if (selectedPaths.isEmpty()) {
                listener.openRecentDirectory(directory)
            } else if (!directory.isPinned) {
                listener.selectRecentDirectory(directory, path !in selectedPaths)
            }
        }
        binding.itemLayout.setOnLongClickListener {
            if (!directory.isPinned) {
                listener.selectRecentDirectory(directory, path !in selectedPaths)
            }
            !directory.isPinned
        }
        binding.nameText.text =
            NavigationRootMapLiveData.valueCompat[path]?.getName(binding.nameText.context)
                ?: path.name
        binding.pathText.text = getPathText(path, binding.pathText.context)
        binding.unpinButton.isVisible = directory.isPinned
        binding.unpinButton.setOnClickListener { listener.unpinRecentDirectory(directory) }
        binding.removeButton.isVisible = !directory.isPinned
        binding.removeButton.setOnClickListener { listener.removeRecentDirectory(path) }
    }

    private fun getPathText(path: Path, context: Context): String {
        if (!path.isLinuxPath && !path.isArchivePath) {
            val storages = Settings.STORAGES.valueCompat
                .filter { it.path?.fileSystem == path.fileSystem }
            val storage = storages.find { it.path?.let { path.startsWith(it) } == true }
                ?: storages.firstOrNull()
            if (storage != null) {
                return "${storage.getName(context)} \u203A $path"
            }
        }
        return path.toUserFriendlyString()
    }

    companion object {
        private val PAYLOAD_STATE_CHANGED = Any()
    }

    class ViewHolder(val binding: RecentDirectoryItemBinding) : RecyclerView.ViewHolder(
        binding.root
    )

    interface Listener {
        fun openRecentDirectory(directory: RecentDirectory)
        fun selectRecentDirectory(directory: RecentDirectory, selected: Boolean)
        fun unpinRecentDirectory(directory: RecentDirectory)
        fun removeRecentDirectory(path: Path)
    }
}
