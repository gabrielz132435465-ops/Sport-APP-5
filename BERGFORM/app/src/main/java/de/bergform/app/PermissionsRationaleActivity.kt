package de.bergform.app

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import android.view.Gravity
import android.graphics.Typeface
import android.graphics.Color

/** Explains Health Connect access when users open the permission rationale from system settings. */
class PermissionsRationaleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val message = TextView(this).apply {
            text = "BERGFORM liest nur die von dir freigegebenen Trainingsdaten, damit du ausgewählte Radtouren aus Samsung Health übernehmen kannst.\n\nEs werden keine Aktivitäten automatisch importiert. Du wählst jede Radtour einzeln aus. Die Daten werden ausschließlich lokal auf diesem Gerät gespeichert und nicht an einen Server übertragen. Die GPS-Route wird erst nach deiner gesonderten Freigabe für die ausgewählte Tour gelesen."
            textSize = 17f
            setTextColor(Color.rgb(23, 35, 31))
            setPadding(48, 64, 48, 48)
            gravity = Gravity.CENTER_VERTICAL
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        setContentView(message)
    }
}
