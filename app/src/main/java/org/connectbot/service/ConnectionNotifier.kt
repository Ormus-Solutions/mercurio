/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.connectbot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import org.connectbot.R
import org.connectbot.data.entity.Host
import org.connectbot.ui.MainActivity
import org.connectbot.usage.UsageActions
import org.connectbot.util.HostConstants
import solutions.ormus.logos.herd.CoreAnswerOnce
import solutions.ormus.logos.herd.CoreNotices
import solutions.ormus.logos.herd.HerdAnswer
import solutions.ormus.logos.herd.HerdAnswerOutcome
import solutions.ormus.logos.herd.HerdApproval
import solutions.ormus.logos.herd.HerdAttention
import solutions.ormus.logos.herd.HerdrAgentInfo
import solutions.ormus.logos.herd.HerdrSessions
import solutions.ormus.logos.herd.title
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages notifications for ConnectBot connections.
 *
 * @author Kenny Root
 *
 * Based on the concept from jasta's blog post.
 */
@Singleton
class ConnectionNotifier @Inject constructor() {
    private val pendingIntentFlags: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    } else {
        PendingIntent.FLAG_UPDATE_CURRENT
    }

    private fun getNotificationManager(context: Context): NotificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun newNotificationBuilder(context: Context, id: String): NotificationCompat.Builder {
        val builder = NotificationCompat.Builder(context, id)
            .setSmallIcon(R.drawable.notification_icon)
            .setWhen(System.currentTimeMillis())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createNotificationChannel(context, id)
        }

        return builder
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createNotificationChannel(context: Context, id: String) {
        // "Needs you" keeps the original agent channel id so existing settings carry over;
        // "Finished" is its own, silent channel so each can be tuned in Android settings.
        val importance = when (id) {
            AGENT_CHANNEL -> NotificationManager.IMPORTANCE_HIGH
            FINISHED_CHANNEL -> NotificationManager.IMPORTANCE_LOW
            else -> NotificationManager.IMPORTANCE_DEFAULT
        }
        val name = when (id) {
            AGENT_CHANNEL -> context.getString(R.string.notification_agent_channel)
            FINISHED_CHANNEL -> context.getString(R.string.notification_finished_channel)
            else -> context.getString(R.string.app_name)
        }
        val nc = NotificationChannel(id, name, importance)
        val manager = getNotificationManager(context)
        manager.createNotificationChannel(nc)
        // A channel's importance cannot change once it exists: the sounding Finished channel of the builds
        // before this one goes, so Android settings show one Finished channel, the silent one. Once per process.
        if (id == FINISHED_CHANNEL && !oldFinishedChannelGone) {
            manager.deleteNotificationChannel(OLD_FINISHED_CHANNEL)
            oldFinishedChannelGone = true
        }
    }

    @Volatile
    private var oldFinishedChannelGone = false

    private fun newAgentNotification(
        context: Context,
        host: Host,
        reason: TerminalBridge.AttentionReason,
    ): Notification {
        val builder = newNotificationBuilder(context, AGENT_CHANNEL)
        val res = context.resources

        val contentText = when (reason) {
            TerminalBridge.AttentionReason.BELL ->
                res.getString(R.string.notification_agent_bell, host.nickname)

            TerminalBridge.AttentionReason.IDLE ->
                res.getString(R.string.notification_agent_waiting, host.nickname)
        }

        val notificationIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = host.getUri()
        }

        val contentIntent = PendingIntent.getActivity(
            context,
            host.id.toInt(),
            notificationIntent,
            pendingIntentFlags,
        )

        builder.setContentTitle(host.nickname)
            .setContentText(contentText)
            .setContentIntent(contentIntent)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setDefaults(Notification.DEFAULT_ALL)

        val ledColor = when (host.color) {
            HostConstants.COLOR_RED -> Color.RED
            HostConstants.COLOR_GREEN -> Color.GREEN
            HostConstants.COLOR_BLUE -> Color.BLUE
            else -> Color.WHITE
        }
        builder.setLights(ledColor, 300, 1000)

        return builder.build()
    }

    /**
     * A Herdr agent needs the user or finished. Keyed to the pane in its Herdr session,
     * so one agent's notices replace each other; tapping opens that host's console
     * focused on the agent ([MainActivity.EXTRA_HERD_PANE]); a core terminal's opens its watch
     * view ([MainActivity.EXTRA_CORE_ADDRESS]).
     *
     * A "Needs you" says its question collapsed (the place in the header) and, expanded, the question and every
     * option of its menu ([HerdApproval.noticeTail]), else the end of the pane; and, for agent kinds
     * where it was proven ([HerdApproval]), Approve (Enter) and Deny (Esc). Both
     * ask for the unlock first: they type into a session on the host.
     *
     * [quiet]: an update of the notice already showing, with no second sound or buzz.
     *
     * Returns the time set on the notice. Read the time here, not from [herdNoticeShownAt] straight after:
     * a device adds a posted notice to its shown list on its own thread, a little later.
     */
    fun showHerdNotification(context: Context, host: Host, notice: HerdAttention.Notice, quiet: Boolean = false): Long {
        val agent = notice.agent
        val tag = herdTag(host, notice.session, agent.paneId)
        val needsYou = notice is HerdAttention.Notice.NeedsYou
        // A new Needs you is a new question, though its screen may read as the one answered a moment ago (a retry): the
        // answered memory of that terminal ends. A quiet update is the same block and keeps it.
        if (needsYou && !quiet) CoreAnswerOnce.shared.forget(CoreAnswerOnce.key(host.nickname, agent.paneId))
        val res = context.resources
        val name = agentName(context, agent.agent)
        val place = listOfNotNull(notice.workspaceLabel, notice.tabLabel).joinToString(" / ").ifEmpty { null }
        // A named Herdr session is one of his workboards: the title says which.
        val named = !HerdrSessions.isDefault(notice.session) && !CoreNotices.isCore(notice.session)
        val title = when {
            needsYou && named -> res.getString(R.string.notification_herd_needs_you_in, name, host.nickname, notice.session)
            needsYou -> res.getString(R.string.notification_herd_needs_you, name, host.nickname)
            named -> res.getString(R.string.notification_herd_finished_in, name, host.nickname, notice.session)
            else -> res.getString(R.string.notification_herd_finished, name, host.nickname)
        }
        val text = listOfNotNull(place, agent.title()).joinToString(" · ")
        val tail = (notice as? HerdAttention.Notice.NeedsYou)?.paneTail
        // What is needed: a numbered prompt's question collapsed, and expanded every option without the footer.
        val ask = tail?.let(HerdApproval::ask)
        val usageId = if (needsYou) UsageActions.NOTIFY_NEEDS_YOU_OPEN else UsageActions.NOTIFY_FINISHED_OPEN

        val builder = newNotificationBuilder(context, if (needsYou) AGENT_CHANNEL else FINISHED_CHANNEL)
            .setContentTitle(title)
            .setContentText(ask?.question ?: text)
            // With the question as the text, the header still says which agent asks.
            .setSubText(text.takeIf { ask?.question != null && it.isNotEmpty() })
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOfNotNull(text.ifEmpty { null }, ask?.shown ?: tail).joinToString("\n\n")))
            .setContentIntent(openPaneIntent(context, host, notice.session, agent.paneId, usageId, "$tag:$needsYou", watchCore = true, space = notice.workspaceLabel, tab = notice.tabLabel))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (needsYou) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            // The default, kept on purpose: a lock screen that hides sensitive content hides the pane too.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            // An update of a notice already showing (the pane's end read after a push) makes no second sound.
            .setOnlyAlertOnce(quiet)
        // Every Finished shares one group, so many finished agents fold into one line in the shade.
        if (!needsYou) builder.setGroup(FINISHED_GROUP)

        // The time shown is when the agent blocked, so the shade says how long it has waited; never ahead of
        // the phone's clock (a push carries the host's). With no block time it is now, as the builder sets it.
        val now = System.currentTimeMillis()
        val since = (notice as? HerdAttention.Notice.NeedsYou)?.since
        val shownAt = since?.let { minOf(it, now) } ?: now
        builder.setWhen(shownAt)
        if (since != null) builder.setShowWhen(true)

        // Enter and Esc answer a yes-or-no permission prompt and nothing else, so a button needs the hash of one
        // ([HerdAttention.Notice.NeedsYou.prompt], taken from the whole pane read). A notice with none (a push
        // whose read has not landed, a plan pick, a question) still shows and opens the app, with no buttons. The
        // agent's state_change_seq (a snapshot's notice) is a second check beside it. A notice that cut what the dialog says
        // has no button of any kind: Approve is the key of "1. Yes", and the command's start was hidden.
        val seq = (notice as? HerdAttention.Notice.NeedsYou)?.seq?.takeIf { agent.core == null }
        val prompt = (notice as? HerdAttention.Notice.NeedsYou)?.prompt
        // The host time of the block this notice shows, for the button to carry: a press remembers it, and a push of the same block is then no new question.
        val blockSince = (notice as? HerdAttention.Notice.NeedsYou)?.since
        // A core agent's menu gets one button per option instead (at most three), each held to its turn and to the
        // hash of the text this notice shows, which the answer reads again from the terminal. A plain two-way yes or
        // no keeps Approve and Deny: two buttons that say the same add nothing, and Enter and Esc were measured there.
        // The notice's own mark of a cut, and the one its text carries (the phone reads that text again).
        val cut = (notice as? HerdAttention.Notice.NeedsYou)?.cut == true || ask?.cut == true
        val picks = ask?.takeIf { needsYou && !cut && tail != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S }
            ?.let { CoreNotices.optionPicks(agent, it) }
            ?.takeIf { it.size > 2 || HerdApproval.classify(checkNotNull(tail)) == null }
        if (picks != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            picks.forEach { builder.addAction(optionAction(context, host, notice.session, agent, it, checkNotNull(tail).hashCode(), blockSince)) }
        } else if (needsYou && !cut && prompt != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && HerdApproval.offersAnswers(agent)) {
            builder.addAction(answerAction(context, host, notice.session, agent, seq, prompt, HerdAnswer.APPROVE, R.string.notification_herd_approve, blockSince))
            builder.addAction(answerAction(context, host, notice.session, agent, seq, prompt, HerdAnswer.DENY, R.string.notification_herd_deny, blockSince))
        }

        val manager = getNotificationManager(context)
        // A finished agent no longer waits on the user.
        if (!needsYou) manager.cancel(tag, HERD_NEEDS_YOU_NOTIFICATION)
        // Before the tag keyed on the machine it keyed on the host row: a notice posted by the build before
        // this one would stay in the shade beside the new one.
        legacyTag(host, notice.session, agent.paneId).let {
            manager.cancel(it, HERD_NEEDS_YOU_NOTIFICATION)
            manager.cancel(it, HERD_FINISHED_NOTIFICATION)
        }
        manager.notify(tag, if (needsYou) HERD_NEEDS_YOU_NOTIFICATION else HERD_FINISHED_NOTIFICATION, builder.build())
        if (!needsYou) showFinishedSummary(context, manager, tag)
        return shownAt
    }

    /**
     * The summary over the Finished group, once two or more agents have finished. Counted from the notices
     * showing, plus [tag] itself: a device adds a posted notice to its shown list a little later.
     */
    private fun showFinishedSummary(context: Context, manager: NotificationManager, tag: String) {
        val count = manager.activeNotifications.count { it.id == HERD_FINISHED_NOTIFICATION && it.tag != tag } + 1
        if (count < 2) return
        val title = context.resources.getQuantityString(R.plurals.notification_herd_finished_count, count, count)
        val open = PendingIntent.getActivity(
            context,
            HERD_FINISHED_SUMMARY_NOTIFICATION,
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_HERD_NOTICE, UsageActions.NOTIFY_FINISHED_OPEN),
            pendingIntentFlags,
        )
        val builder = newNotificationBuilder(context, FINISHED_CHANNEL)
            .setContentTitle(title)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setGroup(FINISHED_GROUP)
            .setGroupSummary(true)
            .setSilent(true)
            .setAutoCancel(true)
        manager.notify(FINISHED_SUMMARY_TAG, HERD_FINISHED_SUMMARY_NOTIFICATION, builder.build())
    }

    /**
     * What came of Approve or Deny on [session]'s [paneId]: sent clears the "Needs you";
     * otherwise it is replaced, without actions, by why nothing (or nothing known) reached the pane.
     */
    fun showHerdAnswer(context: Service, host: Host, session: String, paneId: String, agentKind: String?, outcome: HerdAnswerOutcome) {
        val tag = herdTag(host, session, paneId)
        val manager = getNotificationManager(context)
        // A notice of an older build carried no tag: its "Sending" went out under the tag that build used.
        manager.cancel(legacyTag(host, session, paneId), HERD_NEEDS_YOU_NOTIFICATION)
        val res = context.resources
        val name = agentName(context, agentKind)
        val (title, text) = when (outcome) {
            HerdAnswerOutcome.Sent -> {
                manager.cancel(tag, HERD_NEEDS_YOU_NOTIFICATION)
                return
            }

            HerdAnswerOutcome.NotBlocked, HerdAnswerOutcome.PromptChanged ->
                res.getString(R.string.notification_herd_not_waiting, name, host.nickname) to
                    res.getString(R.string.notification_herd_nothing_sent)

            HerdAnswerOutcome.Unproven ->
                res.getString(R.string.notification_herd_answer_failed, name, host.nickname) to
                    res.getString(R.string.notification_herd_open_app)

            HerdAnswerOutcome.AlreadyAnswered ->
                res.getString(R.string.notification_herd_already_answered, name, host.nickname) to
                    res.getString(R.string.notification_herd_nothing_more_sent)

            is HerdAnswerOutcome.Failed ->
                res.getString(R.string.notification_herd_answer_failed, name, host.nickname) to outcome.reason
        }
        val builder = newNotificationBuilder(context, AGENT_CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openPaneIntent(context, host, session, paneId, UsageActions.NOTIFY_NEEDS_YOU_OPEN, "$tag:answer"))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setSilent(true)
            .addExtras(answerNote())
            .setAutoCancel(true)
        manager.notify(tag, HERD_NEEDS_YOU_NOTIFICATION, builder.build())
    }

    /**
     * The press itself: the "Needs you" is replaced, silently and without buttons, by "Sending <label>...", so a second
     * tap has nothing to press while the answer is on its way. The outcome ([showHerdAnswer]) replaces it again.
     */
    fun showHerdSending(context: Service, request: HerdAnswerRequest, label: String) {
        val tag = request.tag ?: legacyTag(request.hostId, request.session, request.paneId)
        val res = context.resources
        val builder = newNotificationBuilder(context, AGENT_CHANNEL)
            .setContentTitle(res.getString(R.string.notification_herd_sending, label))
            .setContentText(res.getString(R.string.notification_herd_sending_to, agentName(context, request.agentKind), request.hostName ?: res.getString(R.string.notification_herd_host_unnamed)))
            .setContentIntent(openAppIntent(context, request, tag))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setSilent(true)
            .addExtras(answerNote())
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            // If the outcome never comes (the process died, a step threw), the notice does not stay on "Sending".
            .setTimeoutAfter(SENDING_TIMEOUT_MS)
        getNotificationManager(context).notify(tag, HERD_NEEDS_YOU_NOTIFICATION, builder.build())
    }

    /**
     * Approve or Deny for a host that is no longer saved: the "Needs you" is replaced by why nothing was sent.
     */
    fun showHerdHostGone(context: Service, request: HerdAnswerRequest) = showHerdRequestNote(context, request, context.resources.getString(R.string.notification_herd_host_gone))

    /** An answer that ended in an error nobody caught: the "Sending" notice says so instead of staying. */
    fun showHerdAnswerError(context: Service, request: HerdAnswerRequest) = showHerdRequestNote(context, request, context.resources.getString(R.string.notification_herd_answer_unfinished))

    private fun showHerdRequestNote(context: Service, request: HerdAnswerRequest, text: String) {
        // A notice from before the tag was carried: the tag by the host row's id, as the build before the machine tag keyed it.
        val tag = request.tag ?: legacyTag(request.hostId, request.session, request.paneId)
        val res = context.resources
        val title = res.getString(R.string.notification_herd_answer_failed, agentName(context, request.agentKind), request.hostName ?: res.getString(R.string.notification_herd_host_unnamed))
        val builder = newNotificationBuilder(context, AGENT_CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent(context, request, "$tag:note"))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setSilent(true)
            .addExtras(answerNote())
            .setAutoCancel(true)
        getNotificationManager(context).notify(tag, HERD_NEEDS_YOU_NOTIFICATION, builder.build())
    }

    private fun answerNote() = android.os.Bundle().apply { putBoolean(EXTRA_ANSWER_NOTE, true) }

    // Opens the app on the agent a request names, with no host row to read (the host may be gone): a core terminal's watch
    // view, or a Herdr pane in its session.
    private fun openAppIntent(context: Context, request: HerdAnswerRequest, key: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addCategory("solutions.ormus.logos.category.NOTICE.$key")
            if (request.isCore) {
                putExtra(MainActivity.EXTRA_CORE_ADDRESS, request.paneId)
                putExtra(MainActivity.EXTRA_CORE_HOST, request.hostId)
            } else {
                putExtra(MainActivity.EXTRA_HERD_PANE, request.paneId)
                putExtra(MainActivity.EXTRA_HERD_SESSION, request.session)
            }
            putExtra(MainActivity.EXTRA_HERD_NOTICE, UsageActions.NOTIFY_NEEDS_YOU_OPEN)
        }
        return PendingIntent.getActivity(context, key.hashCode(), intent, pendingIntentFlags)
    }

    /**
     * The time on [notice]'s kind of notification showing for its pane on [host]'s machine (for a
     * "Needs you", when its block began); null when none shows.
     */
    fun herdNoticeShownAt(context: Context, host: Host, notice: HerdAttention.Notice): Long? {
        val tag = herdTag(host, notice.session, notice.agent.paneId)
        val id = if (notice is HerdAttention.Notice.NeedsYou) HERD_NEEDS_YOU_NOTIFICATION else HERD_FINISHED_NOTIFICATION
        // Only a notice of the agent's own: the "Sending" and outcome notices of an answer are no block shown.
        return getNotificationManager(context).activeNotifications.firstOrNull { it.tag == tag && it.id == id && !it.notification.extras.getBoolean(EXTRA_ANSWER_NOTE) }?.notification?.`when`
    }

    /**
     * Take down [paneId]'s "Needs you" when it shows a block that began no later than [blockedUpTo] (epoch
     * milliseconds): the block a clearing push is about. A notice of a later block stays. True when one was taken down.
     */
    fun clearHerdNeedsYou(context: Context, host: Host, session: String, paneId: String, blockedUpTo: Long): Boolean {
        val tag = herdTag(host, session, paneId)
        val manager = getNotificationManager(context)
        val shown = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == HERD_NEEDS_YOU_NOTIFICATION } ?: return false
        if (shown.notification.`when` > blockedUpTo) return false
        manager.cancel(tag, HERD_NEEDS_YOU_NOTIFICATION)
        return true
    }

    // Keyed to the machine (account, host, port), not the host row, so copies of one machine share one notice;
    // pane ids repeat across Herdr sessions, so a named session's pane carries its session.
    private fun herdTag(host: Host, session: String, paneId: String): String {
        val machine = "${host.username}@${host.hostname.lowercase()}:${host.port}"
        return if (HerdrSessions.isDefault(session)) "herd:$machine:$paneId" else "herd:$machine:$session/$paneId"
    }

    /** The tag the builds before this one used: the host row's id. */
    internal fun legacyTag(host: Host, session: String, paneId: String): String = legacyTag(host.id, session, paneId)

    internal fun legacyTag(hostId: Long, session: String, paneId: String): String = if (HerdrSessions.isDefault(session)) "herd:$hostId:$paneId" else "herd:$hostId:$session/$paneId"

    private fun agentName(context: Context, kind: String?) = kind?.ifBlank { null } ?: context.getString(R.string.herd_agent_unnamed)

    private fun openPaneIntent(context: Context, host: Host, session: String, paneId: String, usageId: String, key: String, watchCore: Boolean = false, space: String? = null, tab: String? = null): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = host.getUri()
            // The request code is a hash and PendingIntents are told apart by filterEquals, never by extras: a category
            // of the key keeps two agents' taps unequal, so a collision cannot make one notice open the other's agent.
            addCategory("solutions.ormus.logos.category.NOTICE.$key")
            if (CoreNotices.isCore(session) && watchCore) {
                // A core terminal is no pane of any Herdr session: the tap opens its watch view, as an Inbox row does.
                // Only a notice that knows its place opens it: the answer-outcome notice is of an agent that stopped waiting.
                putExtra(MainActivity.EXTRA_CORE_ADDRESS, paneId)
                putExtra(MainActivity.EXTRA_CORE_HOST, host.id)
                space?.let { putExtra(MainActivity.EXTRA_CORE_SPACE, it) }
                tab?.let { putExtra(MainActivity.EXTRA_CORE_TAB, it) }
            } else if (!CoreNotices.isCore(session)) {
                putExtra(MainActivity.EXTRA_HERD_PANE, paneId)
                putExtra(MainActivity.EXTRA_HERD_SESSION, session)
            }
            putExtra(MainActivity.EXTRA_HERD_NOTICE, usageId)
        }
        return PendingIntent.getActivity(context, key.hashCode(), intent, pendingIntentFlags)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun answerAction(context: Context, host: Host, session: String, agent: HerdrAgentInfo, seq: Long?, prompt: Int?, answer: HerdAnswer, label: Int, since: Long? = null): NotificationCompat.Action {
        val intent = Intent(context, TerminalManager::class.java).apply {
            action = ACTION_HERD_ANSWER
            putExtra(EXTRA_HERD_HOST, host.id)
            putExtra(EXTRA_HERD_SESSION, session)
            putExtra(EXTRA_HERD_PANE, agent.paneId)
            putExtra(EXTRA_HERD_AGENT, agent.agent)
            putExtra(EXTRA_HERD_ANSWER, answer.name)
            putExtra(EXTRA_HERD_TAG, herdTag(host, session, agent.paneId))
            putExtra(EXTRA_HERD_HOST_NAME, host.nickname)
            // A plain Herdr notice answers only while the agent is still at the state change it was raised at
            // (when a snapshot gave one) and its pane still ends as the notice showed (when it showed one).
            seq?.let { putExtra(EXTRA_HERD_SEQ, it) }
            prompt?.let { putExtra(EXTRA_HERD_PROMPT, it) }
            // A core notice answers only while the agent's turn is the one it was raised at.
            agent.core?.turn?.let { putExtra(EXTRA_HERD_TURN, it) }
            since?.let { putExtra(EXTRA_HERD_SINCE, it) }
        }
        val code = "${herdTag(host, session, agent.paneId)}:${answer.name}".hashCode()
        val pending = PendingIntent.getService(context, code, intent, pendingIntentFlags)
        return NotificationCompat.Action.Builder(null, context.getString(label), pending)
            .setAuthenticationRequired(true)
            .build()
    }

    /** One option button of a core menu: [label] is the option as numbered on screen ("2. Yes, and ..."). */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun optionAction(context: Context, host: Host, session: String, agent: HerdrAgentInfo, label: String, menu: Int, since: Long? = null): NotificationCompat.Action {
        val option = label.substringBefore('.')
        val tag = herdTag(host, session, agent.paneId)
        val intent = Intent(context, TerminalManager::class.java).apply {
            action = ACTION_HERD_ANSWER
            putExtra(EXTRA_HERD_HOST, host.id)
            putExtra(EXTRA_HERD_SESSION, session)
            putExtra(EXTRA_HERD_PANE, agent.paneId)
            putExtra(EXTRA_HERD_AGENT, agent.agent)
            putExtra(EXTRA_HERD_OPTION, option)
            putExtra(EXTRA_HERD_MENU, menu)
            putExtra(EXTRA_HERD_LABEL, label)
            putExtra(EXTRA_HERD_TAG, tag)
            putExtra(EXTRA_HERD_HOST_NAME, host.nickname)
            agent.core?.turn?.let { putExtra(EXTRA_HERD_TURN, it) }
            since?.let { putExtra(EXTRA_HERD_SINCE, it) }
        }
        val pending = PendingIntent.getService(context, "$tag:option:$option".hashCode(), intent, pendingIntentFlags)
        return NotificationCompat.Action.Builder(null, label, pending)
            .setAuthenticationRequired(true)
            .build()
    }

    private fun newRunningNotification(context: Context): Notification {
        val builder = newNotificationBuilder(context, NOTIFICATION_CHANNEL)
        val res = context.resources

        val pendingIntent = PendingIntent.getActivity(
            context,
            ONLINE_NOTIFICATION,
            Intent(context, MainActivity::class.java),
            pendingIntentFlags,
        )

        val disconnectIntent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.DISCONNECT_ACTION
        }

        val disconnectPendingIntent = PendingIntent.getActivity(
            context,
            ONLINE_DISCONNECT_NOTIFICATION,
            disconnectIntent,
            pendingIntentFlags,
        )

        builder.setOngoing(true)
            .setWhen(0)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .setContentTitle(res.getString(R.string.app_name))
            .setContentText(res.getString(R.string.app_is_running))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                res.getString(R.string.list_host_disconnect),
                disconnectPendingIntent,
            )

        return builder.build()
    }

    fun showAgentNotification(context: Service, host: Host, reason: TerminalBridge.AttentionReason) {
        getNotificationManager(context).notify(
            ACTIVITY_NOTIFICATION + host.id.toInt(),
            newAgentNotification(context, host, reason),
        )
    }

    fun showRunningNotification(context: Service) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            showRunningNotificationWithType(context)
            return
        }

        context.startForeground(ONLINE_NOTIFICATION, newRunningNotification(context))
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun showRunningNotificationWithType(context: Service) {
        context.startForeground(
            ONLINE_NOTIFICATION,
            newRunningNotification(context),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
        )
    }

    fun hideRunningNotification(context: Service) {
        context.stopForeground(Service.STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val ONLINE_NOTIFICATION = 1
        private const val ACTIVITY_NOTIFICATION = 2
        private const val ONLINE_DISCONNECT_NOTIFICATION = 3
        private const val NOTIFICATION_CHANNEL = "my_connectbot_channel"
        private const val AGENT_CHANNEL = "logos_agent_channel"
        private const val FINISHED_CHANNEL = "logos_agent_finished_quiet_channel"

        /** The Finished channel of the builds before the silent one: it sounded, and is deleted. */
        private const val OLD_FINISHED_CHANNEL = "logos_agent_finished_channel"
        private const val FINISHED_GROUP = "solutions.ormus.logos.group.FINISHED"
        private const val FINISHED_SUMMARY_TAG = "herd:finished-summary"

        // Herdr notices are tagged per host and pane; these ids tell the kinds apart.
        internal const val HERD_NEEDS_YOU_NOTIFICATION = 20
        internal const val HERD_FINISHED_NOTIFICATION = 21
        internal const val HERD_FINISHED_SUMMARY_NOTIFICATION = 22

        // Approve and Deny on a "Needs you", handled by TerminalManager.onStartCommand.
        const val ACTION_HERD_ANSWER = "solutions.ormus.logos.action.HERD_ANSWER"

        /** Extra on an Approve or Deny of a core notice: the agent's turn when the notice was raised (an Int). */
        const val EXTRA_HERD_TURN = "solutions.ormus.logos.extra.HERD_TURN"

        /** Extra beside [EXTRA_HERD_TURN]: a hash of the prompt the notice showed (an Int), for a core notice and a plain Herdr one; absent when it showed none. */
        const val EXTRA_HERD_PROMPT = "solutions.ormus.logos.extra.HERD_PROMPT"

        /** Extra on an Approve or Deny of a plain Herdr notice: the agent's `state_change_seq` when a snapshot raised the notice (a Long); absent on a push-raised notice and on one raised before it existed. */
        const val EXTRA_HERD_SEQ = "solutions.ormus.logos.extra.HERD_SEQ"

        /** Extras on an Approve or Deny: the notice's tag and its host's name, so the notice can be replaced when the host row is gone. */
        const val EXTRA_HERD_TAG = "solutions.ormus.logos.extra.HERD_TAG"
        const val EXTRA_HERD_HOST_NAME = "solutions.ormus.logos.extra.HERD_HOST_NAME"
        const val EXTRA_HERD_HOST = "solutions.ormus.logos.extra.HERD_HOST"
        const val EXTRA_HERD_SESSION = "solutions.ormus.logos.extra.HERD_ANSWER_SESSION"
        const val EXTRA_HERD_PANE = "solutions.ormus.logos.extra.HERD_ANSWER_PANE"
        const val EXTRA_HERD_AGENT = "solutions.ormus.logos.extra.HERD_AGENT"
        const val EXTRA_HERD_ANSWER = "solutions.ormus.logos.extra.HERD_ANSWER"

        /** Extras on an option button of a core menu: the option's number (a String, 1 to 9), and the hash of the notice's text (an Int). */
        const val EXTRA_HERD_OPTION = "solutions.ormus.logos.extra.HERD_OPTION"
        const val EXTRA_HERD_MENU = "solutions.ormus.logos.extra.HERD_MENU"

        // How long a "Sending" notice may stay if no outcome replaces it.
        private const val SENDING_TIMEOUT_MS = 60_000L

        // Set on the notices an answer posts ("Sending ...", its outcome): they are not a Needs you showing.
        private const val EXTRA_ANSWER_NOTE = "solutions.ormus.logos.extra.ANSWER_NOTE"

        /** Extra beside [EXTRA_HERD_TURN]: the host time the notice's block began (a Long), when the notice knew it. */
        const val EXTRA_HERD_SINCE = "solutions.ormus.logos.extra.HERD_SINCE"
        const val EXTRA_HERD_LABEL = "solutions.ormus.logos.extra.HERD_LABEL"
    }
}
