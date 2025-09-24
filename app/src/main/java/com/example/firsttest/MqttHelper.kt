package com.example.firsttest

import android.util.Log
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.UUID

class MqttHelper(
    serverUri: String,
    private val defaultTopic: String,
    clientId: String = "firsttest-" + UUID.randomUUID().toString().takeLast(8)
) {
    private val tag = "MQTT"
    private val client = MqttAsyncClient(serverUri, clientId, MemoryPersistence())

    private val options = MqttConnectOptions().apply {
        isAutomaticReconnect = true
        isCleanSession = true
        connectionTimeout = 10
        keepAliveInterval = 30
        // If your broker requires username/password:
        // userName = "USERNAME"
        // password = "PASSWORD".toCharArray()
    }

    fun connect(onReady: (() -> Unit)? = null) {
        if (client.isConnected) { onReady?.invoke(); return }
        client.connect(options, /* userContext = */ null, object : IMqttActionListener {
            override fun onSuccess(asyncActionToken: IMqttToken?) {
                Log.i(tag, "Connected to broker as ${client.clientId}")
                onReady?.invoke()
            }
            override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                Log.e(tag, "MQTT connect failed: ${exception?.message}", exception)
            }
        })
    }

    fun publish(payload: String, topic: String = defaultTopic, qos: Int = 1, retained: Boolean = false) {
        if (!client.isConnected) {
            Log.w(tag, "Publish skipped; not connected yet")
            return
        }
        val msg = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply {
            this.qos = qos
            isRetained = retained
        }
        client.publish(topic, msg)
    }

    fun close() {
        try { if (client.isConnected) client.disconnect() } catch (_: Throwable) {}
        try { client.close() } catch (_: Throwable) {}
    }
}
