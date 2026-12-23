package com.lomo.data.share

import com.lomo.data.testing.DataFunSpec
import io.kotest.matchers.shouldBe
import java.net.InetAddress

class LanShareAddressPolicyTest : DataFunSpec() {
    init {
        test("private or loopback addresses may bind but a public address cannot") {
            for (host in listOf("127.0.0.1", "10.0.0.8", "172.20.1.9", "192.168.1.25", "fd00::24")) {
                val address = InetAddress.getByName(host)
                selectLanShareBindHostAddress(listOf(address)) shouldBe address.hostAddress
            }
            val public = listOf("8.8.8.8", "54.85.12.3", "2001:4860:4860::8888").map(InetAddress::getByName)
            selectLanShareBindHostAddress(public) shouldBe null
            val mixed = listOf("fd00::25", "192.168.1.26").map(InetAddress::getByName)
            selectLanShareBindHostAddress(mixed) shouldBe "192.168.1.26"
        }

        test("Wi-Fi takes priority over Ethernet and hotspot, with the active Wi-Fi first") {
            val wifi = LanShareNetworkProbe(
                networkKey = "wifi",
                bindHost = "192.168.1.22",
                isActiveNetwork = false,
                hasWifiTransport = true,
                hasEthernetTransport = false,
                hasLocalNetworkCapability = false,
            )
            val cellular = wifi.copy(networkKey = "cellular", isActiveNetwork = true, hasWifiTransport = false)
            val networks = listOf(
                cellular,
                cellular.copy(networkKey = "hotspot", bindHost = "192.168.43.1", hasLocalNetworkCapability = true),
                wifi.copy(networkKey = "public", bindHost = null),
                cellular.copy(networkKey = "ethernet", bindHost = "10.0.0.3", hasEthernetTransport = true),
                wifi,
                wifi.copy(networkKey = "active", bindHost = "10.0.0.8", isActiveNetwork = true),
            )
            val choices = selectLanShareEligibleNetworkSnapshots(networks)
            choices.map { it.networkKey to it.bindHost } shouldBe listOf(
                "active" to "10.0.0.8",
                "wifi" to "192.168.1.22",
                "ethernet" to "10.0.0.3",
                "hotspot" to "192.168.43.1",
            )
        }

        test("interface fallback prefers the hotspot and excludes cellular, virtual and down interfaces") {
            val wifi = LanShareInterfaceProbe(
                name = "wlan0",
                addresses = listOf(InetAddress.getByName("192.168.1.7")),
                isUp = true,
                isLoopback = false,
                isVirtual = false,
                isPointToPoint = false,
            )
            val interfaces = listOf(
                wifi.copy(name = "rmnet_data0", addresses = listOf(InetAddress.getByName("10.6.2.18"))),
                wifi.copy(name = "ap2", isVirtual = true),
                wifi.copy(name = "ap1", isUp = false),
                wifi,
                wifi.copy(name = "ap0", addresses = listOf(InetAddress.getByName("192.168.43.1"))),
            )
            selectLanShareEligibleInterfaceFallbackSnapshots(interfaces).map { it.networkKey to it.bindHost } shouldBe
                listOf("if:ap0" to "192.168.43.1", "if:wlan0" to "192.168.1.7")
        }

        test("merge eligible snapshots drops interface fallbacks duplicating a network probe bind host") {
            val networkSnapshots =
                listOf(
                    LanShareActiveNetworkSnapshot(networkKey = "wifi", bindHost = "192.168.1.7"),
                )
            val interfaceSnapshots =
                listOf(
                    LanShareActiveNetworkSnapshot(networkKey = "if:wlan0", bindHost = "192.168.1.7"),
                )

            val merged = mergeLanShareEligibleSnapshots(networkSnapshots, interfaceSnapshots)

            merged shouldBe
                listOf(
                    LanShareActiveNetworkSnapshot(networkKey = "wifi", bindHost = "192.168.1.7"),
                )
        }

        test("merge eligible snapshots keeps both wifi probe and hotspot interface fallback when bind hosts differ") {
            val hotspotNetwork = io.mockk.mockk<android.net.Network>()
            val networkSnapshots =
                listOf(
                    LanShareActiveNetworkSnapshot(
                        networkKey = "wifi",
                        bindHost = "192.168.1.7",
                        network = hotspotNetwork,
                    ),
                )
            val interfaceSnapshots =
                listOf(
                    LanShareActiveNetworkSnapshot(networkKey = "if:ap0", bindHost = "192.168.43.1"),
                )

            val merged = mergeLanShareEligibleSnapshots(networkSnapshots, interfaceSnapshots)

            merged shouldBe
                listOf(
                    LanShareActiveNetworkSnapshot(
                        networkKey = "wifi",
                        bindHost = "192.168.1.7",
                        network = hotspotNetwork,
                    ),
                    LanShareActiveNetworkSnapshot(networkKey = "if:ap0", bindHost = "192.168.43.1"),
                )
        }
    }
}
