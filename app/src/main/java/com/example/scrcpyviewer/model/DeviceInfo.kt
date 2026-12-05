package com.example.scrcpyviewer.model

import android.os.Parcel
import android.os.Parcelable
import com.google.gson.annotations.SerializedName
import java.util.concurrent.atomic.AtomicBoolean

data class DeviceInfo(
    @SerializedName("serial") val serial: String = "",
    @SerializedName("model") val model: String = "Unknown Device",
    @SerializedName("device_name") val deviceName: String = "",
    @SerializedName("android_version") val androidVersion: String = "",
    @SerializedName("screen_width") val screenWidth: Int = 0,
    @SerializedName("screen_height") val screenHeight: Int = 0,
    @SerializedName("screen_density") val screenDensity: Int = 0,
    @SerializedName("rotation") val rotation: Int = 0,
    @SerializedName("connected") val isConnected: Boolean = false,
    @SerializedName("authorized") val isAuthorized: Boolean = false,
    @SerializedName("paired") val isPaired: Boolean = false,
    @SerializedName("ip") val ip: String = "",
    @SerializedName("port") val port: Int = 5555
) : Parcelable {

    constructor(parcel: Parcel) : this(
        serial = parcel.readString() ?: "",
        model = parcel.readString() ?: "Unknown Device",
        deviceName = parcel.readString() ?: "",
        androidVersion = parcel.readString() ?: "",
        screenWidth = parcel.readInt(),
        screenHeight = parcel.readInt(),
        screenDensity = parcel.readInt(),
        rotation = parcel.readInt(),
        isConnected = parcel.readByte() != 0.toByte(),
        isAuthorized = parcel.readByte() != 0.toByte(),
        isPaired = parcel.readByte() != 0.toByte(),
        ip = parcel.readString() ?: "",
        port = parcel.readInt()
    )

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(serial)
        dest.writeString(model)
        dest.writeString(deviceName)
        dest.writeString(androidVersion)
        dest.writeInt(screenWidth)
        dest.writeInt(screenHeight)
        dest.writeInt(screenDensity)
        dest.writeInt(rotation)
        dest.writeByte(if (isConnected) 1 else 0)
        dest.writeByte(if (isAuthorized) 1 else 0)
        dest.writeByte(if (isPaired) 1 else 0)
        dest.writeString(ip)
        dest.writeInt(port)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<DeviceInfo> {
        override fun createFromParcel(parcel: Parcel): DeviceInfo = DeviceInfo(parcel)
        override fun newArray(size: Int): Array<DeviceInfo?> = arrayOfNulls(size)
    }

    val displayName: String
        get() = if (deviceName.isNotBlank()) deviceName else model

    val connectionString: String
        get() = "$ip:$port"

    val isOnline: Boolean
        get() = isConnected && isAuthorized

    // Runtime state (not persisted)
    val mirroringActive = AtomicBoolean(false)
}

data class ConnectionConfig(
    val ip: String,
    val port: Int = 5555,
    val pairingPort: Int? = null,
    val pairingCode: String? = null,
    val usePairing: Boolean = false
) : Parcelable {

    constructor(parcel: Parcel) : this(
        ip = parcel.readString() ?: "",
        port = parcel.readInt(),
        pairingPort = if (parcel.readByte() != 0.toByte()) parcel.readInt() else null,
        pairingCode = parcel.readString(),
        usePairing = parcel.readByte() != 0.toByte()
    )

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(ip)
        dest.writeInt(port)
        dest.writeByte(if (pairingPort != null) 1 else 0)
        pairingPort?.let { dest.writeInt(it) }
        dest.writeString(pairingCode)
        dest.writeByte(if (usePairing) 1 else 0)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<ConnectionConfig> {
        override fun createFromParcel(parcel: Parcel): ConnectionConfig = ConnectionConfig(parcel)
        override fun newArray(size: Int): Array<ConnectionConfig?> = arrayOfNulls(size)
    }
}

