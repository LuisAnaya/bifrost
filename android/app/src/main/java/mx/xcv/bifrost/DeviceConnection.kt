package mx.xcv.bifrost

import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.security.PrivateKey
import java.security.cert.Certificate

/** One ADB connection to one target device, presenting the shared identity. */
class DeviceConnection(private val name: String) : AbsAdbConnectionManager() {

    init {
        setApi(Build.VERSION.SDK_INT)
        // The library default waits forever (Long.MAX_VALUE) for a
        // connection to establish; a powered-off host blocks the
        // caller indefinitely, which froze the whole bridge. Six
        // seconds is generous on a LAN. Connections additionally
        // runs every connect under its own deadline as a backstop.
        setTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
    }

    override fun getPrivateKey(): PrivateKey = AdbIdentity.privateKey()

    override fun getCertificate(): Certificate = AdbIdentity.certificate()

    override fun getDeviceName(): String = name
}
