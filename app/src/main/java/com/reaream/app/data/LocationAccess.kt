package com.reaream.app.data

import android.location.LocationManager
import android.os.Build

/** What the granted location permissions allow. */
enum class LocationAccess { PRECISE, APPROXIMATE, DENIED }

fun locationAccess(fineGranted: Boolean, coarseGranted: Boolean): LocationAccess = when {
    fineGranted -> LocationAccess.PRECISE
    coarseGranted -> LocationAccess.APPROXIMATE
    else -> LocationAccess.DENIED
}

/** Providers to listen to. GPS throws without the precise permission, so approximate access uses the network instead. */
internal fun locationProvidersFor(access: LocationAccess, sdkInt: Int): List<String> = buildList {
    when (access) {
        LocationAccess.PRECISE -> add(LocationManager.GPS_PROVIDER)
        LocationAccess.APPROXIMATE -> add(LocationManager.NETWORK_PROVIDER)
        LocationAccess.DENIED -> return@buildList
    }
    if (sdkInt >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
}
