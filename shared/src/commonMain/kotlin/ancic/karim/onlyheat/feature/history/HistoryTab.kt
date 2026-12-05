package ancic.karim.onlyheat.feature.history

import ancic.karim.onlyheat.data.Point
import ancic.karim.onlyheat.data.Room
import ancic.karim.onlyheat.data.Stored
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.data.fmt1
import ancic.karim.onlyheat.data.nowSeconds
import ancic.karim.onlyheat.data.outside
import ancic.karim.onlyheat.res.*
import ancic.karim.onlyheat.ui.ChartIcon
import ancic.karim.onlyheat.ui.Message
import ancic.karim.onlyheat.ui.PressCard
import ancic.karim.onlyheat.ui.SubScreen
import ancic.karim.onlyheat.ui.cappedPadding
import ancic.karim.onlyheat.ui.fadeThrough
import ancic.karim.onlyheat.ui.roomColors
import ancic.karim.onlyheat.ui.shared
import ancic.karim.onlyheat.ui.springIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** How far back the History tab looks. The day comes from the server, longer spans from the local [history]. */
private enum class Period(val seconds: Long, val bucket: Long, val label: StringResource) {
    Day(24 * 3600L, 0, Res.string.range_day),
    Week(7 * 24 * 3600L, 30 * 60L, Res.string.range_week), // 30-min averages: ~340 points
    Month(30 * 24 * 3600L, 2 * 3600L, Res.string.range_month), // 2-h averages: ~360 points
}

