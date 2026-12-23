package com.lomo.data.share

import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.DiscoveredDevice
import io.kotest.matchers.shouldBe

class LanShareDiscoveredDeviceDedupeTest : DataFunSpec() {
    init {
        test("same device id at a fresh endpoint replaces the stale endpoint") {
            val stale = device(deviceId = PEER_A_DEVICE_ID, name = "Pixel", host = "192.168.1.20")
            val fresh = device(deviceId = PEER_A_DEVICE_ID, name = "Pixel", host = "192.168.1.21")

            mergeLanShareDiscoveredDevices(existing = listOf(stale), incoming = listOf(fresh)) shouldBe listOf(fresh)
        }

        test("same display name with different device ids keeps both peers") {
            val first = device(deviceId = PEER_A_DEVICE_ID, name = "Pixel", host = "192.168.1.20")
            val second = device(deviceId = PEER_B_DEVICE_ID, name = "Pixel", host = "192.168.1.21")

            mergeLanShareDiscoveredDevices(existing = listOf(first), incoming = listOf(second)) shouldBe
                listOf(first, second)
        }
    }
}

private fun device(deviceId: String, name: String, host: String): DiscoveredDevice = DiscoveredDevice(
    deviceId = deviceId,
    name = name,
    host = host,
    port = TEST_PORT,
)

private const val PEER_A_DEVICE_ID = "1111111111111111111111111111111111111111111111111111111111111111"
private const val PEER_B_DEVICE_ID = "2222222222222222222222222222222222222222222222222222222222222222"
private const val TEST_PORT = 53317
