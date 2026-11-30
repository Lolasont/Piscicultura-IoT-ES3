package cl.inacap.piscicultura.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cl.inacap.piscicultura.data.local.PisciculturaDatabase
import cl.inacap.piscicultura.data.local.RoomTelemetryLocalDataSource
import cl.inacap.piscicultura.data.repository.EstacionRepository
import cl.inacap.piscicultura.data.repository.MqttTelemetryRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class HistorialViewModel(application: Application) : AndroidViewModel(application) {

    enum class FilterMode {
        ALL,
        LIVE,
        HISTORICAL
    }

    data class UiState(
        val filterMode: FilterMode = FilterMode.ALL,
        val readings: List<MqttTelemetryRecord> = emptyList(),
        val totalCount: Int = 0,
        val liveCount: Int = 0,
        val historicalCount: Int = 0
    )

    private val repository = EstacionRepository(
        localDataSource = RoomTelemetryLocalDataSource(
            PisciculturaDatabase.getInstance(application.applicationContext).telemetryDao()
        )
    )

    private val _filterMode = MutableStateFlow(FilterMode.ALL)
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.Default) {
            combine(
                repository.observeRecentReadings(limit = 300),
                repository.observeTotalCount(),
                repository.observeLiveCount(),
                repository.observeHistoricalCount(),
                _filterMode
            ) { allReadings, total, live, historical, filter ->
                val filtered = when (filter) {
                    FilterMode.ALL -> allReadings
                    FilterMode.LIVE -> allReadings.filter { !it.isHistorical }
                    FilterMode.HISTORICAL -> allReadings.filter { it.isHistorical }
                }
                UiState(
                    filterMode = filter,
                    readings = filtered,
                    totalCount = total,
                    liveCount = live,
                    historicalCount = historical
                )
            }
                .distinctUntilChanged()
                .conflate()
                .collect { combined ->
                    _uiState.value = combined
                    delay(300L)
                }
        }
    }

    fun setFilter(mode: FilterMode) {
        _filterMode.value = mode
    }
}
