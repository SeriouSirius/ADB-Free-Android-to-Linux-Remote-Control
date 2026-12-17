package com.androidlinuxremote.agent.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log

/**
 * Advertises the Android Remote Agent on LAN via standard `NsdManager` (`_androidremote._tcp.`)
 * so the Linux desktop client discovers it automatically without typing an IP address.
 */
class MdnsAdvertiser(context: Context) {

    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun start(port: Int, tlsEnabled: Boolean, certFingerprintPrefix: String?) {
        stop()

        val deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "AndroidRemote-$deviceLabel"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("device", deviceLabel)
            setAttribute("tls", if (tlsEnabled) "1" else "0")
            setAttribute("ver", "1")
            if (!certFingerprintPrefix.isNullOrEmpty()) {
                setAttribute("fp", certFingerprintPrefix)
            }
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered: ${info.serviceName} (${info.serviceType}) port=$port")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed (errorCode=$errorCode)")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "mDNS unregistered: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS unregistration failed (errorCode=$errorCode)")
            }
        }

        registrationListener = listener
        runCatching {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "Failed to start mDNS advertisement", it)
            registrationListener = null
        }
    }

    fun stop() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { nsdManager.unregisterService(listener) }
            .onFailure { Log.w(TAG, "Failed to unregister mDNS service", it) }
    }

    companion object {
        private const val TAG = "MdnsAdvertiser"
        const val SERVICE_TYPE = "_androidremote._tcp."
    }
}