/** All rooms over the last day (from /getSmartRoomLogsLast24h), week or month (stored on this device). */
@Composable
internal fun HistoryTab(
    model: HistoryViewModel,
    rooms: List<Room>?, // from the home poll, so week/month work even when the day call fails
    roomsError: String?, // that poll failed before any rooms came: shown instead of loading forever
    onRetryRooms: () -> Unit,
    onRoom: (String) -> Unit,
) {
    val days = model.days
    val error = model.error
    var attempt by remember { mutableIntStateOf(0) }
    var period by rememberSaveable { mutableStateOf(Period.Day) }
    // Another period's readings (kept since the last visit) count as not loaded yet, never as this one's.
    val stored = model.stored?.takeIf { it.seconds == period.seconds }
    LaunchedEffect(attempt) { model.loadDay() } // refreshes on every visit; the last day shows meanwhile
    val ids = rooms?.map { it.id } // stable across polls, unlike the list itself
    LaunchedEffect(period, ids) {
        if (ids != null && period != Period.Day) model.loadStored(ids, period.seconds, period.bucket)
    }

    SubScreen(stringResource(Res.string.history), onBack = null) { pad ->
        if (rooms == null && roomsError != null) { Message(roomsError, Modifier.padding(pad).fillMaxSize(), onRetry = onRetryRooms); return@SubScreen }
        if (rooms == null) { Box(Modifier.padding(pad).fillMaxSize(), Alignment.Center) { LoadingIndicator(Modifier.size(64.dp)) }; return@SubScreen }
        val dayFailed = period == Period.Day && days == null && error != null
        val rows = rooms.map { r ->
            r to if (period == Period.Day) days?.find { it.roomId == r.id }?.points.orEmpty().takeIf { days != null }
            else stored?.rooms?.get(r.id)
        }
        val forecasts = if (period == Period.Day) days.orEmpty().associate { it.roomId to it.forecast } else emptyMap()
        val outside = if (period == Period.Day) days.orEmpty().flatMap { it.points }.outside() else stored?.outside.orEmpty()
        val outsideAhead = if (period == Period.Day) days.orEmpty().flatMap { it.forecast }.outside() else emptyList()
        val hasOutside = outside.isNotEmpty() || outsideAhead.isNotEmpty()
        // One scale so rooms compare at a glance.
        val shared = yRangeOf(rows.flatMap { it.second.orEmpty() } + forecasts.values.flatten())
        // Under 2 days saved, the week/month view would only repeat the 24 h tab: say so instead.
        // The oldest reading doesn't depend on the period and only moves back, so an earlier read saying "enough"
        // still holds: switching tabs then shows the cards right away. "Not enough" may be out of date, so that
        // waits for this period's read, and the cards never flash before the message.
        fun enough(s: Stored?) = s?.since?.let { nowSeconds() - it >= 2 * 24 * 3600L } == true
        val since = model.stored?.since
        val nothingSaved = period != Period.Day && stored != null && !enough(stored)
        val unknown = period != Period.Day && stored == null && !enough(model.stored) // local read, usually a few ms
        BoxWithConstraints(Modifier.padding(pad).fillMaxSize()) { LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 420.dp),
            contentPadding = cappedPadding(1200.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            val span: (LazyGridItemSpanScope.() -> GridItemSpan) = { GridItemSpan(maxLineSpan) }
            item(span = span) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        Period.entries.forEach { p ->
                            SegmentedButton(
                                period == p, { period = p }, SegmentedButtonDefaults.itemShape(p.ordinal, Period.entries.size),
                            ) { Text(stringResource(p.label)) }
                        }
                    }
                    if (!dayFailed && !nothingSaved && !unknown) Legend(
                        predicted = outsideAhead.isNotEmpty() || forecasts.values.any { it.isNotEmpty() },
                        outside = hasOutside,
                    )
                    // The refresh failed but the last day is still shown: say it may be out of date.
                    if (period == Period.Day && days != null) error?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (period != Period.Day && !nothingSaved && !unknown) since?.let {
                        Text(
                            stringResource(Res.string.stored_since, dayMonth(it)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (dayFailed) item(span = span) { Message(error, Modifier.fillMaxWidth().padding(top = 48.dp)) { attempt++ } }
            else if (nothingSaved) item(span = span) {
                Message(stringResource(Res.string.no_history), Modifier.fillMaxWidth().padding(top = 48.dp), ChartIcon, onRetry = null)
            }
            else if (unknown) item(span = span) {
                Box(Modifier.fillMaxWidth().padding(top = 48.dp), Alignment.Center) { LoadingIndicator(Modifier.size(64.dp)) }
            }
            else itemsIndexed(rows, key = { _, it -> it.first.id }) { i, (room, points) ->
                val (container, ink) = roomColors(room.id)
                PressCard(
                    { onRoom(room.id) }, Modifier.springIn(i).fillMaxWidth().shared("room-${room.id}"),
                    colors = CardDefaults.cardColors(containerColor = container, contentColor = ink),
                ) {
                    Column(Modifier.padding(20.dp)) {
                        Text(room.name, style = MaterialTheme.typography.titleMediumEmphasized)
                        // The chart's data rides in the state, so the outgoing period fades out with its own readings.
                        val chart = CardChart(period, points, forecasts[room.id].orEmpty(), outside, outsideAhead, shared)
                        AnimatedContent(
                            chart, contentKey = { it.period to (it.points == null) }, transitionSpec = { fadeThrough() },
                        ) { c -> CardChartBody(c) }
                    }
                }
            }
        } }
    }
}

private class CardChart(
    val period: Period, val points: List<Point>?, val forecast: List<Point>,
    val outside: List<Point>, val outsideAhead: List<Point>, val range: ClosedFloatingPointRange<Double>?,
) { val hasOutside get() = outside.isNotEmpty() || outsideAhead.isNotEmpty() }

@Composable
private fun CardChartBody(c: CardChart) {
    val points = c.points
    if (points == null) Box(Modifier.fillMaxWidth().height(180.dp), Alignment.Center) { LoadingIndicator() }
    else if (points.size < 2 && !c.hasOutside) Box(Modifier.fillMaxWidth().height(180.dp), Alignment.Center) {
        Text( // one room without data while others have some
            stringResource(if (c.period == Period.Day) Res.string.no_data else Res.string.no_history),
            Modifier.widthIn(max = 280.dp), style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            color = LocalContentColor.current.copy(alpha = 0.7f),
        )
    }
    else Column {
        if (points.size >= 2) StatsLine(points, MaterialTheme.typography.bodyMedium)
        val temps = points.mapNotNull { it.current }
        if (temps.isNotEmpty()) Text(
            "${fmt1(temps.min())}–${fmt1(temps.max())}°", style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(8.dp))
        TempChart(
            points, Modifier.fillMaxWidth().height(if (c.hasOutside) 180.dp else 140.dp), c.range, forecast = c.forecast,
            outside = c.outside, outsideAhead = c.outsideAhead,
        )
    }
}
