package com.airlook.lite.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.airlook.lite.databinding.ActivityGalleryBinding
import com.airlook.lite.databinding.ItemGalleryMediaBinding
import com.airlook.lite.media.LocalMediaItem
import com.airlook.lite.media.MediaSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GalleryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGalleryBinding
    private lateinit var adapter: MediaGridAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.galleryRoot) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = sys.top, bottom = sys.bottom)
            insets
        }

        binding.btnBack.setOnClickListener { finish() }

        adapter = MediaGridAdapter(
            onOpen = { item -> openExternalViewer(item) },
            onDelete = { item -> confirmDelete(item) }
        )
        binding.recyclerMedia.layoutManager = GridLayoutManager(this, 3)
        binding.recyclerMedia.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        reloadMedia()
    }

    private fun reloadMedia() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                MediaSaver.loadLocalMedia(this@GalleryActivity)
            }
            adapter.submitList(items)
            binding.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun openExternalViewer(item: LocalMediaItem) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(item.uri, if (item.isVideo) "video/mp4" else "image/jpeg")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun confirmDelete(item: LocalMediaItem) {
        AlertDialog.Builder(this)
            .setTitle("删除文件")
            .setMessage("确认删除 ${item.name}？")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        MediaSaver.deleteMediaItem(this@GalleryActivity, item)
                    }
                    reloadMedia()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private inner class MediaGridAdapter(
        private val onOpen: (LocalMediaItem) -> Unit,
        private val onDelete: (LocalMediaItem) -> Unit
    ) : RecyclerView.Adapter<MediaGridAdapter.VH>() {

        private var items: List<LocalMediaItem> = emptyList()

        fun submitList(newItems: List<LocalMediaItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemGalleryMediaBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(items[position])
        }

        inner class VH(private val b: ItemGalleryMediaBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: LocalMediaItem) {
                b.tvVideoBadge.visibility = if (item.isVideo) View.VISIBLE else View.GONE
                b.ivThumb.setImageBitmap(null)
                b.ivThumb.tag = item.uri.toString()

                lifecycleScope.launch {
                    val thumb = withContext(Dispatchers.IO) { loadThumbnail(item) }
                    if (b.ivThumb.tag == item.uri.toString() && thumb != null) {
                        b.ivThumb.setImageBitmap(thumb)
                    }
                }

                b.root.setOnClickListener { onOpen(item) }
                b.btnDeleteItem.setOnClickListener { onDelete(item) }
            }

            private fun loadThumbnail(item: LocalMediaItem): Bitmap? {
                return try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        contentResolver.loadThumbnail(item.uri, Size(256, 256), null)
                    } else if (item.isVideo) {
                        val retriever = MediaMetadataRetriever()
                        retriever.setDataSource(this@GalleryActivity, item.uri)
                        val frame = retriever.getFrameAtTime(0)
                        retriever.release()
                        frame
                    } else {
                        contentResolver.openInputStream(item.uri)?.use {
                            BitmapFactory.decodeStream(it)
                        }
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
}
