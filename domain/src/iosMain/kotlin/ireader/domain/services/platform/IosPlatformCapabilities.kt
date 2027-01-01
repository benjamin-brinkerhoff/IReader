package ireader.domain.services.platform

import platform.UIKit.UIDevice

/**
 * iOS implementation of [PlatformCapabilities].
 */
class IosPlatformCapabilities : PlatformCapabilities {

    private val device: UIDevice
        get() = UIDevice.currentDevice

    override val platformType: PlatformType = PlatformType.IOS

    override val platformVersion: String
        get() = "${device.systemName} ${device.systemVersion}"

    override val hasFileSystemAccess: Boolean = true

    override val hasNotificationSupport: Boolean = true

    override val hasBackgroundServiceSupport: Boolean = true

    override val hasTTSSupport: Boolean = true

    override val hasBiometricSupport: Boolean = true

    override val hasCameraSupport: Boolean = true

    override val hasVibrationSupport: Boolean = true

    override val deviceModel: String
        get() = device.model

    override val deviceManufacturer: String = "Apple"

    override val isEmulator: Boolean
        get() = device.name.contains("Simulator", ignoreCase = true)
}
