package com.tellex.pos

import android.app.Application
import com.tellex.pos.messaging.MessageDispatcher
import com.tellex.pos.print.PrintManager
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class TellexApplication : Application() {
    @Inject lateinit var printManager: PrintManager
    @Inject lateinit var messages: MessageDispatcher
    @Inject lateinit var cloud: com.tellex.pos.sync.cloud.CloudSync

    override fun onCreate() {
        super.onCreate()
        // resume any print jobs left over from a crash / power cut
        printManager.kick()
        // resume queued customer messages (bills, order ready…)
        messages.start()
        // upload to Tellex Cloud in the background when it is switched on
        cloud.start()
    }
}
