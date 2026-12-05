package com.litetube.app

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.RecyclerView

/**
 * RecyclerView with a halved fling velocity (v1.13.12): the home
 * feed scrolled too fast on 1.13.11 — one flick flew past many rows.
 * Scaling the velocity (not disabling fling) keeps the gesture
 * natural while roughly halving the fling distance.
 *
 * Note: the fling override lives here, not in a LayoutManager —
 * RecyclerView.LayoutManager has no fling() to override; the
 * velocity enters through RecyclerView.fling(), which is the
 * public override point.
 */
class SlowFlingRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    override fun fling(velocityX: Int, velocityY: Int): Boolean {
        return super.fling(
            (velocityX * FLING_VELOCITY_SCALE).toInt(),
            (velocityY * FLING_VELOCITY_SCALE).toInt()
        )
    }

    companion object {
        /** Fraction of the original fling velocity kept (v1.13.12). */
        const val FLING_VELOCITY_SCALE = 0.5f
    }
}
