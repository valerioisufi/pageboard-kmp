package io.github.valerioisufi.pageboard.sync.ui

import androidx.compose.runtime.rememberUpdatedState
import io.github.valerioisufi.pageboard.sync.ItemAccess
import io.github.valerioisufi.pageboard.sync.AccessSource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.valerioisufi.pageboard.canvas.controller.Collaborator
import io.github.valerioisufi.pageboard.canvas.controller.CollaboratorPresence
import io.github.valerioisufi.pageboard.platform.DeviceProfile
import io.github.valerioisufi.pageboard.sync.InvitationGrant
import io.github.valerioisufi.pageboard.sync.RefusedChanges
import io.github.valerioisufi.pageboard.sync.WaitingChanges
import io.github.valerioisufi.pageboard.sync.lan.LanCheck
import io.github.valerioisufi.pageboard.sync.protocol.Invitation
import io.github.valerioisufi.pageboard.sync.protocol.Replica
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.Route
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.*
import io.github.valerioisufi.pageboard.ui.adaptive.AdaptiveDialog
import io.github.valerioisufi.pageboard.ui.adaptive.AdaptiveSheet
import io.github.valerioisufi.pageboard.ui.adaptive.SheetBody
import io.github.valerioisufi.pageboard.ui.adaptive.ModalFrame
import io.github.valerioisufi.pageboard.ui.adaptive.currentAdaptiveInfo
import io.github.valerioisufi.pageboard.ui.adaptive.currentModalFrame
import io.github.valerioisufi.pageboard.ui.command.Command
import io.github.valerioisufi.pageboard.ui.command.CommandGroup
import io.github.valerioisufi.pageboard.ui.extension.EditorExtension
import io.github.valerioisufi.pageboard.ui.screen.EditorActionButton
import io.github.valerioisufi.pageboard.ui.theme.PageboardIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * The collaboration in the editor: the action sharing the document (with the number of the other
 * devices on it; also in the menus, "Share…"), and over the canvas where the others are and what
 * they are drawing (who is writing a text the user tried to edit too) and the sharing dialog.
 */
public fun Collaboration.editorExtension(): EditorExtension {
    // The document whose sharing is shown, asked by the button or by the command
    val sharing = SharingShown()
    fun shareCommand(documentId: String) = Command(
        id = "share",
        label = { stringResource(Res.string.sync_share) },
        group = CommandGroup.FILE,
        section = 1,
        icon = { rememberVectorPainter(PageboardIcons.UserPlus) }
    ) { sharing.documentId = documentId }
    return EditorExtension {
        toolbarActions { context ->
            val command = remember(context) { shareCommand(context.documentId) }
            ShareAction(this@editorExtension, context.documentId, command)
        }
        canvasOverlay { context ->
            CollaboratorsLayer(this@editorExtension, context.documentId, context.document, context.presence)
            WritingElsewhereNotice(context.presence)
            ClockOffNotice(this@editorExtension, context.documentId)
            if (sharing.documentId == context.documentId) {
                ShareDialog(this@editorExtension, ShareTarget.Document(context.documentId, context.document.document.title), onDismiss = { sharing.documentId = null })
            }
        }
        commands { context -> listOf(shareCommand(context.documentId)) }
        readOnlyNote { context ->
            // The owner decides who edits a shared document
            val memberships by memberships.collectAsState()
            val membership = memberships[context.documentId]
            val owner = membership?.takeIf { it.owner != device }?.let { it.memberOf(it.owner)?.name }
            owner?.let { stringResource(Res.string.sync_read_only_note, it) }
        }
    }
}

/** The document whose sharing dialog the editor shows, `null` when none. */
private class SharingShown {
    var documentId by mutableStateOf<String?>(null)
}

/** How long the user is told who is writing the text they tried to edit. */
private const val WRITING_ELSEWHERE_NOTICE_MS = 2_500L

/**
 * Who is writing the text the user tried to edit or to select (left to them, see
 * [io.github.valerioisufi.pageboard.canvas.controller.CollaboratorPresence.editsRefused]), for a moment at the top of the canvas.
 */
