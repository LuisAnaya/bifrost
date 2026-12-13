package mx.xcv.bifrost

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * Builds a SpeechRecognizer on the most reliable recognition service
 * the device offers. The platform default on Samsung phones is
 * Samsung's own service, which fails sessions at random under rapid
 * start/stop cycling (instant ERROR_NO_MATCH, ERROR_TOO_MANY_REQUESTS),
 * and that flakiness is what made the mic feel inconsistent.
 *
 * Preference order (API 31+ for the explicit paths):
 * 1. The Google app's recognition service.
 * 2. The system on-device recognizer.
 * 3. The platform default.
 */
object RecognizerFactory {

    /** Human-readable note of the last choice, for diagnostics. */
    @Volatile
    var lastChoice: String = "none yet"
        private set

    fun create(context: Context): SpeechRecognizer {
        if (Build.VERSION.SDK_INT >= 31) {
            googleComponent(context)?.let { component ->
                try {
                    val recognizer =
                        SpeechRecognizer.createSpeechRecognizer(context, component)
                    lastChoice = "google service ${component.flattenToShortString()}"
                    return recognizer
                } catch (e: Exception) {
                    // fall through to the next option
                }
            }
            try {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    lastChoice = "on-device recognizer"
                    return recognizer
                }
            } catch (e: Exception) {
                // fall through
            }
        }
        lastChoice = "platform default"
        return SpeechRecognizer.createSpeechRecognizer(context)
    }

    private fun googleComponent(context: Context): ComponentName? {
        val services = try {
            context.packageManager.queryIntentServices(
                Intent(RecognitionService.SERVICE_INTERFACE), 0
            )
        } catch (e: Exception) {
            return null
        }
        val google = services.firstOrNull {
            it.serviceInfo.packageName == "com.google.android.googlequicksearchbox"
        } ?: return null
        return ComponentName(google.serviceInfo.packageName, google.serviceInfo.name)
    }
}
