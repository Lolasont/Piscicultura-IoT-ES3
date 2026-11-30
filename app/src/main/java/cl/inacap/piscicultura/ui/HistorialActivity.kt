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
import com.example.R
import com.example.databinding.ActivityHistorialBinding
import kotlinx.coroutines.launch

class HistorialActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistorialBinding
    private val viewModel: HistorialViewModel by viewModels()
    private val adapter = TelemetryHistoryAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityHistorialBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        binding.rvTelemetryHistory.layoutManager = LinearLayoutManager(this)
        binding.rvTelemetryHistory.adapter = adapter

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
                    adapter.submitList(state.readings)
                    binding.tvHistorialEmpty.visibility =
                        if (state.readings.isEmpty()) View.VISIBLE else View.GONE
                    binding.rvTelemetryHistory.visibility =
                        if (state.readings.isEmpty()) View.GONE else View.VISIBLE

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
}
