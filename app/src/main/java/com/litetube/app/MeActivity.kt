package com.litetube.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * ME tab screen (v1.15.27): app name + version, and the real actions
 * the old dialog was supposed to offer — Settings, check for updates,
 * visit website, clear watch history (only while history exists) and
 * stop background audio (only while it is playing).
 *
 * Why a screen: the old ME dialog called both setMessage() and
 * setItems() on one AlertDialog; Android showed only the message
 * (version + Close) and hid the items, so the tab looked dead on the
 * phone. Every row here is a real, working action — no fake buttons.
 * Same light theme + D-Pad focus rules as SettingsActivity.
 */
class MeActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        android.widget.Toast.makeText(this, "Me khul gaya", android.widget.Toast.LENGTH_SHORT).show()
        setContentView(R.layout.activity_me)

        findViewById<ImageButton>(R.id.meBack).setOnClickListener { finish() }

        findViewById<TextView>(R.id.meVersion).text = getString(
            R.string.me_version_format,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )

        findViewById<Button>(R.id.meSettingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        val checkStatus = findViewById<TextView>(R.id.meCheckStatus)
        findViewById<Button>(R.id.meCheckUpdatesButton).setOnClickListener {
            (application as LiteTubeApp).updateManager.checkNow()
            checkStatus.text = getString(R.string.me_checking)
        }

        findViewById<Button>(R.id.meVisitSiteButton).setOnClickListener {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://littletube.vercel.app"))
                )
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.status_error, Toast.LENGTH_SHORT).show()
            }
        }

        // "Clear watch history" (v1.13.0, §4): shown only while there
        // is history to clear.
        val watchHistory = WatchHistory(this)
        val clearHistoryButton = findViewById<Button>(R.id.meClearHistoryButton)
        if (watchHistory.load().isEmpty()) {
            clearHistoryButton.visibility = View.GONE
        } else {
            clearHistoryButton.setOnClickListener {
                watchHistory.clear()
                clearHistoryButton.visibility = View.GONE
                Toast.makeText(
                    this,
                    R.string.history_cleared,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        // "Stop background audio" (v1.13.0, §1): shown only while the
        // service is playing.
        val stopAudioButton = findViewById<Button>(R.id.meStopAudioButton)
        if (!PlaybackService.isPlaying) {
            stopAudioButton.visibility = View.GONE
        } else {
            stopAudioButton.setOnClickListener {
                stopService(Intent(this, PlaybackService::class.java))
                stopAudioButton.visibility = View.GONE
                Toast.makeText(
                    this,
                    R.string.background_audio_stopped,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}
