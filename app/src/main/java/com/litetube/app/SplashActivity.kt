package com.litetube.app

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.media.MediaPlayer
import android.net.Uri
import android.view.View
import android.widget.VideoView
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
        val glow = findViewById<View>(R.id.splashGlow)
        val tagline = findViewById<View>(R.id.splashTagline)
        val progress = findViewById<View>(R.id.splashProgress)

        // v1.15.31: clearly visible animation. v1.15.29 only faded the
        // same small logo on the same flat navy, so on the phone it
        // looked like the old static splash. Now: gradient background,
        // pulsing red glow ring, big logo with overshoot, tagline, and
        // a red progress bar filling over the splash duration.
        logo.alpha = 0f
        logo.scaleX = 0.45f
        logo.scaleY = 0.45f
        name.alpha = 0f
        name.translationY = 36f
        tagline.alpha = 0f
        tagline.translationY = 24f
        glow.alpha = 0f
        glow.scaleX = 0.7f
        glow.scaleY = 0.7f
        progress.scaleX = 0f
        progress.pivotX = 0f

        val logoIn = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(logo, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(logo, View.SCALE_X, 0.45f, 1f),
                ObjectAnimator.ofFloat(logo, View.SCALE_Y, 0.45f, 1f)
            )
            duration = 1000
            interpolator = OvershootInterpolator(2.2f)
        }
        val glowIn = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(glow, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(glow, View.SCALE_X, 0.7f, 1f),
                ObjectAnimator.ofFloat(glow, View.SCALE_Y, 0.7f, 1f)
            )
            duration = 800
            interpolator = DecelerateInterpolator()
        }
        // Gentle pulse after the ring lands, so the splash visibly lives.
        val glowPulse = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(glow, View.SCALE_X, 1f, 1.08f, 1f),
                ObjectAnimator.ofFloat(glow, View.SCALE_Y, 1f, 1.08f, 1f),
                ObjectAnimator.ofFloat(glow, View.ALPHA, 1f, 0.55f, 1f)
            )
            duration = 900
            startDelay = 850
        }
        val taglineIn = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(tagline, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(tagline, View.TRANSLATION_Y, 24f, 0f)
            )
            duration = 600
            startDelay = 650
            interpolator = DecelerateInterpolator()
        }
        val progressFill = ObjectAnimator.ofFloat(progress, View.SCALE_X, 0f, 1f).apply {
            duration = 1900
            interpolator = DecelerateInterpolator()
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
            playTogether(logoIn, nameIn, glowIn, glowPulse, taglineIn, progressFill)
            start()
        }

        handoverJob = lifecycleScope.launch {
            delay(1900)
            handOver()
        }
        playSplashVideo()
    }

    /**
     * Approved logo animation video (v1.15.33): the user's approved
     * 4 s logo video, compressed to 540x960 / ~97 KB and muted (a
     * splash must not surprise with sound), bundled as
     * res/raw/splash_logo.mp4. It plays over the animated splash;
     * home opens when it ends. Tap / any key still skips at once.
     * If the video cannot load or play on this device, it stays
     * hidden and the animated logo underneath runs its normal
     * ~1.9 s — the fallback is the previous splash, never a black
     * screen and never a slower start.
     */
    private fun playSplashVideo() {
        val video = findViewById<VideoView>(R.id.splashVideo)
        try {
            video.setVideoURI(
                Uri.parse("android.resource://$packageName/${R.raw.splash_logo}")
            )
            video.setOnPreparedListener { player ->
                player.setVolume(0f, 0f)
                player.setVideoScalingMode(
                    MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                )
                video.visibility = View.VISIBLE
                // The video is the splash now: hold the handover
                // until it ends (hard cap below so a stuck player
                // can never trap the user here).
                handoverJob?.cancel()
                handoverJob = lifecycleScope.launch {
                    delay(4500)
                    handOver()
                }
                video.start()
            }
            video.setOnCompletionListener { handOver() }
            video.setOnErrorListener { _, _, _ ->
                // Fallback: hide the video, animated splash below
                // finishes on its own timer.
                video.visibility = View.GONE
                true
            }
        } catch (e: Exception) {
            video.visibility = View.GONE
        }
    }

    /**
     * The single handover point (v1.15.34): every path — video end,
     * 4.5 s cap, animated-splash timer, tap skip, key skip — comes
     * through here exactly once. The video player is fully stopped
     * and its surface released BEFORE home opens, so MainActivity
     * gets a clean window with working touch focus. (v1.15.33
     * skipped on ACTION_DOWN while the VideoView surface was still
     * tearing down; on the user's phone home then showed but every
     * tap only rippled and no command followed.)
     */
    private fun handOver() {
        if (handedOver) return
        handedOver = true
        handoverJob?.cancel()
        try {
            val video = findViewById<VideoView>(R.id.splashVideo)
            video.setOnCompletionListener(null)
            video.setOnErrorListener(null)
            video.stopPlayback()
            video.suspend()
            video.visibility = View.GONE
        } catch (e: Exception) {
            // Already gone; handover continues either way.
        }
        startActivity(Intent(this@SplashActivity, MainActivity::class.java))
        finish()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Skip on finger-UP, not DOWN (v1.15.34): handing over while
        // the finger is still down races the VideoView surface
        // teardown against MainActivity's window focus.
        if (event.action == MotionEvent.ACTION_UP) handOver()
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Same rule for remote keys: act on key-UP, consume DOWN.
        if (event.action == KeyEvent.ACTION_UP) handOver()
        return true
    }
}
