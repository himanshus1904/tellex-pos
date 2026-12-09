package com.tellex.pos

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

/** Services (live updates, printing, offline upload) are started by the root screen once the device is registered. */
@HiltAndroidApp
class TellexApplication : Application()
