package com.topdawg.focusmaxxing

import android.app.Application
import com.topdawg.focusmaxxing.data.AppContainer

/** Repositories (including explicit demo identities) survive Activity recreation. */
class FocusmaxxingApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}
