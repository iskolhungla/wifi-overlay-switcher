package com.iskol.wifioverlay

import android.app.Activity
import android.os.Bundle

/**
 * Невидимый «трамплин»: запускает оверлей и сразу закрывается. Используется плиткой шторки
 * (startActivityAndCollapse — шторка сворачивается сама) и нажатием на уведомление.
 */
class ShowOverlayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OverlayService.show(this)
        finish()
    }
}
