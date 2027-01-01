package ir.joje.vpn2.core

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** Public IP + geolocation after VPN connects (through the tunnel). */
object IpGeo {
    data class Info(val ip: String, val country: String, val countryCode: String,
                    val city: String, val lat: Double, val lon: Double)

    /** Blocking; IO. Null = could not determine (honest, no fake location). */
    fun fetch(): Info? {
        for (url in listOf("https://ipapi.co/json/", "https://ipwho.is/")) {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("User-Agent", "JojeVPN2")
                if (c.responseCode != 200) continue
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                val ip = j.optString("ip"); if (ip.isEmpty()) continue
                return Info(ip,
                    j.optString("country_name", j.optString("country")),
                    j.optString("country_code", j.optString("country_code")),
                    j.optString("city"),
                    j.optDouble("latitude", Double.NaN), j.optDouble("longitude", Double.NaN))
            } catch (e: Exception) { /* try next */ }
        }
        return null
    }
}
