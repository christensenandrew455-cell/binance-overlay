package com.decisionoverlay.checker

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/** Wifi connected but no internet (live 2026-12-31 02:58-04:59 ET:
 * market=NONE for ~2h): Android keeps routing via dead wifi, so
 * bind the process to cellular until wifi validates again. Server
 * autonomy covers trading meanwhile; this restores the phone. */
internal object KalshiNetworkFallback {
    @Volatile private var boundCellular=false
    @Volatile private var requesting=false
    fun check(context:Context,log:(String)->Unit){
        runCatching{
            val cm=context.getSystemService(ConnectivityManager::class.java)?:return
            val active=cm.activeNetwork
            val caps=active?.let{cm.getNetworkCapabilities(it)}
            val wifiDead=caps!=null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val wifiGood=caps!=null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if(wifiGood&&boundCellular){
                cm.bindProcessToNetwork(null);boundCellular=false
                log("wifi validated again; back to wifi")
                return
            }
            if(!wifiDead||boundCellular||requesting)return
            requesting=true
            val request=NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.requestNetwork(request,object:ConnectivityManager.NetworkCallback(){
                override fun onAvailable(network:Network){
                    requesting=false
                    if(cm.bindProcessToNetwork(network)){
                        boundCellular=true
                        log("wifi has no internet; bound to mobile data")
                    }else log("mobile data available but bind failed")
                    runCatching{cm.unregisterNetworkCallback(this)}
                }
                override fun onUnavailable(){
                    requesting=false
                    log("wifi has no internet and no mobile data available")
                }
            },30_000)
        }
    }
    /** STOP: never leave the process bound to cellular. */
    fun release(context:Context){
        runCatching{
            if(boundCellular){
                context.getSystemService(ConnectivityManager::class.java)
                    ?.bindProcessToNetwork(null)
                boundCellular=false
            }
        }
    }
}
