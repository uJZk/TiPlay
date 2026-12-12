package com.shilapi.xcertplay.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException

/** Finds an internet route without changing the process-wide network used by CarPlay. */
internal object InternetNetworkSelector {
    fun select(connectivity: ConnectivityManager): Network? {
        return selectCandidate(connectivity.activeNetwork, connectivity.allNetworks.asList()) { network ->
            connectivity.getNetworkCapabilities(network)?.let(::isValidatedInternet) == true
        }
    }

    internal fun <T> selectCandidate(active: T?, networks: List<T>, usable: (T) -> Boolean): T? {
        if (active != null && usable(active)) return active
        return networks.firstOrNull { it != active && usable(it) }
    }

    /** Use the selected network per connection; never change the process-wide CarPlay route. */
    fun require(context: Context): Network {
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: throw IOException("Internet network unavailable")
        return select(manager) ?: throw IOException("Internet network unavailable")
    }

    fun isValidatedInternet(capabilities: NetworkCapabilities): Boolean =
        isValidatedInternet(
            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )

    internal fun isValidatedInternet(hasInternet: Boolean, validated: Boolean): Boolean =
        hasInternet && validated
}
