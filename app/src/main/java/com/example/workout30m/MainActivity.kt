package com.example.workout30m

import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import com.example.workout30m.data.HealthPermissions
import com.example.workout30m.data.Slot30MinMetric
import com.example.workout30m.data.Workout30MinAggregator
import com.github.mikephil.charting.charts.BarChart
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.BarData
import com.github.mikephil.charting.data.BarDataSet
import com.github.mikephil.charting.data.BarEntry
import com.github.mikephil.charting.formatter.IndexAxisValueFormatter
import java.time.Instant
import java.time.temporal.ChronoUnit

enum class MetricTab(val title: String, val unit: String) {
    STEPS("걸음 수", "보"),
    DISTANCE("거리", "m"),
    CALORIES("칼로리", "kcal"),
    DURATION("운동시간", "분")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val client = HealthConnectClient.getOrCreate(this)
        val aggregator = Workout30MinAggregator(client)

        setContent {
            MaterialTheme {
                var selectedTab by remember { mutableStateOf(MetricTab.STEPS) }
                var slots by remember { mutableStateOf<List<Slot30MinMetric>>(emptyList()) }
                var statusText by remember { mutableStateOf("권한 확인 중...") }

                val permissionLauncher = rememberLauncherForActivityResult(
                    PermissionController.createRequestPermissionResultContract()
                ) { granted ->
                    if (granted.containsAll(HealthPermissions.REQUIRED)) {
                        statusText = "30분 단위 데이터 집계 완료"
                    } else {
                        statusText = "헬스 커넥트 권한이 필요합니다"
                    }
                }

                LaunchedEffect(statusText) {
                    val granted = client.permissionController.getGrantedPermissions()
                    if (!granted.containsAll(HealthPermissions.REQUIRED)) {
                        permissionLauncher.launch(HealthPermissions.REQUIRED)
                    } else {
                        val end = Instant.now()
                        val start = end.minus(24, ChronoUnit.HOURS)
                        slots = aggregator.aggregateRange(start, end)
                        statusText = "최근 24시간 (30분 단위 ${slots.size}개 구간)"
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "30분 단위 운동 트래커",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodyMedium
                    )

                    ScrollableTabRow(selectedTabIndex = selectedTab.ordinal) {
                        MetricTab.entries.forEach { tab ->
                            Tab(
                                selected = selectedTab == tab,
                                onClick = { selectedTab = tab },
                                text = { Text(tab.title) }
                            )
                        }
                    }

                    Slot30MinBarChart(
                        slots = slots,
                        metric = selectedTab,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun Slot30MinBarChart(
    slots: List<Slot30MinMetric>,
    metric: MetricTab,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            BarChart(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                description.isEnabled = false
                setFitBars(true)
                xAxis.position = XAxis.XAxisPosition.BOTTOM
                xAxis.granularity = 1f
                xAxis.isGranularityEnabled = true
                axisRight.isEnabled = false
            }
        },
        update = { chart ->
            val entries = slots.mapIndexed { idx, item ->
                val value = when (metric) {
                    MetricTab.STEPS -> item.steps.toFloat()
                    MetricTab.DISTANCE -> item.distanceMeters.toFloat()
                    MetricTab.CALORIES -> item.activeCaloriesKcal.toFloat()
                    MetricTab.DURATION -> item.activeMinutes.toFloat()
                }
                BarEntry(idx.toFloat(), value)
            }
            val dataSet = BarDataSet(entries, "${metric.title} (${metric.unit})")
            chart.xAxis.valueFormatter = IndexAxisValueFormatter(slots.map { it.label })
            chart.data = BarData(dataSet).apply { barWidth = 0.7f }
            chart.invalidate()
        }
    )
}
