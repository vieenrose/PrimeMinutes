package studio.primeminutes.core.models

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

/** An unmetered network with internet, and the user's consent to any network. */
internal fun wifiWithConsent(context: Context) {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val caps = ShadowNetworkCapabilities.newInstance()
    shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    ModelPrefetch.setConsent(context, DownloadPlan.Consent.ANY_NETWORK)
    check(ModelPrefetch.mayDownload(context))
}