@Composable
private fun BoxScope.WritingElsewhereNotice(presence: CollaboratorPresence) {
    var writer by remember(presence) { mutableStateOf<Collaborator?>(null) }
    LaunchedEffect(presence) {
        presence.editsRefused.collectLatest {
            writer = it
            delay(WRITING_ELSEWHERE_NOTICE_MS)
            writer = null
        }
    }
    val shown = writer ?: return
    // Not a Surface: the canvas keeps the touches around it
    Row(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 12.dp)
            .background(MaterialTheme.colorScheme.inverseSurface, CircleShape)
            .padding(start = 12.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(PageboardIcons.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.inverseOnSurface, modifier = Modifier.size(16.dp))
        Text(
            text = stringResource(Res.string.sync_writing_elsewhere, shown.name),
            color = MaterialTheme.colorScheme.inverseOnSurface,
            style = MaterialTheme.typography.labelLarge
        )
    }
}

/**
 * The devices whose changes to [documentId] are refused because the clock of this device or of
 * theirs is off by more than an hour (`docs/plans/reliability-fixes.md`): told at the bottom of
 * the canvas while it lasts, looked at again every [CLOCK_OFF_CHECK_MS].
 */
@Composable
private fun BoxScope.ClockOffNotice(collaboration: Collaboration, documentId: String) {
    var devices by remember(documentId) { mutableStateOf<List<String?>>(emptyList()) }
    val memberships by collaboration.memberships.collectAsState()
    LaunchedEffect(documentId) {
        while (true) {
            devices = collaboration.refusedOf(documentId).filter { it.reason == RefusedChanges.Reason.CLOCK_AHEAD || it.reason == RefusedChanges.Reason.CLOCK_AHEAD_THERE }.map { it.device }.distinct()
            delay(CLOCK_OFF_CHECK_MS)
        }
    }
    if (devices.isEmpty()) return
    val membership = memberships[documentId]
    val unnamed = stringResource(Res.string.sync_device_unnamed)
    val names = devices.joinToString { device -> device?.let { membership?.memberOf(it)?.name } ?: unnamed }
    // Not a Surface: the canvas keeps the touches around it
    Row(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
            .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(PageboardIcons.TriangleAlert, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.size(16.dp))
        Text(
            text = stringResource(Res.string.sync_clock_off, names),
            color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.labelLarge
        )
    }
}

/** How often the editor looks at whether changes are refused for a clock. */
private const val CLOCK_OFF_CHECK_MS = 5_000L

/**
 * Who else is on the document now (their avatars, not on a phone) and the button sharing it
 * ([share]), with their number.
 */
@Composable
private fun ShareAction(collaboration: Collaboration, documentId: String, share: Command) {
    val peers by collaboration.peers.collectAsState()
    val others = peers.filter { it.documentId == documentId }.distinctBy { it.replica }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (others.isNotEmpty() && !currentAdaptiveInfo().window.isCompact) {
            val names = others.joinToString { it.name }
            Row(
                horizontalArrangement = Arrangement.spacedBy((-8).dp),
                modifier = Modifier
                    .padding(start = 4.dp, end = 8.dp)
                    .clip(CircleShape)
                    .clickable(onClickLabel = stringResource(Res.string.sync_share), onClick = share.perform)
                    .semantics(mergeDescendants = true) { contentDescription = names }
            ) {
                for (peer in others.take(MAX_AVATARS)) MemberAvatar(peer.name, colorOf(peer.replica), ring = MaterialTheme.colorScheme.surface)
            }
        }
        Box {
            EditorActionButton(PageboardIcons.UserPlus, stringResource(Res.string.sync_share), onClick = share.perform)
            if (others.isNotEmpty()) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                ) {
                    Text(others.size.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimary, maxLines = 1)
                }
            }
        }
    }
}

/** The avatars beside the share button at most. */
private const val MAX_AVATARS = 3

/** How often the sharing dialog looks again at what each connection goes through. */
private const val ROUTES_MS = 1_000L

/**
 * Shares the document, or shows its sharing (see [ShareContent]): gathers what it shows from
 * [collaboration] and does there what the user chooses; ending the sharing or leaving the
 * document is asked first. A new role or approval of the invitation gives a new one in its place.
 * A folder around the item, opened from its sharing, takes its place (each source is managed and
 * left in its own dialog, see `docs/plans/shared-access.md`).
 */
@Composable
internal fun ShareDialog(collaboration: Collaboration, target: ShareTarget, onDismiss: () -> Unit) {
    var shown by remember(target) { mutableStateOf(target) }
    key(shown) { ShareTargetDialog(collaboration, shown, onOpen = { shown = it }, onDismiss = onDismiss) }
}

