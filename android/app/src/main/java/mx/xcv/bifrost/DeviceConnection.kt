package mx.xcv.bifrost

import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.security.PrivateKey
import java.security.cert.Certificate

/** One ADB connection to one target device, presenting the shared identity. */
class DeviceConnection(private val name: String) : AbsAdbConnectionManager() {

    init {
        setApi(Build.VERSION.SDK_INT)
    }

    override fun getPrivateKey(): PrivateKey = AdbIdentity.privateKey()

    override fun getCertificate(): Certificate = AdbIdentity.certificate()

    override fun getDeviceName(): String = name
}
