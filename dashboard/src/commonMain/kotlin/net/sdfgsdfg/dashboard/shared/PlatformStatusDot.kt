package net.sdfgsdfg.dashboard

import androidx.compose.runtime.Composable
import net.sdfgsdfg.data.model.OpsStatusDto

@Composable
internal expect fun PlatformStatusDot(status: OpsStatusDto, ciRunning: Boolean)
