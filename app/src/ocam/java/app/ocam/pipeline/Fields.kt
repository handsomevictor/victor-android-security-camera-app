package app.ocam.pipeline

import android.location.Location
import android.os.Build
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import app.grapheneos.camera.CamConfig
import app.ocam.Prefs
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.json.JSONObject

/**
 * 按快门那一刻，锁盒里要写的几项（F4 的表）。每一项是一段 JSON 文字；关掉的、没填的不出现，锁盒里就是 null，界面上显示“未记录”。
 * origin 不在这里：它由处理照片的代码填。camera 里相机写在 EXIF 里的那几样（ISO、快门、光圈、焦距）也是处理时再补。
 */
object Fields {
    fun of(prefs: Prefs, location: Location?, cam: CamConfig?): JSONObject {
        val f = JSONObject()
        for (item in listOf("name", "user", "note")) if (prefs.item(item)) prefs.text(item).takeIf { it.isNotBlank() }?.let { f.put(item, JSONObject.quote(it)) }
        if (location != null) f.put("place", place(location).toString())
        if (prefs.item("phone")) f.put("phone", phone().toString())
        if (prefs.item("hwid")) hwid(prefs.text("imei1"), prefs.text("imei2"), prefs.text("serial"))?.let { f.put("hwid", it.toString()) }
        if (prefs.item("camera")) f.put("camera", camera(cam).toString())
        return f
    }

    /** 位置：经纬度、精度、海拔、定位来源、是否模拟位置、定位给出的时间。 */
    fun place(l: Location): JSONObject = JSONObject()
        .put("lat", l.latitude).put("lon", l.longitude)
        .put("accuracy_m", if (l.hasAccuracy()) l.accuracy.toDouble() else JSONObject.NULL)
        .put("altitude_m", if (l.hasAltitude()) l.altitude else JSONObject.NULL)
        .put("provider", l.provider ?: JSONObject.NULL)
        .put("mock", l.isMock)
        .put("time", Instant.ofEpochMilli(l.time).truncatedTo(ChronoUnit.SECONDS).toString())

    /** 手机信息。启动验证状态要从钥匙的出生证明里读，第 8 步做钥匙页时补上，现在写 null。 */
    fun phone(): JSONObject = JSONObject()
        .put("brand", Build.BRAND).put("model", Build.MODEL).put("os", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
        .put("patch", Build.VERSION.SECURITY_PATCH).put("fingerprint", Build.FINGERPRINT).put("verified_boot", JSONObject.NULL)

    /** 硬件号码都是手填的。三样都没填就不记这一项。 */
    fun hwid(imei1: String, imei2: String, serial: String): JSONObject? {
        if (imei1.isBlank() && imei2.isBlank() && serial.isBlank()) return null
        fun v(s: String): Any = s.trim().ifEmpty { JSONObject.NULL }
        return JSONObject().put("imei1", v(imei1)).put("imei2", v(imei2)).put("serial", v(serial))
    }

    /** 拍的那一刻相机的状态：镜头、变焦、闪光灯、模式。读不到的写 null，不能因为这个拍不成。 */
    fun camera(cam: CamConfig?): JSONObject {
        val o = JSONObject()
        try {
            if (cam == null) return o
            o.put("lens", when (cam.lensFacing) { CameraSelector.LENS_FACING_FRONT -> "front"; CameraSelector.LENS_FACING_BACK -> "back"; else -> "other" })
            o.put("zoom", cam.zoomState?.zoomRatio?.toDouble() ?: JSONObject.NULL)
            o.put("flash", when (cam.flashMode) { ImageCapture.FLASH_MODE_ON -> "on"; ImageCapture.FLASH_MODE_AUTO -> "auto"; ImageCapture.FLASH_MODE_OFF -> "off"; else -> "other" })
            o.put("mode", cam.currentMode.name.lowercase())
        } catch (e: RuntimeException) { /* 相机正在切换时有的值还没准备好 */ }
        return o
    }

}
