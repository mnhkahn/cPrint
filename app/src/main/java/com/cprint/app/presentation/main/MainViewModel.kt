package com.cprint.app.presentation.main

import android.content.Context
import android.hardware.usb.UsbDevice
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cprint.app.domain.model.Printer
import com.cprint.app.domain.model.RecentDocument
import com.cprint.app.domain.repository.PrinterRepository
import com.cprint.app.domain.usecase.document.GetRecentDocumentsUseCase
import com.cprint.app.domain.usecase.document.OpenDocumentUseCase
import com.cprint.app.domain.usecase.printer.GetConnectedPrinterUseCase
import com.cprint.app.driver.PrintDriverEngine
import com.cprint.app.driver.PrinterDriverRouter
import com.cprint.app.driver.catalog.DriverCatalog
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject

/**
 * ViewModel for MainScreen
 */
@HiltViewModel
class MainViewModel @Inject constructor(
    private val getConnectedPrinterUseCase: GetConnectedPrinterUseCase,
    private val getRecentDocumentsUseCase: GetRecentDocumentsUseCase,
    private val openDocumentUseCase: OpenDocumentUseCase,
    private val printerRepository: PrinterRepository,
    @ApplicationContext private val appContext: Context
) : ViewModel() {

    private val _uiState = MutableStateFlow<MainUiState>(MainUiState.Loading)
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val connectionError = MutableStateFlow<String?>(null)
    private val connected = MutableStateFlow(false)

    private val _driverTestStatus = MutableStateFlow<String?>(null)
    val driverTestStatus: StateFlow<String?> = _driverTestStatus.asStateFlow()

    init {
        observeData()
    }

    /** [family] defaults to escpr; [ppd] overrides the catalog PPD for CUPS-filter families. */
    fun runDriverPipelineTest(family: String? = null, ppd: String? = null, probe: Boolean = false) {
        if (_driverTestStatus.value != null) return // already running / showing result
        viewModelScope.launch {
            _driverTestStatus.value = "驱动管线测试运行中（首次需下载驱动包）…"
            if (probe) {
                val report = try {
                    val route = testRoute(family, ppd)
                    PrintDriverEngine.probeDriver(appContext, route)
                } catch (e: Exception) {
                    "probe failed: ${e.message}"
                }
                Timber.d("DriverProbe: %s", report)
                _driverTestStatus.value = "🔎 驱动探测\n$report"
                return@launch
            }
            val result = try {
                val route = testRoute(family, ppd)
                _driverTestStatus.value = "驱动管线测试运行中: ${route.family} (${route.reason})…"
                PrintDriverEngine.runPipelineTest(appContext, route)
            } catch (e: Exception) {
                Timber.e(e, "Driver pipeline test setup failed")
                PrintDriverEngine.TestResult(success = false, message = "失败: ${e.message}")
            }
            _driverTestStatus.value = buildString {
                append(if (result.success) "✅ " else "❌ ").append(result.message).append('\n')
                append("输出: ${result.outBytes} 字节 → ${result.outFile?.absolutePath ?: "-"}\n")
                if (result.headHex.isNotEmpty()) append("头16字节: ${result.headHex}\n")
                append("exit=${result.exitCode}")
                if (result.stderrLog.isNotEmpty()) append("\nstderr: ${result.stderrLog.take(500)}")
            }
        }
    }

    private fun testRoute(family: String?, ppd: String?): PrinterDriverRouter.Route {
        val catalog = DriverCatalog.load(appContext)
        val wanted = family?.uppercase(Locale.US)
        val (vendorId, deviceId) = when (wanted) {
            "BRLASER" -> 0x04F9 to "MFG:Brother;MDL:HL-L2360D series;CMD:PJL,PCL;"
            "HPLIP" -> 0x03F0 to "MFG:Hewlett-Packard;MDL:HP LaserJet Pro M404;CMD:PCL,PCLXL;"
            "SPLIX" -> 0x04E8 to "MFG:Samsung;MDL:M2020 Series;CMD:SPL;"
            "GUTENPRINT" -> 0x04B8 to "MFG:EPSON;MDL:Stylus Photo R300;CMD:ESCPL2,BDC;"
            else -> 0x04B8 to "MFG:EPSON;MDL:L3110 Series;CMD:ESCPL2,BDC,D4;"
        }
        val identity = PrinterDriverRouter.parseDeviceId(deviceId)
        val route = PrinterDriverRouter.route(vendorId, identity, catalog)
        return if (ppd != null && route.family != PrinterDriverRouter.Family.UNSUPPORTED) {
            route.copy(ppd = ppd, modelId = ppd.removeSuffix(".ppd"), reason = "${route.reason}; overridden to $ppd")
        } else route
    }

    fun clearDriverTestStatus() {
        _driverTestStatus.value = null
    }

    private fun observeData() {
        combine(
            getConnectedPrinterUseCase(),
            getRecentDocumentsUseCase.withLimit(10),
            connectionError,
            connected
        ) { printer, documents, error, isConnected ->
            MainUiState.Success(
                printer = printer,
                recentDocuments = documents,
                isPrinterConnected = isConnected && printer?.status == com.cprint.app.domain.model.PrinterStatus.READY,
                connectionError = error
            )
        }
            .catch { error ->
                Timber.e(error, "Error observing main data")
                _uiState.value = MainUiState.Error(error.message ?: "Unknown error")
            }
            .onEach { state ->
                _uiState.value = state
            }
            .launchIn(viewModelScope)
    }

    // Optional media/notification permissions must not gate local browsing.
    fun onPermissionsGranted() = Unit
    fun onPermissionsDenied() = Unit

    fun onPrinterDisconnected() {
        connected.value = false
        connectionError.value = null
    }

    fun openDocument(uri: Uri) {
        viewModelScope.launch {
            try {
                openDocumentUseCase(uri)
            } catch (e: Exception) {
                Timber.e(e, "Error opening document")
            }
        }
    }

    fun refreshData() {
        // Data is automatically refreshed through Flow
    }

    fun connectPrinter(device: UsbDevice, forceReconnect: Boolean = false) {
        viewModelScope.launch {
            try {
                Timber.d("MainViewModel: Connecting to printer ${device.deviceName} (forceReconnect=$forceReconnect)")
                val result = printerRepository.connectPrinter(device, forceReconnect = forceReconnect)
                if (result.isSuccess) {
                    Timber.d("MainViewModel: Printer connected successfully")
                    connectionError.value = null
                    connected.value = true
                } else {
                    val error = result.exceptionOrNull()
                    Timber.e(error, "MainViewModel: Failed to connect printer")
                    connected.value = false
                    connectionError.value = error?.message ?: "连接打印机失败"
                }
            } catch (e: Exception) {
                Timber.e(e, "MainViewModel: Exception connecting to printer")
                if (e is kotlinx.coroutines.CancellationException) throw e
                connected.value = false
                connectionError.value = e.message ?: "连接打印机时发生错误"
            }
        }
    }
}

/**
 * UI State for MainScreen
 */
sealed class MainUiState {
    object Loading : MainUiState()
    object PermissionsRequired : MainUiState()
    data class Success(
        val printer: Printer?,
        val recentDocuments: List<RecentDocument>,
        val isPrinterConnected: Boolean,
        val connectionError: String? = null
    ) : MainUiState()
    data class Error(val message: String) : MainUiState()
}
