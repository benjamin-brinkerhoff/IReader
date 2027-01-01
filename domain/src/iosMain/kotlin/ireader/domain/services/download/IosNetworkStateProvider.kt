package ireader.domain.services.download

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_path_get_status
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_monitor_t
import platform.Network.nw_path_status_satisfiable
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_uses_interface_type
import platform.darwin.dispatch_get_main_queue

/**
 * iOS implementation of [NetworkStateProvider] using Apple's Network framework.
 */
@OptIn(ExperimentalForeignApi::class)
class IosNetworkStateProvider : NetworkStateProvider {

    private var pathMonitor: nw_path_monitor_t? = null

    private val _networkState = MutableStateFlow(NetworkType.WIFI)
    override val networkState: StateFlow<NetworkType> = _networkState.asStateFlow()

    init {
        val monitor = nw_path_monitor_create()
        pathMonitor = monitor
        nw_path_monitor_set_update_handler(monitor) { path ->
            val status = nw_path_get_status(path)
            val connected = status == nw_path_status_satisfied ||
                status == nw_path_status_satisfiable
            _networkState.value = when {
                !connected -> NetworkType.NONE
                nw_path_uses_interface_type(path, nw_interface_type_wifi) -> NetworkType.WIFI
                nw_path_uses_interface_type(path, nw_interface_type_cellular) -> NetworkType.MOBILE
                else -> NetworkType.OTHER
            }
        }
        nw_path_monitor_set_queue(monitor, dispatch_get_main_queue())
        nw_path_monitor_start(monitor)
    }
}
