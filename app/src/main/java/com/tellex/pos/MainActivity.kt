package com.tellex.pos

import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.tellex.pos.pos.StaffSession
import com.tellex.pos.ui.DineXApp
import com.tellex.pos.ui.theme.DineXTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var session: StaffSession

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // POS screens stay on during service
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { DineXTheme { DineXApp() } }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        session.touch()
        return super.dispatchTouchEvent(ev)
    }
}
