package com.litetube.app

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Starting screen: the existing LittleTube logo, animated in
 * (v1.15.29, Pro TV Live style) — the logo scales up with a small
 * overshoot and fades in, the name rises under it, ~1.9 s total,
 * then hands over to MainActivity. Tap or any key skips straight
 * to home, so the splash never slows a returning user down. The
 * home feed loads after the handover; nothing here blocks on the
 * network, and nothing is focusable, so D-Pad users cannot get
 * stuck — any remote key also skips.
 */
class SplashActivity : AppCompatActivity() {

    private var handoverJob: Job? = null
    private var handedOver = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)

        val logo = findViewById<View>(R.id.splashLogo)
        val name = findViewById<View>(R.id.splashName)

        logo.alpha = 0f
        logo.scaleX = 0.6f
        logo.scaleY = 0.6f
        name.alpha = 0f
        name.translationY = 24f

        val logoIn = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(logo, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(logo, View.SCALE_X, 0.6f, 1f),
                ObjectAnimator.ofFloat(logo, View.SCALE_Y, 0.6f, 1f)
            )
            duration = 900
            interpolator = OvershootInterpolator(1.6f)
        }
        val nameIn = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(name, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(name, View.TRANSLATION_Y, 24f, 0f)
            )
            duration = 600
            startDelay = 350
            interpolator = DecelerateInterpolator()
        }
        AnimatorSet().apply {
            playTogether(logoIn, nameIn)
            start()
        }

        handoverJob = lifecycleScope.launch {
            delay(1900)
            handOver()
        }
    }

    private fun handOver() {
        if (handedOver) return
        handedOver = true
        handoverJob?.cancel()
        startActivity(Intent(this@SplashActivity, MainActivity::class.java))
        finish()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) handOver()
        return super.onTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            handOver()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
