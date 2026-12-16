package com.opencursor.service

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Whether the cursor service is actually running in this process. Being switched on in
 * Accessibility settings isn't enough: after a crash Android can leave it on but stopped.
 * Observable, so the home screen updates the moment the service connects.
 */
object ServiceStatus {
    var running by mutableStateOf(false)
        internal set
}
