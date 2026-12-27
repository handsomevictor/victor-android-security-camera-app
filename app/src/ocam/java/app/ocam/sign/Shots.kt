package app.ocam.sign

import app.ocam.crypto.Keys
import app.ocam.mark.Embedder
import app.ocam.mark.Exif
import app.ocam.mark.Lap
import app.ocam.mark.Photo
import app.ocam.mark.Segments

/** 签名之前的那一半。不碰安卓的东西，电脑上的单元测试也能跑。 */
object Shots {
    /** 水印、锁盒、EXIF。成品的 EXIF 照白名单写（PLAN.md 5.2）：方向、拍摄时间、相机写的曝光这几项、时间说明。 */
    fun protect(jpg: ByteArray, k: Keys, ct: ByteArray, fields: Map<String, String>, embed: Embedder, time: TimeStatement, lap: Lap = Lap { }, extras: Photo.Extras = Photo.Extras()): Photo.Protected {
        val shot = Exif.shot(jpg)
        val x = Photo.Extras(extras.watermark, extras.restorable, extras.origin, extras.psnr, extras.exif ?: { o -> Exif.segment(o, TimeStatement.EXIF_NOTE, shot, time.phone) }, extras.verify)
        return Photo.protect(jpg, k, ct, fields, embed, lap = lap, extras = x)
    }

    /**
     * “安全”页里全部关掉时（F9-2）：画面数据就是相机给的，一个字节不动；附加段只留色彩配置和照白名单写的 EXIF（多一条时间说明）。
     * 没有锁盒，没有签名。
     */
    fun plain(jpg: ByteArray, time: TimeStatement): ByteArray {
        val meta = Segments.meta(jpg)
        return Segments.canonical(jpg, meta.orientation, meta.icc, Exif.segment(meta.orientation, TimeStatement.EXIF_NOTE, Exif.shot(jpg), time.phone))
    }
}
