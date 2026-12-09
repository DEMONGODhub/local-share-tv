package com.localshare.tv

/** "5 GHz · 433 Mbps link" for the Wi-Fi this TV is on; empty on ethernet or when Android gives no answer. */
@Suppress("DEPRECATION")
fun wifiBand(ctx: android.content.Context): String = try {
    val wi = (ctx.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo
    val f = wi?.frequency ?: 0
    val band = when { f <= 0 -> ""; f in 2400..2500 -> "2.4 GHz"; f in 4900..5900 -> "5 GHz"; f >= 5925 -> "6 GHz"; else -> "$f MHz" }
    if (band.isEmpty()) "" else band + (if (wi.linkSpeed > 0) " · ${wi.linkSpeed} Mbps link" else "")
} catch (e: Exception) { "" }
