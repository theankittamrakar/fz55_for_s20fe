package com.example.fzlook

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView

/** A TextureView that stays 3:4 so the picture is never stretched. */
class PreviewView(context: Context, attrs: AttributeSet?) : TextureView(context, attrs) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        if (w * 4 <= h * 3) setMeasuredDimension(w, w * 4 / 3) else setMeasuredDimension(h * 3 / 4, h)
    }
}
