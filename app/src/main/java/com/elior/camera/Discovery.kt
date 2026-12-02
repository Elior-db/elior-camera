package com.elior.camera

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * "Find my PC automatically": looks for ELIOR Studio (serve.py) on the phone's wifi network
 * by asking every address on it for /api/info. Takes a few seconds at most.
 * Must be called from a background thread.
 */
object Discovery {

    data class Found(val ip: String, val httpsPort: Int, val https: Boolean)

    /** "192.168.1." for the wifi network this phone is on, or null when there isn't one. */
    fun subnetBase(): String? {
        val nets = NetworkInterface.getNetworkInterfaces() ?: return null
        for (ni in nets.toList().sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }) {
            if (!ni.isUp || ni.isLoopback) continue
            for (a in ni.interfaceAddresses) {
                val ip = a.address
                if (ip is Inet4Address && ip.isSiteLocalAddress) {
                    val text = ip.hostAddress ?: continue
                    return text.substringBeforeLast('.') + "."
                }
            }
        }
        return null
    }

    fun find(base: String): Found? {
        val pool = Executors.newFixedThreadPool(48)
        return try {
            val tasks = (1..254).map { n -> Callable { probe(base + n) } }
            pool.invokeAny(tasks)
        } catch (_: Exception) {
            null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probe(ip: String): Found {
        val c = URL("http://$ip:8080/api/info").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 500
            c.readTimeout = 800
            if (c.responseCode != 200) throw IllegalStateException("not ELIOR")
            val json = JSONObject(c.inputStream.bufferedReader().readText())
            if (!json.has("httpsPort")) throw IllegalStateException("not ELIOR")
            return Found(ip, json.optInt("httpsPort", 8443), json.optBoolean("https", false))
        } finally {
            c.disconnect()
        }
    }
}
