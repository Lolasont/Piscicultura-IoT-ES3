package cl.inacap.piscicultura

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import cl.inacap.piscicultura.data.local.PisciculturaDatabase
import cl.inacap.piscicultura.data.local.TelemetryEntity
import cl.inacap.piscicultura.domain.Protocol
import cl.inacap.piscicultura.ui.HistorialActivity
import cl.inacap.piscicultura.ui.TelemetryHistoryAdapter
import com.example.R
import com.google.android.material.chip.Chip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistorialRealtimeRobolectricTest {

    private lateinit var context: Context
    private lateinit var db: PisciculturaDatabase
    private var controller: ActivityController<HistorialActivity>? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = PisciculturaDatabase.getInstance(context)
        runBlocking(Dispatchers.IO) {
            db.clearAllTables()
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        runBlocking(Dispatchers.IO) {
            db.clearAllTables()
        }
    }

    @Test
    fun `historial updates list and counts in real time when Room receives new readings and preserves scroll when inspecting older rows`() {
        val dao = db.telemetryDao()
        runBlocking(Dispatchers.IO) {
            val initial = (1..25).map { idx ->
                buildEntity(
                    readingId = "read-$idx",
                    seq = idx.toLong(),
                    tsMs = 1_764_096_000_000L + (idx * 1000L),
                    isHistorical = idx <= 10
                )
            }
            dao.insertIgnoreAll(initial)
        }

        val activityController = Robolectric.buildActivity(HistorialActivity::class.java).setup()
        controller = activityController
        val activity = activityController.get()
        val root = activity.findViewById<View>(android.R.id.content)
        val rv = activity.findViewById<RecyclerView>(R.id.rvTelemetryHistory)
        val tvCounts = activity.findViewById<TextView>(R.id.tvHistorialSyncCounts)
        val adapter = rv.adapter as TelemetryHistoryAdapter
        val layoutManager = rv.layoutManager as LinearLayoutManager

        pumpUiUntil(root) { adapter.itemCount == 25 }
        assertEquals("Total guardadas: 25 • En vivo: 15 • Históricas: 10", tvCounts.text.toString())
        assertEquals(0, layoutManager.findFirstVisibleItemPosition())
        assertEquals("read-25", adapter.currentList.first().readingId)

        // 1. Mientras HistorialActivity sigue abierta y el usuario está arriba, insertar nueva lectura en Room:
        //    debe actualizar contadores y mostrar la nueva lectura arriba automáticamente sin salir de la pantalla.
        runBlocking(Dispatchers.IO) {
            dao.insertIgnore(
                buildEntity("read-26", seq = 26L, tsMs = 1_764_096_026_000L, isHistorical = false)
            )
        }
        pumpUiUntil(root) { adapter.itemCount == 26 && adapter.currentList.firstOrNull()?.readingId == "read-26" }
        assertEquals("Total guardadas: 26 • En vivo: 16 • Históricas: 10", tvCounts.text.toString())
        assertEquals(0, layoutManager.findFirstVisibleItemPosition())
        val topHolder = rv.findViewHolderForAdapterPosition(0)
        val topSeqText = topHolder?.itemView?.findViewById<TextView>(R.id.tvHistorySeqAndId)?.text?.toString()
        assertTrue(topSeqText?.contains("read-26") == true)

        // 2. Desplazarse hacia registros antiguos e insertar otra lectura nueva:
        //    los contadores y la lista deben actualizarse sin saltar bruscamente a la posición 0.
        layoutManager.scrollToPositionWithOffset(12, -40)
        layoutRoot(root)
        val scrolledPosBeforeInsert = layoutManager.findFirstVisibleItemPosition()
        assertTrue(scrolledPosBeforeInsert >= 8)
        assertTrue(rv.canScrollVertically(-1))

        runBlocking(Dispatchers.IO) {
            dao.insertIgnore(
                buildEntity("read-27", seq = 27L, tsMs = 1_764_096_027_000L, isHistorical = false)
            )
        }
        pumpUiUntil(root) { adapter.itemCount == 27 && adapter.currentList.firstOrNull()?.readingId == "read-27" }
        assertEquals("Total guardadas: 27 • En vivo: 17 • Históricas: 10", tvCounts.text.toString())
        assertTrue(layoutManager.findFirstVisibleItemPosition() >= 8)

        // 3. Cambiar a filtro Históricas y recibir una lectura histórica nueva en tiempo real:
        activity.findViewById<Chip>(R.id.chipFilterHistorical).performClick()
        pumpUiUntil(root) { adapter.itemCount == 10 && adapter.currentList.all { it.isHistorical } }
        assertEquals(0, layoutManager.findFirstVisibleItemPosition())

        runBlocking(Dispatchers.IO) {
            dao.insertIgnore(
                buildEntity("read-hist-28", seq = 28L, tsMs = 1_764_096_028_000L, isHistorical = true)
            )
        }
        pumpUiUntil(root) {
            adapter.itemCount == 11 && adapter.currentList.firstOrNull()?.readingId == "read-hist-28"
        }
        assertEquals("Total guardadas: 28 • En vivo: 17 • Históricas: 11", tvCounts.text.toString())
        assertEquals(0, layoutManager.findFirstVisibleItemPosition())
    }

    private fun pumpUiUntil(root: View, timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            layoutRoot(root)
            if (condition()) {
                layoutRoot(root)
                return
            }
            Thread.sleep(25L)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        layoutRoot(root)
        assertTrue("Timeout esperando actualización en tiempo real de HistorialActivity", condition())
    }

    private fun layoutRoot(root: View) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        root.measure(wSpec, hSpec)
        root.layout(0, 0, 1080, 1920)
    }

    private fun buildEntity(
        readingId: String,
        seq: Long,
        tsMs: Long,
        isHistorical: Boolean
    ): TelemetryEntity {
        return TelemetryEntity(
            readingId = readingId,
            seq = seq,
            turbidez = 24.5f,
            aireadorEncendido = false,
            modoAireador = Protocol.VAL_OFF,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            proxAlimentacionSeg = 15,
            temperatura = 21.8f,
            temperaturaDisponible = true,
            sensorTemperatura = "DHT11",
            sensorEstado = "ok",
            temperaturaMin = 18.0f,
            temperaturaMax = 26.0f,
            estadoGeneral = "normal",
            timestampMs = tsMs,
            uptimeMs = seq * 5000L,
            isHistorical = isHistorical,
            receivedAtMillis = tsMs
        )
    }
}
