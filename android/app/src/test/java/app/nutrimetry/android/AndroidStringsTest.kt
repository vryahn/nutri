package app.nutrimetry.android

import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidStringsTest {
    @Test fun accountAndGoalMessagesFollowSelectedLanguage() {
        val messages = mapOf(
            "Se descartarán estos cambios locales y sus dependencias" to
                "These local changes and their dependencies will be discarded",
            "Sincronización" to "Sync",
            "Vuelve a iniciar sesión para sincronizar." to "Sign in again to sync.",
            "Revisa el plan maestro antes de cambiar las metas." to "Review the master plan before changing targets.",
            "Define tu semana, tus nutrientes y las fechas especiales. Revisa el resumen antes de guardar." to
                "Set up your week, nutrients, and date overrides. Review the summary before saving.",
            "Seleccionado" to "Selected",
            "Sin seleccionar" to "Not selected",
            "Tipo de día" to "Day type",
            "Pausar reglas hasta" to "Pause rules until",
        )
        val previous = nutriLanguage
        try {
            nutriLanguage = "en"
            for ((spanish, english) in messages) {
                assertEquals(spanish, english, tr(spanish))
            }
            nutriLanguage = "es"
            for (spanish in messages.keys) {
                assertEquals(spanish, tr(spanish))
            }
        } finally {
            nutriLanguage = previous
        }
    }
}
