package com.thepp.tinymacro

import android.app.Application
import com.thepp.tinymacro.engine.MacroEngine

class TinyMacroApplication : Application() {
    // Opening the launcher or starting its runtime creates the engine. Application startup alone
    // never binds a privileged service, starts a foreground service, or reveals an overlay.
    val engine: MacroEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { MacroEngine(this) }

    // Main-thread registry only, never a persisted auto-start flag. Onboarding can ask an existing
    // runtime to close its own windows without starting a new service before permissions are ready.
    internal var runtimeSessionCloser: (() -> Unit)? = null
}