data class ScrcpyConfig(
    val bitrate: Int = 8000000,        // 8 Mbps default
    val maxFps: Int = 60,
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    val showTouches: Boolean = false,
    val stayAwake: Boolean = true,
    val control: Boolean = true,
    val audio: Boolean = false,
    val crop: String? = null,
    val recordFile: String? = null,
    val codecOptions: String? = null,
    val encoder: String? = null,       // "h264", "h265", "av1"
    val displayId: Int = 0,
    val lockVideoOrientation: Int = 0, // 0=unlocked, 1=portrait, 2=landscape
    val tunnelForward: Boolean = true,
    val cleanup: Boolean = true,
    val powerOffOnClose: Boolean = false,
    val showFps: Boolean = true
) : Parcelable {

    constructor(parcel: Parcel) : this(
        bitrate = parcel.readInt(),
        maxFps = parcel.readInt(),
        maxWidth = parcel.readInt(),
        maxHeight = parcel.readInt(),
        showTouches = parcel.readByte() != 0.toByte(),
        stayAwake = parcel.readByte() != 0.toByte(),
        control = parcel.readByte() != 0.toByte(),
        audio = parcel.readByte() != 0.toByte(),
        crop = parcel.readString(),
        recordFile = parcel.readString(),
        codecOptions = parcel.readString(),
        encoder = parcel.readString(),
        displayId = parcel.readInt(),
        lockVideoOrientation = parcel.readInt(),
        tunnelForward = parcel.readByte() != 0.toByte(),
        cleanup = parcel.readByte() != 0.toByte(),
        powerOffOnClose = parcel.readByte() != 0.toByte(),
        showFps = parcel.readByte() != 0.toByte()
    )

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(bitrate)
        dest.writeInt(maxFps)
        dest.writeInt(maxWidth)
        dest.writeInt(maxHeight)
        dest.writeByte(if (showTouches) 1 else 0)
        dest.writeByte(if (stayAwake) 1 else 0)
        dest.writeByte(if (control) 1 else 0)
        dest.writeByte(if (audio) 1 else 0)
        dest.writeString(crop)
        dest.writeString(recordFile)
        dest.writeString(codecOptions)
        dest.writeString(encoder)
        dest.writeInt(displayId)
        dest.writeInt(lockVideoOrientation)
        dest.writeByte(if (tunnelForward) 1 else 0)
        dest.writeByte(if (cleanup) 1 else 0)
        dest.writeByte(if (powerOffOnClose) 1 else 0)
        dest.writeByte(if (showFps) 1 else 0)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<ScrcpyConfig> {
        override fun createFromParcel(parcel: Parcel): ScrcpyConfig = ScrcpyConfig(parcel)
        override fun newArray(size: Int): Array<ScrcpyConfig?> = arrayOfNulls(size)
    }

    fun toScrcpyArgs(): List<String> {
        val args = mutableListOf<String>()
        
        if (bitrate > 0) args += listOf("-b", bitrate.toString())
        if (maxFps > 0) args += listOf("--max-fps", maxFps.toString())
        if (maxWidth > 0) args += listOf("--max-size", "$maxWidth")
        if (showTouches) args.add("--show-touches")
        if (stayAwake) args.add("--stay-awake")
        if (!control) args.add("--no-control")
        if (audio) args.add("--audio")
        crop?.let { args += listOf("--crop", it) }
        recordFile?.let { args += listOf("--record", it) }
        codecOptions?.let { args += listOf("--codec-options", it) }
        encoder?.let { args += listOf("--video-codec", it) }
        if (displayId > 0) args += listOf("--display-id", displayId.toString())
        if (lockVideoOrientation > 0) args += listOf("--lock-video-orientation", lockVideoOrientation.toString())
        if (!tunnelForward) args.add("--no-forward")
        if (!cleanup) args.add("--no-cleanup")
        if (powerOffOnClose) args.add("--power-off-on-close")
        if (showFps) args.add("--show-fps")
        
        return args
    }
}

data class MirrorStats(
    var fps: Float = 0f,
    var bitrate: Long = 0L,
    var latency: Long = 0L,
    var framesDecoded: Long = 0L,
    var framesDropped: Long = 0L,
    var bytesReceived: Long = 0L,
    var startTime: Long = System.currentTimeMillis()
)