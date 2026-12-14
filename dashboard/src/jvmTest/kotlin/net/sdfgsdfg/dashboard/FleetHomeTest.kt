package net.sdfgsdfg.dashboard

import androidx.compose.runtime.mutableStateOf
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
    fun primaryBadgeTracksLeaseAndReassignmentByNodeId() = runComposeUiTest {
        val current = mutableStateOf(dashboardJson.decodeFromString<OpsSummaryDto>(
            """{"generated_at_ms":1000,"repos":[],"fleet":{"observed_at_ms":1000,"primary_until_ms":2000,"nodes":[
                {"id":"one","name":"East","ipv4":"192.0.2.1","primary":true,"online":true,"ip_since_ms":0,"ip_changed":false},
                {"id":"two","name":"West","ipv4":"192.0.2.2","primary":false,"online":false,"ip_since_ms":0,"ip_changed":false}]}}"""
        ))
        val pong = mutableStateOf(1000L)
        setContent { HomeTab(OpsLoadState.Ready(current.value), 1100.dp, lastPongAtMs = pong.value) }
        onNodeWithText("Primary").assertExists()
        onNodeWithText("Offline").assertExists()
        onNodeWithText("Standby").assertDoesNotExist()
        runOnIdle { pong.value = 2000L }
        onNodeWithText("Last primary").assertExists()
        onNodeWithText("Primary").assertDoesNotExist()
        runOnIdle {
            val fleet = requireNotNull(current.value.fleet)
            current.value = current.value.copy(fleet = fleet.copy(
                observedAtMs = 2000L, primaryUntilMs = 5000L,
                nodes = fleet.nodes.map { it.copy(primary = it.id == "two", online = true) },
            ))
        }
        onNodeWithText("Primary").assertExists()
        onNodeWithText("Standby").assertExists()
        onNodeWithText("Last primary").assertDoesNotExist()
    }

    @Test
    fun homeDisplaysEnrolledHostsWithTheirActualRolesAndAddressAges() = runComposeUiTest {
        val summary = dashboardJson.decodeFromString<OpsSummaryDto>(
            """{"generated_at_ms":120000000,"repos":[],"fleet":{"observed_at_ms":120000000,
                "nodes":[{"id":"one","name":"North","ipv4":"192.0.2.10","primary":true,"online":true,
                "ip_since_ms":12000000,"ip_changed":true,"last_seen_ms":119987000},{"id":"two","name":"South","ipv4":"198.51.100.9",
                "primary":false,"online":true,"ip_since_ms":116400000,"ip_changed":false,"last_seen_ms":119998000}]}}"""
        )
        setContent { HomeTab(OpsLoadState.Ready(summary), 1100.dp) }
        listOf("Nodes", "North", "South", "Primary", "Standby", "192.0.2.10", "198.51.100.9",
            "[ IP: 1d 6h ago  |  Online 13s ago ]", "[ IP: 1h ago  |  Online 2s ago ]").forEach { onNodeWithText(it).assertExists() }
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
        onNodeWithText("Nodes · Last known").assertExists()
        onNodeWithText("[ IP: 1m ago  |  Online — ]").assertExists()
    }

    @Test
    fun addressAgeAdvancesWithServerTimeAndKeepsItsLastObservationWhenStale() = runComposeUiTest {
        val summary = dashboardJson.decodeFromString<OpsSummaryDto>(
            """{"generated_at_ms":3540000,"repos":[],"fleet":{"observed_at_ms":3540000,"nodes":[
                {"id":"one","name":"North","ipv4":"192.0.2.10","primary":true,"online":true,
                 "ip_since_ms":0,"ip_changed":true,"last_seen_ms":3540000}]}}"""
        )
        val current = mutableStateOf(summary)
        val lastPongAtMs = mutableStateOf<Long?>(null)
        setContent { HomeTab(OpsLoadState.Ready(current.value), 1100.dp, lastPongAtMs = lastPongAtMs.value) }
        onNodeWithText("[ IP: 59m ago  |  Online 0s ago ]").assertExists()
        runOnIdle { current.value = summary.copy(generatedAtMs = 3_600_000) }
        onNodeWithText("[ IP: 1h ago  |  Online 1m ago ]").assertExists()
        runOnIdle { lastPongAtMs.value = 7_200_000 }
        onNodeWithText("[ IP: 2h ago  |  Online 1h 1min ago ]").assertExists()
        runOnIdle { current.value = current.value.copy(fleet = requireNotNull(summary.fleet).copy(stale = true)) }
        onNodeWithText("Nodes · Last known").assertExists()
        onNodeWithText("[ IP: 59m ago  |  Online 0s ago ]").assertExists()
    }
}
