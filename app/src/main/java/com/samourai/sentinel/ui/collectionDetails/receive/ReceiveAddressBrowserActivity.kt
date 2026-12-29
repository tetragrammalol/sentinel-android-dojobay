package com.samourai.sentinel.ui.collectionDetails.receive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.samourai.sentinel.R
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.databinding.ActivityReceiveAddressBrowserBinding
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessReason
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import com.samourai.sentinel.ui.views.confirm
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent.inject

/**
 * #649: the receive address browser. Display only: it lists a
 * collection's receive addresses per eligible pub with path, index,
 * used or fresh verdict and address label. Tapping a row offers Copy
 * and Share, which stay available whatever the sync state.
 */
class ReceiveAddressBrowserActivity : SentinelActivity() {

    companion object {
        const val EXTRA_COLLECTION = "collection"
        const val EXTRA_PUB = "pub"
    }

    private lateinit var binding: ActivityReceiveAddressBrowserBinding
    private val viewModel: ReceiveAddressBrowserViewModel by viewModels()
    private val inbound: InboundCollectionRefreshCoordinator by inject(
        InboundCollectionRefreshCoordinator::class.java,
    )
    private val adapter = BrowserAdapter()


    override fun onCreateAdmitted(savedInstanceState: Bundle?) {
        binding = ActivityReceiveAddressBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.browserToolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.browserToolbar.setBackgroundColor(ContextCompat.getColor(this, R.color.mpm_black))
        window.statusBarColor = ContextCompat.getColor(this, R.color.mpm_black)
        window.navigationBarColor = ContextCompat.getColor(this, R.color.grey_homeActivity)
        supportActionBar?.title = getString(R.string.receive_browser_title)

        val collectionId = intent?.getStringExtra(EXTRA_COLLECTION)
        if (collectionId == null) {
            finish()
            return
        }
        binding.browserList.layoutManager = LinearLayoutManager(this)
        binding.browserList.adapter = adapter

        viewModel.screen.observe(this) { render(it) }
        // The view model survives recreation (font scale, locale), so a
        // recreated screen keeps its selected key and loaded pages.
        if (!viewModel.isStarted) {
            viewModel.start(collectionId, intent?.getStringExtra(EXTRA_PUB))
        }

        // Re-read local evidence when a sync round changes state. This
        // only reads; it never starts a sync.
        // A change during a load is remembered by the view model and
        // re-checked when that load finishes.
        SyncStateBus.syncState.observe(this) {
            if (viewModel.isStarted) viewModel.refresh()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                inbound.states.collect {
                    if (viewModel.isStarted) viewModel.refresh()
                }
            }
        }
    }

    override fun onAdmittedResume() {
        if (viewModel.isStarted) viewModel.refresh()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun render(screen: BrowserScreen) {
        if (screen.collectionLabel.isNotBlank()) {
            supportActionBar?.subtitle = screen.collectionLabel
        }
        val names = screen.pubs.map { it.label.ifBlank { it.type?.name.orEmpty() } }
        binding.browserPubLayout.visibility = if (screen.pubs.size > 1) View.VISIBLE else View.GONE
        binding.browserPubSelector.setAdapter(
            ArrayAdapter(this, R.layout.dropdown_menu_popup_item, names),
        )
        screen.pubs.getOrNull(screen.selectedPub)?.let {
            binding.browserPubSelector.setText(names[screen.selectedPub], false)
        }
        binding.browserPubSelector.setOnItemClickListener { _, _, position, _ ->
            viewModel.selectPub(position)
        }

        val standalone = screen.pubs.getOrNull(screen.selectedPub)?.type == AddressTypes.ADDRESS
        binding.browserCounter.visibility = if (screen.pubs.isEmpty() || standalone) View.GONE else View.VISIBLE
        binding.browserCounter.text = getString(R.string.receive_browser_counter, screen.storedCounter)

        val advisory = advisoryText(screen)
        binding.browserAdvisory.visibility = if (advisory == null) View.GONE else View.VISIBLE
        binding.browserAdvisory.text = advisory.orEmpty()

        binding.browserEmpty.visibility = if (screen.pubs.isEmpty()) View.VISIBLE else View.GONE
        binding.browserProgress.visibility = if (screen.loading && screen.rows.isEmpty()) View.VISIBLE else View.GONE
        adapter.submit(screen.rows, screen.canLoadMore, screen.canLoadEarlier)
    }

    private fun advisoryText(screen: BrowserScreen): String? {
        if (screen.pubs.isEmpty()) return null
        if (screen.readFailed) return getString(R.string.receive_browser_read_failed)
        if (screen.freshness == FreshnessState.CONFIRMED) return null
        val name = screen.collectionLabel.ifBlank { getString(R.string.receive_browser_title) }
        val reason = getString(
            when (screen.freshness) {
                FreshnessState.SYNCING -> R.string.receive_browser_reason_syncing
                FreshnessState.FAILED -> R.string.receive_browser_reason_failed
                FreshnessState.INCOMPLETE -> R.string.receive_browser_reason_incomplete
                FreshnessState.CHANGED -> R.string.receive_browser_reason_changed
                else -> R.string.receive_browser_reason_not_synced
            },
            name,
        )
        return getString(R.string.receive_browser_advisory, reason)
    }

    private fun sensitiveClip(text: String): ClipData {
        val clip = ClipData.newPlainText("Receive address", text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        return clip
    }

    private fun copyAddress(address: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(sensitiveClip(address))
        Toast.makeText(this, R.string.receive_browser_copied, Toast.LENGTH_SHORT).show()
    }

    private fun shareAddress(address: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, address)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.receive_browser_share)))
    }

    /** Copy and Share are offered for every displayed address, whatever its verdict. */
    private fun rowOptions(row: BrowserRow) {
        if (!browserRowActionable(row)) return
        val address = row.address ?: return
        confirm(
            label = getString(R.string.receive_browser_options),
            positiveText = getString(R.string.receive_browser_copy),
            negativeText = getString(R.string.receive_browser_share),
            onConfirm = { copy -> if (copy) copyAddress(address) else shareAddress(address) },
        )
    }

    private inner class BrowserAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<BrowserRow> = emptyList()
        private var more = false
        private var earlier = false

        fun submit(rows: List<BrowserRow>, more: Boolean, earlier: Boolean) {
            this.rows = rows
            this.more = more
            this.earlier = earlier
            notifyDataSetChanged()
        }

        private val offset: Int get() = if (earlier) 1 else 0

        override fun getItemCount(): Int = rows.size + offset + if (more) 1 else 0

        override fun getItemViewType(position: Int): Int = when {
            earlier && position == 0 -> 2
            position - offset < rows.size -> 0
            else -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                0 -> RowHolder(inflater.inflate(R.layout.item_receive_address_browser, parent, false))
                2 -> MoreHolder(inflater.inflate(R.layout.item_receive_address_browser_more, parent, false)).also {
                    (it.itemView as TextView).setText(R.string.receive_browser_load_earlier)
                }
                else -> MoreHolder(inflater.inflate(R.layout.item_receive_address_browser_more, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is MoreHolder) {
                val loadEarlier = earlier && position == 0
                holder.itemView.setOnClickListener {
                    if (loadEarlier) viewModel.loadEarlier() else viewModel.loadMore()
                }
                return
            }
            val row = rows[position - offset]
            (holder as RowHolder).bind(row)
        }
    }

    private inner class MoreHolder(view: View) : RecyclerView.ViewHolder(view)

    private inner class RowHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val index: TextView = view.findViewById(R.id.browserRowIndex)
        private val path: TextView = view.findViewById(R.id.browserRowPath)
        private val verdict: TextView = view.findViewById(R.id.browserRowVerdict)
        private val address: TextView = view.findViewById(R.id.browserRowAddress)
        private val detail: TextView = view.findViewById(R.id.browserRowDetail)

        fun bind(row: BrowserRow) {
            index.text = if (row.path == null) "" else "#" + row.index
            path.text = row.path.orEmpty()
            verdict.text = getString(
                when (row.verdict) {
                    BrowserVerdict.USED -> R.string.receive_browser_used
                    BrowserVerdict.FRESH -> R.string.receive_browser_fresh
                    BrowserVerdict.NOT_CONFIRMED -> R.string.receive_browser_not_confirmed
                    BrowserVerdict.UNAVAILABLE -> R.string.receive_browser_unavailable
                },
            )
            verdict.setTextColor(
                ContextCompat.getColor(
                    itemView.context,
                    if (row.verdict == BrowserVerdict.FRESH) R.color.accent else R.color.grey_accent,
                ),
            )
            address.text = row.address?.let { ZebraStripedAddress.stripe(itemView.context, it) }
                ?: getString(R.string.receive_browser_unavailable)

            val parts = ArrayList<String>()
            row.label?.takeIf { it.isNotBlank() }?.let { parts += getString(R.string.receive_browser_label, it) }
            if (row.heldByOtherScreen) parts += getString(R.string.receive_browser_used_reserved)
            when (row.usedReason) {
                FreshnessReason.HISTORY -> parts += getString(R.string.receive_browser_used_history)
                FreshnessReason.LABEL -> parts += getString(R.string.receive_browser_used_label)
                FreshnessReason.RECENTLY_PAID -> parts += getString(R.string.receive_browser_used_recent)
                null -> Unit
            }
            if (row.belowCounter && row.path != null) parts += getString(R.string.receive_browser_below_counter)
            detail.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
            detail.text = parts.joinToString(" · ")

            val actionable = browserRowActionable(row)
            itemView.isEnabled = actionable
            itemView.setOnClickListener { if (actionable) rowOptions(row) }
            itemView.setOnLongClickListener {
                if (actionable) copyAddress(row.address!!)
                actionable
            }
        }
    }
}