/** The sharing dialog of [target] (see [ShareDialog]); [onOpen] shows another source of its access instead. */
@Composable
private fun ShareTargetDialog(collaboration: Collaboration, target: ShareTarget, onOpen: (ShareTarget) -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val title = target.title
    // A folder has its identifier of shared folder once shared (see Collaboration.shareFolder)
    var shareId by remember(target) { mutableStateOf((target as? ShareTarget.Document)?.documentId) }
    val folder = target as? ShareTarget.Folder
    LaunchedEffect(target) { if (folder != null) shareId = collaboration.spaceOf(folder.folderId) }
    val documentId = shareId.orEmpty()
    val memberships by (if (folder != null) collaboration.spaceMemberships else collaboration.memberships).collectAsState()
    val membership = shareId?.let { memberships[it] }
    val isOwner = membership?.owner == collaboration.device
    val online by collaboration.isOnline.collectAsState()
    val otherVersion by collaboration.otherVersionMet.collectAsState()
    val problems by collaboration.problems.collectAsState(emptyList())
    // The check of the connection: running (no report yet) or done, and whether the network could be used
    var check by remember { mutableStateOf<CheckResult?>(null) }
    val requests by collaboration.joinRequests.collectAsState()
    val deviceName by DeviceProfile.name.collectAsState()
    var name by remember { mutableStateOf(DeviceProfile.chosenName.value.orEmpty()) }
    var invitations by remember { mutableStateOf<List<Pair<InvitationGrant, Invitation>>>(emptyList()) }
    var version by remember { mutableStateOf(0) }
    var confirmStop by remember { mutableStateOf(false) }
    // Who has the item through what (its own sharing, the folders around it), and their names
    var access by remember { mutableStateOf<ItemAccess?>(null) }
    var titles by remember { mutableStateOf<Map<String, String?>>(emptyMap()) }
    // Where each folder of the access is in this library (to open its dialog), `null` when it is not
    var roots by remember { mutableStateOf<Map<String, Result<String?>?>>(emptyMap()) }
    // The changes of the others waiting here, or refused, and why
    var waiting by remember { mutableStateOf<List<WaitingChanges>>(emptyList()) }
    var refusals by remember { mutableStateOf<List<RefusedChanges>>(emptyList()) }
    // What the store of the changes kept for the devices offline does for it
    var mailbox by remember { mutableStateOf<SharingMailbox?>(null) }
    // The folders this device only reads that do not get from it what changed here, named
    var notPassedOn by remember { mutableStateOf<List<String?>>(emptyList()) }
    // For a folder: what keeps a sharing of its own inside it, said before ending or leaving it
    var sharedInside by remember { mutableStateOf<List<String>>(emptyList()) }
    // A member to remove who keeps an access through another source: asked first
    var confirmRemove by remember { mutableStateOf<Pair<SharingPerson, List<String>>?>(null) }
    var refusedBy by remember(target) { mutableStateOf<Result<String?>?>(null) }
    // Sharing the folder refused (it is in a shared folder or holds one): told in the dialog
    var refused by remember(target) { mutableStateOf(false) }
    val internet by collaboration.internetSettings.collectAsState()
    val ownAddresses by collaboration.engine.ownAddresses.collectAsState()
    var routes by remember { mutableStateOf<Map<String, Route>>(emptyMap()) }
    LaunchedEffect(documentId, version, isOwner, title, ownAddresses) {
        invitations = if (isOwner && documentId.isNotEmpty()) collaboration.invitationsOf(documentId, title) else emptyList()
    }
    // What each connection goes through (a relay, then a direct path...): looked at again and again
    LaunchedEffect(documentId, membership) {
        while (true) {
            routes = membership?.members.orEmpty().mapNotNull { member ->
                collaboration.routeOf(documentId, member.device)?.let { member.device to it }
            }.toMap()
            waiting = if (documentId.isEmpty()) emptyList() else collaboration.waitingOf(documentId)
            refusals = if (documentId.isEmpty()) emptyList() else collaboration.refusedOf(documentId)
            mailbox = if (documentId.isEmpty() || !collaboration.usesStore()) null else collaboration.mailboxOf(documentId)?.let {
                SharingMailbox(it.leftFor.size, it.newKeyMissing, it.missed, it.full)
            }
            delay(ROUTES_MS)
        }
    }
    val current = invitations.lastOrNull()
    LaunchedEffect(documentId, membership, version) {
        val found = if (documentId.isEmpty()) null else collaboration.accessOf(documentId)
        access = found
        val spaces = found?.sources.orEmpty().filterIsInstance<AccessSource.Space>()
        titles = spaces.associate { it.spaceId to collaboration.titleOfSpace(it.spaceId) }
        roots = spaces.associate { it.spaceId to collaboration.rootOfSpace(it.spaceId) }
        notPassedOn = if (documentId.isEmpty()) emptyList() else collaboration.notPassedOn(documentId).map { collaboration.titleOfSpace(it) }
    }
    LaunchedEffect(confirmStop) {
        sharedInside = if (confirmStop && folder != null && documentId.isNotEmpty()) collaboration.sharedInside(documentId) else emptyList()
    }
    // The source the dialog manages: the item's own sharing, else its innermost folder; the others read only
    val sources = access?.sources.orEmpty()
    val managed = sources.firstOrNull()
    fun titleOf(source: AccessSource): String? = (source as? AccessSource.Space)?.let { titles[it.spaceId] }
    val libraryName = stringResource(Res.string.sync_the_library)
    val libraryTitle = stringResource(Res.string.sync_library_title)
    fun nameOf(source: AccessSource): String = titleOf(source) ?: libraryName

    val state = SharingState(
        shared = membership != null,
        isOwner = isOwner,
        owner = membership?.memberOf(membership.owner)?.name.orEmpty(),
        invitation = current?.let { (grant, invitation) -> SharingInvitation(invitation.toLink(), grant.role, grant.approval) },
        requests = requests.filter { it.documentId == documentId }.map { SharingPerson(it.device, it.name, it.role, colorOf(it.device)) },
        members = membership?.members.orEmpty().map { member ->
            val me = member.device == collaboration.device
            val also = sources.drop(1).filter { it.membership.memberOf(member.device) != null }.map(::nameOf)
            SharingPerson(member.device, if (me) deviceName else member.name, member.role, colorOf(Replica.of(member.device)), me = me, route = routes[member.device], alsoThrough = also)
        },
        sources = sources.drop(1).filter { managed != null }.map { source ->
            val root = (source as? AccessSource.Space)?.let { roots[it.spaceId] }
            SharingSource(titleOf(source), source.membership.members.map { member ->
                val me = member.device == collaboration.device
                SharingPerson(member.device, if (me) deviceName else member.name, member.role, colorOf(Replica.of(member.device)), me = me)
            }, target = root?.let { ShareTarget.Folder(it.getOrNull(), titleOf(source) ?: libraryTitle) })
        },
        // Ending: the people of the other sources keep it; leaving: this device keeps it through the ones it is in
        stays = sources.drop(1).filter { managed != null && (isOwner || it.membership.memberOf(collaboration.device) != null) }.map(::nameOf),
        sharedInside = sharedInside,
        waiting = waiting.map { changes ->
            SharingWaiting(changes.reason, changes.device?.let { device -> access?.members?.firstOrNull { it.device == device }?.name })
        },
        refusals = refusals.map { changes ->
            SharingRefusal(changes.reason, changes.device?.let { device -> access?.members?.firstOrNull { it.device == device }?.name })
        },
        notPassedOn = notPassedOn,
        mailbox = mailbox,
        editorsShareInside = if (folder != null && isOwner && shareId != null) collaboration.editorsShareInside(documentId) else null,
        refusedBy = refusedBy?.getOrNull(),
        refusedByOwner = refusedBy != null,
        offline = !online,
        otherVersion = otherVersion,
        internet = internet.takeIf { collaboration.isInternetAvailable },
        kind = target.kind,
        refused = refused,
        // Before sharing only what stops everything
        problems = if (membership != null) problems else problems.filter { it.blocksEverything }
    )
    // The state as it is now, for the actions made once
    val latestState = rememberUpdatedState(state)
    val actions = remember(collaboration, documentId, target) {
        object : SharingActions {
            override fun invite(role: Role, approval: Boolean) {
                scope.launch {
                    // The invitation with other options takes the place of the current one
                    invitations.lastOrNull()?.let { (grant, _) -> collaboration.revokeInvitation(documentId, grant) }
                    if (folder != null) {
                        refused = collaboration.shareFolder(folder.folderId, title, role, approval) == null
                        refusedBy = if (refused) folder.folderId?.let { collaboration.refusedInside(it) } else null
                        shareId = collaboration.spaceOf(folder.folderId)
                    } else {
                        collaboration.share(documentId, title, role, approval)
                    }
                    version++
                }
            }

            override fun revoke() {
                val (grant, _) = invitations.lastOrNull() ?: return
                scope.launch {
                    collaboration.revokeInvitation(documentId, grant)
                    version++
                }
            }

            override fun answer(device: String, approve: Boolean) {
                collaboration.joinRequests.value.firstOrNull { it.documentId == documentId && it.device == device }
                    ?.let { collaboration.answer(it, approve) }
            }

            override fun setRole(device: String, role: Role) {
                scope.launch { collaboration.setRole(documentId, device, role) }
            }

            override fun remove(device: String) {
                // Still in another source: told first that they keep the item through it
                val person = latestState.value.members.firstOrNull { it.device == device }
                if (person != null && person.alsoThrough.isNotEmpty()) {
                    confirmRemove = person to person.alsoThrough
                    return
                }
                scope.launch { collaboration.removeMember(documentId, device) }
            }

            override fun open(target: ShareTarget) = onOpen(target)

            override fun setEditorsShareInside(editors: Boolean) {
                scope.launch {
                    collaboration.setEditorsShareInside(documentId, editors)
                    version++
                }
            }

            override fun stop() {
                confirmStop = true
            }

            override fun setInternet(settings: InternetSettings) {
                scope.launch {
                    collaboration.setInternet(settings)
                    version++
                }
            }

            override fun check() {
                check = CheckResult(null, started = true)
                scope.launch { check = collaboration.check() }
            }

            override fun close() = onDismiss()
        }
    }

    AdaptiveSheet(body = SheetBody.Fixed, onDismissRequest = onDismiss, maxWidth = if (state.invites) ShareDialogWidth else ShareDialogNarrowWidth) {
        ShareContent(
            state = state,
            actions = actions,
            name = name,
            deviceName = deviceName,
            onRename = {
                name = it.take(DeviceProfile.MAX_LENGTH)
                scope.launch { collaboration.rename(name) }
            },
            // A sheet on a phone; a dialog elsewhere, a narrow window too, with its close button
            compact = currentModalFrame() == ModalFrame.BottomSheet
        )
    }

    check?.let { CheckDialog(it.lan, it.started, it.internet, onDismiss = { check = null }) }

    confirmRemove?.let { (person, through) ->
        AdaptiveDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text(stringResource(Res.string.sync_remove), textAlign = TextAlign.Center) },
            text = {
                Text(stringResource(Res.string.sync_keeps_access, person.name, through.joinToString()), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            },
            confirmButton = {
                Button(onClick = {
                    confirmRemove = null
                    scope.launch { collaboration.removeMember(documentId, person.device) }
                }) { Text(stringResource(Res.string.sync_remove)) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text(stringResource(Res.string.sync_cancel)) } }
        )
    }

    if (confirmStop) {
        StopSharingDialog(
            isOwner = isOwner,
            stays = state.stays,
            sharedInside = sharedInside,
            onConfirm = {
                confirmStop = false
                scope.launch { collaboration.stopSharing(documentId) }
            },
            onDismiss = { confirmStop = false }
        )
    }
}

/**
 * Ending the sharing (the owner) or leaving the document (the others), asked first: each keeps a
 * copy. What stays is said: the other sources the item stays shared through ([stays]), for a
 * folder the items inside it with a sharing of their own ([sharedInside]).
 */
@Composable
private fun StopSharingDialog(isOwner: Boolean, stays: List<String>, sharedInside: List<String>, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val label = stringResource(if (isOwner) Res.string.sync_end_sharing else Res.string.sync_leave)
    AdaptiveDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(PageboardIcons.LogOut, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(label, textAlign = TextAlign.Center) },
        text = {
            val through = stays.takeIf { it.isNotEmpty() }?.joinToString()?.let {
                stringResource(if (isOwner) Res.string.sync_stays_through else Res.string.sync_keep_through, it)
            }
            val inside = sharedInside.takeIf { it.isNotEmpty() }?.let { stringResource(Res.string.sync_keep_own_sharing, it.joinToString()) }
            Text(
                listOfNotNull(stringResource(if (isOwner) Res.string.sync_end_confirm else Res.string.sync_leave_confirm), through, inside).joinToString(" "),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)
            ) { Text(label) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.sync_cancel)) } }
    )
}
