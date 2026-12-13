package mx.xcv.bifrost

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * Builds SpeechRecognizers on the device's recognition services, best
 * first. The platform default on Samsung phones is Samsung's own
 * service, which fails sessions at random under rapid start/stop
 * cycling (instant ERROR_NO_MATCH, ERROR_TOO_MANY_REQUESTS). Google's
 * service is steadier, but any given service can also reject the
 * requested language outright (ERROR_LANGUAGE_NOT_SUPPORTED), so
 * callers walk down the chain of kinds on those errors instead of
 * trusting a single choice.
 */
object RecognizerFactory {

    enum class Kind { GOOGLE, ON_DEVICE, DEFAULT }

    /** Human-readable note of the last choice, for diagnostics. */
    @Volatile
    var lastChoice: String = "none yet"
        private set

    /** The kinds usable on this device, most reliable first. */
    fun availableKinds(context: Context): List<Kind> {
        val kinds = mutableListOf<Kind>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (googleComponent(context) != null) kinds.add(Kind.GOOGLE)
            try {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    kinds.add(Kind.ON_DEVICE)
                }
            } catch (e: Exception) {
                // treated as unavailable
            }
        }
        kinds.add(Kind.DEFAULT)
        return kinds
    }

    fun create(context: Context, kind: Kind): SpeechRecognizer {
        if (Build.VERSION.SDK_INT >= 31) {
            when (kind) {
                Kind.GOOGLE -> googleComponent(context)?.let { component ->
                    try {
                        val recognizer =
                            SpeechRecognizer.createSpeechRecognizer(context, component)
                        lastChoice = "google service ${component.flattenToShortString()}"
                        return recognizer
                    } catch (e: Exception) {
                        // fall through to the default
                    }
                }
                Kind.ON_DEVICE -> try {
                    val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    lastChoice = "on-device recognizer"
                    return recognizer
                } catch (e: Exception) {
                    // fall through to the default
                }
                Kind.DEFAULT -> Unit
            }
        }
        lastChoice = "platform default"
        return SpeechRecognizer.createSpeechRecognizer(context)
    }

    fun create(context: Context): SpeechRecognizer =
        create(context, availableKinds(context).first())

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
