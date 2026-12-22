package com.noki.vpn.ui

import android.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

internal fun qrPayloadBitmap(
    payload: String,
    pairing: Boolean,
): ImageBitmap {
    // At level Q the fixed-length pairing URL occupies 41 modules plus a four-module quiet zone.
    val sizePx = if (pairing) 490 else 512
    val hints = mapOf(
        EncodeHintType.ERROR_CORRECTION to if (pairing) ErrorCorrectionLevel.Q else ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to if (pairing) 4 else 1,
    )
    val matrix = QRCodeWriter().encode(
        payload,
        BarcodeFormat.QR_CODE,
        sizePx,
        sizePx,
        hints,
    )
    val bitmap = createBitmap(sizePx, sizePx)
    val row = IntArray(sizePx)
    for (y in row.indices) {
        for (x in row.indices) row[x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
        bitmap.setPixels(row, 0, sizePx, 0, y, sizePx, 1)
    }
    return bitmap.asImageBitmap()
}
