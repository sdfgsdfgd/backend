package net.sdfgsdfg.dashboard

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import net.sdfgsdfg.data.model.OpsSummaryDto
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class FleetHomeTest {
    @Test
    fun homeDisplaysEnrolledHostsWithTheirActualRolesAndAddressAges() = runComposeUiTest {
        val summary = dashboardJson.decodeFromString<OpsSummaryDto>(
            """{"generated_at_ms":120000000,"repos":[],"fleet":{"observed_at_ms":120000000,
                "nodes":[{"id":"one","name":"North","ipv4":"192.0.2.10","primary":true,"online":true,
                "ip_since_ms":12000000,"ip_changed":true},{"id":"two","name":"South","ipv4":"198.51.100.9",
                "primary":false,"online":true,"ip_since_ms":116400000,"ip_changed":false}]}}"""
        )
        setContent { HomeTab(OpsLoadState.Ready(summary), 1100.dp) }
        listOf("Nodes", "North", "South", "Primary", "Standby", "192.0.2.10", "198.51.100.9",
            "IP changed 1d 6h ago", "IP first seen 1h ago").forEach { onNodeWithText(it).assertExists() }
    }

    @Test
    fun disconnectedDashboardRetainsTheLastHostAndMarksItsLightStale() = runComposeUiTest {
        val fleet = dashboardJson.decodeFromString<net.sdfgsdfg.data.model.FleetSnapshotDto>(
            """{"observed_at_ms":60000,"nodes":[{"id":"third","name":"New arrival","ipv4":"203.0.113.8",
            "primary":false,"online":true,"ip_since_ms":0,"ip_changed":false}]}"""
        )
        setContent { HomeTab(OpsLoadState.Failed("Connection closed", fleet), 600.dp) }
        onNodeWithText("New arrival").assertExists()
        onNodeWithContentDescription("Stale").assertExists()
        onNodeWithText("Last known · IP first seen 1m ago").assertExists()
    }
}
