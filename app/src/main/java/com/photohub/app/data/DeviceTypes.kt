package com.photohub.app.data

import java.util.Locale

/** Device-type labels produced by [classifyDeviceType]. */
object DeviceTypes {
    const val PHONE = "Phone"
    const val CAMERA = "Camera"
    const val ACTION_CAMERA = "Action camera"
    const val DRONE = "Drone / gimbal"
}

/** Rough what-took-this classification from the EXIF maker (best effort, null if unknown). */
fun classifyDeviceType(make: String?, model: String?): String? {
    val m = make?.lowercase(Locale.US) ?: return null
    val mod = model?.lowercase(Locale.US).orEmpty()
    val phoneMakers = setOf(
        "samsung", "apple", "google", "xiaomi", "redmi", "oneplus", "huawei", "honor",
        "motorola", "oppo", "vivo", "realme", "nothing", "lg", "htc", "nokia", "asus",
        "zte", "lenovo", "tcl", "fairphone",
    )
    val cameraMakers = setOf(
        "canon", "nikon", "fujifilm", "fuji", "panasonic", "olympus", "om digital",
        "leica", "pentax", "ricoh", "hasselblad", "sigma", "phase one", "kodak", "casio",
    )
    return when {
        "gopro" in m || "insta360" in m -> DeviceTypes.ACTION_CAMERA
        "dji" in m -> DeviceTypes.DRONE
        phoneMakers.any { it in m } -> DeviceTypes.PHONE
        "sony" in m -> if ("xperia" in mod || mod.startsWith("xq-")) DeviceTypes.PHONE else DeviceTypes.CAMERA
        cameraMakers.any { it in m } -> DeviceTypes.CAMERA
        else -> null
    }
}
