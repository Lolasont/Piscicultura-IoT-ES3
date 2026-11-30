package cl.inacap.piscicultura.ui

import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ActivityHistorialBinding
import kotlinx.coroutines.launch

class HistorialActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistorialBinding
    private val viewModel: HistorialViewModel by viewModels()
    private val adapter = TelemetryHistoryAdapter()
    private lateinit var layoutManager: LinearLayoutManager

    private var lastSubmittedFilter: HistorialViewModel.FilterMode? = null
    private var isUserDraggingOrSettling = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityHistorialBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        layoutManager = LinearLayoutManager(this)
        binding.rvTelemetryHistory.layoutManager = layoutManager
        binding.rvTelemetryHistory.adapter = adapter
        binding.rvTelemetryHistory.itemAnimator = null
        binding.rvTelemetryHistory.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                isUserDraggingOrSettling = newState != RecyclerView.SCROLL_STATE_IDLE
            }
        })

        setupListeners()
        observeState()
    }

    private fun applySystemBarInsets() {
        val basePaddingLeft = binding.root.paddingLeft
        val basePaddingTop = binding.root.paddingTop
        val basePaddingRight = binding.root.paddingRight
        val basePaddingBottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                basePaddingLeft + insets.left,
                basePaddingTop + insets.top,
                basePaddingRight + insets.right,
                basePaddingBottom + insets.bottom
            )
            windowInsets
        }
    }

    private fun setupListeners() {
        binding.btnHistorialVolver.setOnClickListener {
            finish()
        }

        binding.chipFilterAll.setOnClickListener {
            viewModel.setFilter(HistorialViewModel.FilterMode.ALL)
        }
        binding.chipFilterLive.setOnClickListener {
            viewModel.setFilter(HistorialViewModel.FilterMode.LIVE)
        }
        binding.chipFilterHistorical.setOnClickListener {
            viewModel.setFilter(HistorialViewModel.FilterMode.HISTORICAL)
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    val filterChanged = lastSubmittedFilter != null && lastSubmittedFilter != state.filterMode
                    lastSubmittedFilter = state.filterMode

                    val previousList = adapter.currentList
                    val wasEmpty = previousList.isEmpty()
                    val previousTopId = previousList.firstOrNull()?.readingId
                    val newTopId = state.readings.firstOrNull()?.readingId
                    val topItemChanged = previousTopId != newTopId
                    val wasAtTop = isRecyclerViewAtTop()

                    val shouldScrollToTop = state.readings.isNotEmpty() &&
                        (filterChanged || wasEmpty || (topItemChanged && wasAtTop && !isUserDraggingOrSettling))

                    binding.tvHistorialEmpty.visibility =
                        if (state.readings.isEmpty()) View.VISIBLE else View.GONE
                    binding.rvTelemetryHistory.visibility =
                        if (state.readings.isEmpty()) View.GONE else View.VISIBLE

                    adapter.submitList(state.readings) {
                        if (!isDestroyed && !isFinishing && shouldScrollToTop && !isUserDraggingOrSettling) {
                            layoutManager.scrollToPositionWithOffset(0, 0)
                        }
                    }

                    binding.tvHistorialSyncCounts.text = getString(
                        R.string.estacion_local_counts,
                        state.totalCount,
                        state.liveCount,
                        state.historicalCount
                    )

                    if (state.totalCount == 0) {
                        binding.tvHistorialSyncHeadline.text = getString(R.string.estacion_sync_status_empty)
                        binding.imgHistorialSyncStatus.setImageResource(R.drawable.ic_info)
                        binding.imgHistorialSyncStatus.imageTintList =
                            ContextCompat.getColorStateList(this@HistorialActivity, R.color.md_theme_onSurfaceVariant)
                    } else {
                        binding.tvHistorialSyncHeadline.text = getString(R.string.estacion_sync_status_saved)
                        binding.imgHistorialSyncStatus.setImageResource(R.drawable.ic_check_circle)
                        binding.imgHistorialSyncStatus.imageTintList =
                            ContextCompat.getColorStateList(this@HistorialActivity, R.color.status_ok)
                    }
                }
            }
        }
    }

    private fun isRecyclerViewAtTop(): Boolean {
        if (adapter.itemCount == 0) return true
        if (!binding.rvTelemetryHistory.canScrollVertically(-1)) return true
        val firstVisible = layoutManager.findFirstVisibleItemPosition()
        if (firstVisible == RecyclerView.NO_POSITION) return true
        if (firstVisible > 0) return false
        val firstView = layoutManager.findViewByPosition(0) ?: return true
        return firstView.top >= binding.rvTelemetryHistory.paddingTop - 2
    }
}
