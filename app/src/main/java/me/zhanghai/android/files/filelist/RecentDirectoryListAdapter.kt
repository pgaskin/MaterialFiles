package me.zhanghai.android.files.filelist

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.RecentDirectoryItemBinding
import me.zhanghai.android.files.navigation.NavigationRootMapLiveData
import me.zhanghai.android.files.navigation.RecentDirectory
import me.zhanghai.android.files.ui.SimpleAdapter
import me.zhanghai.android.files.util.layoutInflater
import me.zhanghai.android.files.util.valueCompat

class RecentDirectoryListAdapter(
    private val listener: Listener
) : SimpleAdapter<RecentDirectory, RecentDirectoryListAdapter.ViewHolder>() {
    override val hasStableIds: Boolean
        get() = true

    override fun getItemId(position: Int): Long = getItem(position).path.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(
            RecentDirectoryItemBinding.inflate(parent.context.layoutInflater, parent, false)
        )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val directory = getItem(position)
        val path = directory.path
        val binding = holder.binding
        val context = binding.root.context
        binding.root.setOnClickListener { listener.openRecentDirectory(directory) }
        binding.nameText.text =
            NavigationRootMapLiveData.valueCompat[path]?.getName(context) ?: path.name
        binding.pathText.text = path.toUserFriendlyString()
        binding.pinButton.setImageResource(
            if (directory.isPinned) {
                R.drawable.pinned_icon_control_normal_24dp
            } else {
                R.drawable.pin_icon_control_normal_24dp
            }
        )
        binding.pinButton.contentDescription = context.getString(
            if (directory.isPinned) {
                R.string.file_list_recent_unpin
            } else {
                R.string.file_list_recent_pin
            }
        )
        binding.pinButton.setOnClickListener {
            listener.setRecentDirectoryPinned(directory, !directory.isPinned)
        }
        binding.removeButton.setOnClickListener { listener.removeRecentDirectory(path) }
    }

    class ViewHolder(val binding: RecentDirectoryItemBinding) : RecyclerView.ViewHolder(
        binding.root
    )

    interface Listener {
        fun openRecentDirectory(directory: RecentDirectory)
        fun setRecentDirectoryPinned(directory: RecentDirectory, isPinned: Boolean)
        fun removeRecentDirectory(path: Path)
    }
}
