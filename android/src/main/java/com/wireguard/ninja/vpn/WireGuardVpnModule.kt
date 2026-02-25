package com.wireguard.ninja.vpn

import com.facebook.react.bridge.*
import com.wireguard.android.backend.GoBackend
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import com.wireguard.android.backend.Tunnel
import java.net.InetAddress
import com.wireguard.config.InetNetwork
import com.wireguard.crypto.Key
import android.content.Intent 
import android.net.VpnService 
import android.app.Activity

class WireGuardVpnModule(reactContext: ReactApplicationContext) : ReactContextBaseJavaModule(reactContext), ActivityEventListener {
    private var backend: GoBackend? = null
    private var tunnel: Tunnel? = null
    private var config: Config? = null
    private var pendingPreparePromise: Promise? = null
    
    companion object {
        const val VPN_PERMISSION_REQUEST_CODE = 1001
    }
    
    init {
        reactContext.addActivityEventListener(this)
    }
    
    override fun getName() = "WireGuardVpnModule"

    // FIX 1: Removed nullable Activity to match interface
    override fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == VPN_PERMISSION_REQUEST_CODE) {
            pendingPreparePromise?.let { promise ->
                if (resultCode == Activity.RESULT_OK) {
                    promise.resolve(true)
                } else {
                    promise.resolve(false)
                }
                pendingPreparePromise = null
            }
        }
    }

    override fun onNewIntent(intent: Intent) {}

    @ReactMethod
    fun initialize(promise: Promise) {
        try {
            backend = GoBackend(reactApplicationContext)
            promise.resolve(null)
        } catch (e: Exception) {
            promise.reject("INIT_ERROR", "Failed to initialize WireGuard: ${e.message}")
        }
    }

    @ReactMethod
    fun prepare(promise: Promise) {
        val intent: Intent? = VpnService.prepare(reactApplicationContext)
        if (intent != null) {
            val activity = currentActivity
            if (activity != null) {
                pendingPreparePromise = promise
                activity.startActivityForResult(intent, VPN_PERMISSION_REQUEST_CODE)
            } else {
                promise.reject("ACTIVITY_ERROR", "Activity not found")
            }
        } else {
            promise.resolve(true)
        }
    }

    @ReactMethod
    fun connect(configMap: ReadableMap, promise: Promise) {
        try {
            if (backend == null) {
                backend = GoBackend(reactApplicationContext)
            }
            
            val interfaceBuilder = Interface.Builder()
            
            val privateKey = configMap.getString("privateKey") ?: throw Exception("Private key is required")
            interfaceBuilder.parsePrivateKey(privateKey)
            
            val allowedIPs = configMap.getArray("allowedIPs") ?: throw Exception("allowedIPs array is required")
            for (i in 0 until allowedIPs.size()) {
                allowedIPs.getString(i)?.let {
                    interfaceBuilder.addAddress(InetNetwork.parse(it))
                }
            }

            // --- FIXED DNS LOGIC ---
            if (configMap.hasKey("dns")) {
                val dnsValue = configMap.getDynamic("dns")
                // FIX 2: Use .type instead of .getType()
                when (dnsValue.type) {
                    ReadableType.Array -> {
                        val dnsArray = dnsValue.asArray()
                        // FIX 3: Safe handling of dnsArray size and strings
                        for (i in 0 until (dnsArray?.size() ?: 0)) {
                            dnsArray?.getString(i)?.let { 
                                interfaceBuilder.addDnsServer(InetAddress.getByName(it)) 
                            }
                        }
                    }
                    ReadableType.String -> {
                        interfaceBuilder.addDnsServer(InetAddress.getByName(dnsValue.asString()))
                    }
                    else -> {
                        interfaceBuilder.addDnsServer(InetAddress.getByName("1.1.1.1"))
                    }
                }
            } else {
                interfaceBuilder.addDnsServer(InetAddress.getByName("1.1.1.1"))
                interfaceBuilder.addDnsServer(InetAddress.getByName("8.8.8.8"))
            }

            if (configMap.hasKey("mtu")) {
                interfaceBuilder.setMtu(configMap.getInt("mtu"))
            }

            val peerBuilder = Peer.Builder()
            val publicKey = configMap.getString("publicKey") ?: throw Exception("Public key is required")
            peerBuilder.parsePublicKey(publicKey)
            
            if (configMap.hasKey("presharedKey")) {
                configMap.getString("presharedKey")?.let {
                    peerBuilder.setPreSharedKey(Key.fromBase64(it))
                }
            }
            
            val serverAddress = configMap.getString("serverAddress") ?: throw Exception("Server address is required")
            val serverPort = configMap.getInt("serverPort")
            peerBuilder.parseEndpoint("$serverAddress:$serverPort")

            val peerAllowedIPs = configMap.getArray("peerAllowedIPs")
            if (peerAllowedIPs != null) {
                for (i in 0 until peerAllowedIPs.size()) {
                    peerAllowedIPs.getString(i)?.let {
                        peerBuilder.addAllowedIp(InetNetwork.parse(it))
                    }
                }
            } else {
                peerBuilder.addAllowedIp(InetNetwork.parse("0.0.0.0/0"))
                peerBuilder.addAllowedIp(InetNetwork.parse("::/0"))
            }

            if (configMap.hasKey("persistentKeepalive")) {
                peerBuilder.setPersistentKeepalive(configMap.getInt("persistentKeepalive"))
            }

            val configBuilder = Config.Builder()
            configBuilder.setInterface(interfaceBuilder.build())
            configBuilder.addPeer(peerBuilder.build())

            this.config = configBuilder.build()

            this.tunnel = object : Tunnel {
                override fun getName(): String = "NinjaVPN"
                override fun onStateChange(newState: Tunnel.State) {
                    // State logging
                }
            }

            backend?.setState(tunnel!!, Tunnel.State.UP, this.config!!)
            promise.resolve(null)

        } catch (e: Exception) {
            promise.reject("CONNECT_ERROR", e.message)
        }
    }

    @ReactMethod
    fun disconnect(promise: Promise) {
        try {
            val t = tunnel
            val b = backend
            val c = config
            if (t != null && b != null && c != null) {
                b.setState(t, Tunnel.State.DOWN, c)
                promise.resolve(null)
            } else {
                promise.reject("DISCONNECT_ERROR", "Tunnel not initialized")
            }
        } catch (e: Exception) {
            promise.reject("DISCONNECT_ERROR", e.message)
        }
    }

    @ReactMethod
    fun getStatus(promise: Promise) {
        val state = if (tunnel != null && backend != null) backend?.getState(tunnel!!) else Tunnel.State.DOWN
        val status = Arguments.createMap().apply {
            putBoolean("isConnected", state == Tunnel.State.UP)
            putString("tunnelState", state?.name ?: "UNKNOWN")
        }
        promise.resolve(status)
    }

    @ReactMethod
    fun isSupported(promise: Promise) = promise.resolve(true)
}