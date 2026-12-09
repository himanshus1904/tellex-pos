package com.tellex.pos

import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.tellex.pos.domain.Session
import com.tellex.pos.ui.TellexApp
import com.tellex.pos.ui.theme.TellexTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var session: Session
    @Inject lateinit var lanPrefs: com.tellex.pos.sync.LanPrefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // POS screens stay on during service
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // main device: resume sharing with screens / waiter phones
        if (lanPrefs.serverEnabled && lanPrefs.mode.value != com.tellex.pos.sync.DeviceMode.WAITER) runCatching { com.tellex.pos.sync.PosServerService.start(this) }
        setContent { TellexTheme { TellexApp() } }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        session.touch()
        return super.dispatchTouchEvent(ev)
    }
}
