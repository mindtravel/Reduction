package com.mindtravel.reduction.runtime.api.tasks

enum class ExecutorCapability(val wire: String) {
    Git("git"), Node("node"), Java("java"), Gradle("gradle"), Wsl("wsl"),
    Adb("adb"), AndroidDevice("android-device"), WslJava("wsl:java"),
    WslGradle("wsl:gradle"), WslAdb("wsl:adb"), WslAndroidDevice("wsl:android-device");

    val requiresWsl: Boolean get() = this == Wsl || wire.startsWith("wsl:")
    val needsDevice: Boolean get() = this == AndroidDevice || this == WslAndroidDevice

    companion object {
        fun fromWire(value: String): ExecutorCapability =
            requireNotNull(entries.firstOrNull { it.wire == value }) { "未知的执行器能力：$value" }
    }
}

/** ADB accepts the target only as an explicit serial, never by default-device selection. */
data class AndroidDeviceTarget(val serial: String) {
    init {
        require(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}").matches(serial)) { "无效的 Android 设备序列号" }
    }
}

data class ExecutorRequirements(
    val capabilities: Set<ExecutorCapability> = emptySet(),
    val device: AndroidDeviceTarget? = null
) {
    init {
        val deviceCapabilities = capabilities.count { it.needsDevice }
        require(deviceCapabilities <= 1) { "请选择 Android 设备所在的一个执行宿主" }
        require((deviceCapabilities == 1) == (device != null)) { "Android 设备能力必须指定 androidDevice.serial" }
    }

    val blockOnWindows: DispatchBlock? get() =
        if (capabilities.any { it.requiresWsl }) DispatchBlock(
            BlockReason.EXECUTOR_ROUTE_UNAVAILABLE, Route.Upstream,
            "当前任务绑定到 Windows 沙箱。请通过已配置的 WSL/SSH 执行宿主执行 WSL 能力。"
        ) else null

    val wire: String get() = capabilities.map { it.wire }.sorted().joinToString(",")

    companion object {
        fun capabilitiesFromWire(wire: String): Set<ExecutorCapability> =
            wire.split(',').map(String::trim)
                .filter { it.isNotEmpty() && it != "本机只读文件" }
                .map(ExecutorCapability::fromWire).toSet()

        fun fromWire(wire: String, serial: String?): ExecutorRequirements =
            ExecutorRequirements(capabilitiesFromWire(wire), serial?.let(::AndroidDeviceTarget))
    }
}
