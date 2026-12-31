package com.nuvio.tv.ui.screens.detail

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Event
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.calendar.DueRelease
import com.nuvio.tv.core.calendar.ReleaseReminders
import com.nuvio.tv.core.calendar.UpcomingRelease
import com.nuvio.tv.core.calendar.releaseLine
import com.nuvio.tv.core.calendar.upcomingReleases
import com.nuvio.tv.core.util.tr
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.kai.kaiInk
import com.nuvio.tv.ui.kai.onPicture
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionButton
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject

/** Titles the notice names; the rest are only counted. */
private const val NAMED_IN_NOTICE = 4

@HiltViewModel
class ReleaseReminderViewModel @Inject constructor(val reminders: ReleaseReminders) : ViewModel()

/** What the page of a title says of its next release, and the button that asks to be told. */
@Immutable
internal data class TitleRelease(val line: String?, val reminded: Boolean, val onToggle: () -> Unit)

/** Null for a title with nothing to come and no reminder. */
@Composable
internal fun rememberTitleRelease(meta: Meta, viewModel: ReleaseReminderViewModel = hiltViewModel()): TitleRelease? {
    val reminders by viewModel.reminders.reminders.collectAsStateWithLifecycle()
    val reminded = reminders.any { it.contentId == meta.id }
    val line = remember(meta) {
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        upcomingReleases(meta, now, zone).firstOrNull()?.let { releaseLine(it, now, zone) }
    }
    LaunchedEffect(meta) { viewModel.reminders.refresh(meta) }
    if (line == null && !reminded) return null
    val context = LocalContext.current
    return remember(line, reminded, meta) {
        TitleRelease(line, reminded) {
            viewModel.reminders.toggle(meta)
            Toast.makeText(
                context,
                if (reminded) tr("Ya no te avisaré", "I will not tell you")
                else tr("Listo: cuando salga, te lo digo al abrir la app", "Done: when it is out, I will tell you as you open the app"),
                Toast.LENGTH_LONG
            ).show()
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun ReleaseLine(text: String, ink: Color, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(Icons.Rounded.Event, contentDescription = null, tint = ink, modifier = Modifier.size(15.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 13.sp).onPicture(),
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Looks for news each time the app comes to the front and tells them over whatever screen is there. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun ReleaseNoticeHost(allowed: Boolean, onOpen: (id: String, type: String) -> Unit, viewModel: ReleaseReminderViewModel = hiltViewModel()) {
    val reminders = viewModel.reminders
    LifecycleEventEffect(Lifecycle.Event.ON_START) { reminders.check() }
    val due by reminders.due.collectAsStateWithLifecycle()
    if (!allowed || due.isEmpty()) return
    NuvioDialog(
        onDismiss = reminders::told,
        title = tr("Ya salió", "It is out"),
        subtitle = tr("Me pediste que te avisara. Presiona OK para abrirlo.", "You asked me to tell you. Press OK to open it."),
        // Nobody pressed a key to open this window: there is no release of it to wait for.
        suppressFirstKeyUp = false
    ) {
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { first.requestFocusAfterFrames() }
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            due.take(NAMED_IN_NOTICE).forEachIndexed { index, news ->
                SettingsActionRow(
                    title = news.reminder.name,
                    subtitle = newsText(news),
                    modifier = if (index == 0) Modifier.focusRequester(first) else Modifier,
                    onClick = {
                        reminders.told()
                        onOpen(news.reminder.contentId, news.reminder.contentType)
                    }
                )
            }
            if (due.size > NAMED_IN_NOTICE) {
                Text(
                    text = tr("Y ${due.size - NAMED_IN_NOTICE} más.", "And ${due.size - NAMED_IN_NOTICE} more."),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                    color = kaiInk().copy(alpha = 0.8f),
                    modifier = Modifier.padding(horizontal = 4.dp).widthIn(max = 400.dp)
                )
            }
            SettingsDialogActionButton(text = tr("Después", "Later"), onClick = reminders::told)
        }
    }
}

internal fun newsText(news: DueRelease): String {
    val last: UpcomingRelease = news.releases.last()
    return when {
        last.season == null || last.episode == null ->
            if (last.home) tr("Ya se puede ver en casa", "You can watch it at home now") else tr("Ya se estrenó", "It has premiered")
        news.releases.size == 1 -> tr("Temporada ${last.season}, episodio ${last.episode}", "Season ${last.season}, episode ${last.episode}")
        else -> tr(
            "${news.releases.size} episodios nuevos, hasta el ${last.episode} de la temporada ${last.season}",
            "${news.releases.size} new episodes, up to number ${last.episode} of season ${last.season}"
        )
    }
}
