package app.mtproxyfinder

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import app.mtproxyfinder.databinding.ItemProxyBinding

class ProxyAdapter(
    private val onClick: (Proxy) -> Unit,
    private val onFavorite: (Proxy) -> Unit = {},
    private val onCopy: (Proxy) -> Unit = {},
) : ListAdapter<Proxy, ProxyAdapter.ProxyViewHolder>(DIFF) {

    private var favorites: Set<String> = emptySet()

    /** Marks starred proxies; rows are rebound only when the set changes. */
    fun setFavorites(keys: Set<String>) {
        if (keys == favorites) return
        favorites = keys
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProxyViewHolder {
        val binding = ItemProxyBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ProxyViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ProxyViewHolder, position: Int) {
        holder.bind(getItem(position), position + 1)
    }

    inner class ProxyViewHolder(
        private val binding: ItemProxyBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(proxy: Proxy, rank: Int) {
            val context = binding.root.context
            binding.rank.text = rank.toString()
            binding.server.text = proxy.server
            val stale = ProxyFreshness.isStale(proxy, System.currentTimeMillis())
            binding.meta.text = if (stale) {
                context.getString(
                    R.string.row_meta_stale,
                    proxy.port,
                    proxy.transport ?: "MTProto",
                )
            } else {
                context.getString(
                    R.string.row_meta,
                    proxy.port,
                    proxy.transport ?: "MTProto",
                    sourceLabel(proxy),
                )
            }
            binding.meta.setTextColor(
                ContextCompat.getColor(context, if (stale) R.color.warn else R.color.text_secondary),
            )

            val latency = proxy.latencyMs ?: 0
            val color = latencyColor(context, latency)
            binding.latency.text = context.getString(R.string.latency_format, latency)
            binding.latency.setTextColor(color)
            binding.latency.background = latencyPill(context, color)

            val favorite = proxy.key in favorites
            binding.favorite.setImageResource(
                if (favorite) R.drawable.ic_star else R.drawable.ic_star_outline,
            )
            binding.favorite.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    context,
                    if (favorite) R.color.accent else R.color.text_secondary,
                ),
            )
            binding.favorite.contentDescription = context.getString(
                if (favorite) R.string.favorite_remove else R.string.favorite_add,
                proxy.server,
            )
            binding.favorite.setOnClickListener { onFavorite(proxy) }

            // TalkBack reads one useful sentence instead of three separate texts.
            binding.root.contentDescription = context.getString(
                R.string.row_description,
                proxy.server,
                proxy.port,
                proxy.transport ?: "MTProto",
                latency,
            )
            binding.root.setOnClickListener { onClick(proxy) }
            binding.root.setOnLongClickListener {
                onCopy(proxy)
                true
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Proxy>() {
            override fun areItemsTheSame(oldItem: Proxy, newItem: Proxy): Boolean =
                oldItem.key == newItem.key

            override fun areContentsTheSame(oldItem: Proxy, newItem: Proxy): Boolean =
                oldItem == newItem
        }

        /** "feed" or "feed +N" when several feeds list the same endpoint. */
        internal fun sourceLabel(proxy: Proxy): String =
            if (proxy.sourceCount > 1) {
                "${proxy.source} +${proxy.sourceCount - 1}"
            } else {
                proxy.source
            }

        internal fun latencyColor(context: Context, latency: Int): Int = ContextCompat.getColor(
            context,
            when {
                latency <= 250 -> R.color.good
                latency <= 600 -> R.color.warn
                else -> R.color.bad
            },
        )

        internal fun latencyPill(context: Context, color: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.resources.displayMetrics.density * 12f
            setColor(ColorUtils.setAlphaComponent(color, 40))
        }
    }
}
