package com.yvesds.vt5.splash

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.yvesds.vt5.BuildConfig
import com.yvesds.vt5.R
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.databinding.SchermSplashBinding
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.update.AppUpdateNotificationHelper
import com.yvesds.vt5.hoofd.HoofdActiviteit
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.milliseconds

/**
 * SplashActiviteit - Toont het VT5 logo tijdens het opstarten
 */
@SuppressLint("CustomSplashScreen")
class SplashActiviteit : AppCompatActivity() {

    companion object {
        private const val SPLASH_DURATION_MS = 1500L
    }

    private lateinit var binding: SchermSplashBinding
    private var splashJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppUpdateNotificationHelper.cancelAppUpdatedNotification(this)
        binding = SchermSplashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvSplashVersion.text = getString(R.string.splash_version_format, BuildConfig.VERSION_NAME)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {}
        })

        splashJob = lifecycleScope.launch {
            val startedAt = System.currentTimeMillis()
            val fullText = getString(R.string.bsi_titel)
            val spannable = android.text.SpannableString(fullText)
            if (fullText.length >= 15) {
                spannable.setSpan(android.text.style.RelativeSizeSpan(1.5f), 0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                spannable.setSpan(android.text.style.ForegroundColorSpan(android.graphics.Color.WHITE), 0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                spannable.setSpan(android.text.style.RelativeSizeSpan(1.5f), 4, 5, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                spannable.setSpan(android.text.style.ForegroundColorSpan(android.graphics.Color.WHITE), 4, 5, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                spannable.setSpan(android.text.style.RelativeSizeSpan(1.5f), 14, 15, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                spannable.setSpan(android.text.style.ForegroundColorSpan(android.graphics.Color.WHITE), 14, 15, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            binding.tvBsiTitle.text = spannable

            // Garandeer dat preload gestart is
            ServerDataCache.preload(this@SplashActiviteit)

            val isAiEnabled = com.yvesds.vt5.core.opslag.AppDataStore.isAiEnabled(this@SplashActiviteit)

            // Geef de schermvullende opstartafbeelding minimaal 1.5 seconde zichtbaarheid tijdens het hot-preloaden
            delay(1500.milliseconds)
            if (!isActive) return@launch

            if (isAiEnabled) {
                binding.ivSplashLogo.animate().alpha(0f).setDuration(400).start()
                delay(400.milliseconds)
                if (!isActive) return@launch

                binding.containerAiLogo.animate().alpha(1.0f).setDuration(400).start()
            }

            withTimeoutOrNull(4000.milliseconds) {
                val aliasJob = async { VT5App.awaitStartupAliasRefresh() }
                val dataJob = async {
                    try {
                        ServerDataCache.getOrLoad(this@SplashActiviteit)
                    } catch (e: Exception) {
                        android.util.Log.w("Splash", "ServerData preload failed: ${e.message}")
                    }
                }
                aliasJob.await()
                dataJob.await()
            }

            binding.pbLoading.visibility = android.view.View.INVISIBLE

            val elapsed = System.currentTimeMillis() - startedAt
            val remaining = (SPLASH_DURATION_MS - elapsed).coerceAtLeast(0L)
            if (remaining > 0L) {
                delay(remaining.milliseconds)
            }

            if (isActive) {
                navigateToMain()
            }
        }
    }
    
    override fun onDestroy() {
        splashJob?.cancel()
        super.onDestroy()
    }
    
    private fun navigateToMain() {
        if (!isFinishing && !isDestroyed) {
            val intent = Intent(this, HoofdActiviteit::class.java)
            if (com.yvesds.vt5.ai.ModelManager.getLoadedModel() != null) {
                intent.putExtra("ai_model_loaded", true)
            }
            startActivity(intent)
            finish()
        }
    }
}
