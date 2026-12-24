package app.clipnear

import android.content.Context
import android.net.TetheringInterface
import android.net.TetheringManager

@android.annotation.TargetApi(36)
fun Context.watchTethers(changed:(Set<String>)->Unit):()->Unit {
    val manager=getSystemService(TetheringManager::class.java)!!
    val listener=object:TetheringManager.TetheringEventCallback {
        override fun onTetheredInterfacesChanged(interfaces:Set<TetheringInterface>) {
            changed(interfaces.map { it.getInterface() }.toSet())
        }
    }
    manager.registerTetheringEventCallback(mainExecutor,listener)
    return { manager.unregisterTetheringEventCallback(listener) }
}
