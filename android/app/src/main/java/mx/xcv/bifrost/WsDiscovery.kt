package mx.xcv.bifrost

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.util.UUID

/**
 * WS-Discovery scan for ONVIF cameras (CAMERA-SPEC.md): a UDP
 * multicast Probe to 239.255.255.250:3702; cameras answer with
 * a ProbeMatches carrying their ONVIF service addresses. The
 * socket is bound to the Wi-Fi network so the probe does not
 * leave over mobile data, and a multicast lock is held while
 * listening (Android filters multicast reception otherwise).
 */
object WsDiscovery {

    data class Found(val host: String, val xaddr: String)

    fun scan(context: Context, timeoutMs: Long = 5_000): List<Found> {
        val appContext = context.applicationContext
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE)
            as WifiManager
        val lock = wifi.createMulticastLock("bifrost-discovery")
        lock.setReferenceCounted(false)
        lock.acquire()
        try {
            val socket = DatagramSocket()
            bindToWifi(appContext, socket)
            socket.soTimeout = 500
            val probe = probeMessage()
            val address = InetAddress.getByName("239.255.255.250")
            socket.send(
                DatagramPacket(probe, probe.size, address, 3702)
            )
            val found = LinkedHashMap<String, Found>()
            val deadline = System.currentTimeMillis() + timeoutMs
            val buffer = ByteArray(8192)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(
                        packet.data, packet.offset, packet.length,
                        Charsets.UTF_8
                    )
                    if (!text.contains("ProbeMatches")) continue
                    val xaddrs = Regex("<[^>]*XAddrs>([^<]+)</")
                        .find(text)?.groupValues?.get(1)
                        ?.trim()?.split(Regex("\\s+"))
                        ?: continue
                    for (xaddr in xaddrs) {
                        val host = try {
                            URI(xaddr).host
                        } catch (e: Exception) {
                            null
                        } ?: continue
                        found.putIfAbsent(host, Found(host, xaddr))
                    }
                } catch (e: java.net.SocketTimeoutException) {
                    // Keep listening until the deadline.
                }
            }
            socket.close()
            return found.values.toList()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private fun bindToWifi(context: Context, socket: DatagramSocket) {
        try {
            val cm = context.getSystemService(
                Context.CONNECTIVITY_SERVICE
            ) as ConnectivityManager
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_WIFI
                    )
                ) {
                    network.bindSocket(socket)
                    return
                }
            }
        } catch (e: Exception) {
            // Binding is a routing hint; the scan still runs.
        }
    }

    private fun probeMessage(): ByteArray {
        val id = "urn:uuid:${UUID.randomUUID()}"
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope" xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:wsd="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl">
<soap:Header><wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</wsa:Action><wsa:MessageID>$id</wsa:MessageID><wsa:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</wsa:To></soap:Header>
<soap:Body><wsd:Probe><wsd:Types>dn:NetworkVideoTransmitter</wsd:Types></wsd:Probe></soap:Body></soap:Envelope>"""
        return xml.toByteArray(Charsets.UTF_8)
    }
}
