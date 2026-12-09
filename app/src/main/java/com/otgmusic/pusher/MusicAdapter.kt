package com.otgmusic.pusher

import android.net.Uri
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.otgmusic.pusher.databinding.ItemMusicBinding
import java.util.Locale

enum class ItemState { PENDING, COPYING, DONE, ERROR }

class MusicItem(
    val uri: Uri,
    val name: String,
    val size: Long,
    /** Đường dẫn thư mục con (tương đối) để giữ cấu trúc thư mục khi thêm cả thư mục. */
    val relDir: String = ""
) {
    var checked: Boolean = true
    var state: ItemState = ItemState.PENDING
    var progress: Int = 0
    var error: String? = null
}

class MusicAdapter(
    private val items: List<MusicItem>,
    private val onSelectionChanged: () -> Unit,
    private val onRemove: (Int) -> Unit
) : RecyclerView.Adapter<MusicAdapter.VH>() {

    var locked: Boolean = false
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    class VH(val b: ItemMusicBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemMusicBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.b
        val ctx = holder.itemView.context

        b.tvName.text = item.name
        val ext = item.name.substringAfterLast('.', "").uppercase(Locale.ROOT)
        val size = if (item.size >= 0) Formatter.formatFileSize(ctx, item.size) else "?"
        b.tvMeta.text = listOfNotNull(
            ext.ifEmpty { null },
            size,
            item.relDir.ifEmpty { null }
        ).joinToString(" · ")

        b.cbItem.setOnCheckedChangeListener(null)
        b.cbItem.isChecked = item.checked
        b.cbItem.isEnabled = !locked
        b.cbItem.setOnCheckedChangeListener { _, checked ->
            item.checked = checked
            onSelectionChanged()
        }

        b.btnRemove.isEnabled = !locked
        b.btnRemove.alpha = if (locked) 0.3f else 1f
        b.btnRemove.setOnClickListener {
            val p = holder.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onRemove(p)
        }

        when (item.state) {
            ItemState.PENDING -> {
                b.tvStatus.visibility = View.GONE
                b.pbItem.visibility = View.GONE
            }
            ItemState.COPYING -> {
                b.tvStatus.visibility = View.VISIBLE
                b.tvStatus.setTextColor(ContextCompat.getColor(ctx, R.color.brand_primary))
                b.tvStatus.text = "Đang chép… ${item.progress}%"
                b.pbItem.visibility = View.VISIBLE
                b.pbItem.progress = item.progress
            }
            ItemState.DONE -> {
                b.tvStatus.visibility = View.VISIBLE
                b.tvStatus.setTextColor(ContextCompat.getColor(ctx, R.color.ok_green))
                b.tvStatus.text = "✓ Đã chép"
                b.pbItem.visibility = View.GONE
            }
            ItemState.ERROR -> {
                b.tvStatus.visibility = View.VISIBLE
                b.tvStatus.setTextColor(ContextCompat.getColor(ctx, R.color.err_red))
                b.tvStatus.text = "✗ Lỗi: ${item.error ?: "không rõ"}"
                b.pbItem.visibility = View.GONE
            }
        }
    }
}
