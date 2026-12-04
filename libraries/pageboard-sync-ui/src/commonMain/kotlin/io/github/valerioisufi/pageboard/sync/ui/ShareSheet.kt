package io.github.valerioisufi.pageboard.sync.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.alexzhirkevich.qrose.rememberQrCodePainter
import io.github.valerioisufi.pageboard.sync.RefusedChanges
import io.github.valerioisufi.pageboard.sync.WaitingChanges
import io.github.valerioisufi.pageboard.sync.protocol.InvitationKind
import io.github.valerioisufi.pageboard.sync.protocol.Role
import io.github.valerioisufi.pageboard.sync.protocol.Route
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.*
import io.github.valerioisufi.pageboard.ui.command.DesignMenu
import io.github.valerioisufi.pageboard.ui.command.MenuItem
import io.github.valerioisufi.pageboard.ui.components.DesignIconButton
import io.github.valerioisufi.pageboard.ui.components.OutlineButton
import io.github.valerioisufi.pageboard.ui.components.SegmentedChoice
import io.github.valerioisufi.pageboard.ui.components.TonalButton
import io.github.valerioisufi.pageboard.ui.theme.PageboardIcons
import io.github.valerioisufi.pageboard.ui.theme.InkPalette
import kotlin.math.abs
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * A device of a shared document as the sharing shows it: a member, or one asking to join with
 * [role]; [route]: what the connection with it goes through, `null` when not connected.
 */
internal data class SharingPerson(
    val device: String,
    val name: String,
    val role: Role,
    val color: Color,
    val me: Boolean = false,
    val route: Route? = null,
    /** The other sources it has the item through besides the one shown (see [SharingSource]), named. */
    val alsoThrough: List<String> = emptyList()
)

/**
 * Another source of the access to the item besides the one the dialog manages (see
 * `docs/plans/shared-access.md`): a shared folder around it ([title], `null` for the library), or,
 * for the dialog of a folder, the folders around it; its [people], read only here.
 */
internal data class SharingSource(
    val title: String?,
    val people: List<SharingPerson>,
    /** Its own sharing dialog, where it is managed and left; `null` when it is not in this library. */
    val target: ShareTarget.Folder? = null
)

/**
 * Changes of another device waiting on this one, and why (see `SyncEngine.waitingOf`): [name] is
 * the device that made them, when known.
 */
internal data class SharingWaiting(val reason: WaitingChanges.Reason, val name: String? = null)

/**
 * What the store of the changes kept for the devices offline does for the item (see
 * `SyncEngine.mailboxOf`): changes left for members not connected ([leftFor] of them), a new key
 * learned from the store and waiting for a connection, records dropped before they were read, the
 * store refusing what this device left.
 */
internal data class SharingMailbox(val leftFor: Int = 0, val newKeyMissing: Boolean = false, val missed: Boolean = false, val full: Boolean = false)

/**
 * Changes of another device refused here, and why (see `SyncEngine.refusedOf`): [name] is the
 * device that made them, when known.
 */
internal data class SharingRefusal(val reason: RefusedChanges.Reason, val name: String? = null)

/** The invitation of a document: its [link] (and its QR code), the [role] of who joins with it, whether the owner approves them first. */
internal data class SharingInvitation(val link: String, val role: Role, val approval: Boolean)

/**
 * What the sharing dialog shows of a document (gathered from the collaboration by the dialog).
 *
 * @param shared whether the document is shared; else the options of its first invitation.
 * @param owner the name of its owner.
 * @param invitation the invitation of the owner, `null` when revoked.
 * @param requests the devices waiting for the owner to let them in.
 * @param internet the synchronization over the internet of this device, `null` when the
 *   application does not give it.
 */
internal class SharingState(
    val shared: Boolean,
    val isOwner: Boolean,
    val owner: String,
    val invitation: SharingInvitation?,
    val requests: List<SharingPerson>,
    val members: List<SharingPerson>,
    val offline: Boolean,
    val otherVersion: Boolean,
    val internet: InternetSettings? = null,
    /** What is shared: a document, a folder or the library (see `docs/plans/shared-folders.md`). */
    val kind: InvitationKind = InvitationKind.DOCUMENT,
    /** Whether sharing the folder or the library was refused: it is in a shared folder, or holds one. */
    val refused: Boolean = false,
    /** Why the devices do not work together yet (see [SharingProblem]). */
    val problems: List<SharingProblem> = emptyList(),
    /** The other sources of the access to the item, innermost first (see [SharingSource]). */
    val sources: List<SharingSource> = emptyList(),
    /**
     * For the owner of a shared folder: whether its editors may share what is inside it too
     * (`null`: not asked here, see `docs/plans/shared-access.md`).
     */
    val editorsShareInside: Boolean? = null,
    /** Sharing was refused because the folder around it does not allow it: the name of that folder (`null` for the library). */
    val refusedBy: String? = null,
    /** Whether [refusedBy] is said (a refusal by the folder around it). */
    val refusedByOwner: Boolean = false,
    /** The other sources the item stays shared through when the one managed here ends or is left, named. */
    val stays: List<String> = emptyList(),
    /** For a folder or the library: the notes and folders inside it with a sharing of their own, which stay shared. */
    val sharedInside: List<String> = emptyList(),
    /** The changes of other devices waiting here, and why. */
    val waiting: List<SharingWaiting> = emptyList(),
    /** The changes of other devices refused here, and why. */
    val refusals: List<SharingRefusal> = emptyList(),
    /**
     * The shared folders this device only reads, which do not get from it what changed here or in
     * a folder inside them (see `SpaceLibrary.notPassedOn`), named (`null` for the library).
     */
    val notPassedOn: List<String?> = emptyList(),
    /** What the store of the changes kept for the devices offline does for it, `null` without a store. */
    val mailbox: SharingMailbox? = null
) {
    /** Whether the invitation is shown: to the owner, or before sharing. */
    val invites: Boolean get() = !shared || isOwner
}

/** What the user does in the sharing dialog, done by the dialog with the collaboration. */
internal interface SharingActions {
    /** Shares the document, or gives a new invitation in place of the current one, with [role] and [approval]. */
    fun invite(role: Role, approval: Boolean)

    /** Revokes the invitation: nobody joins with it anymore (the devices joined stay). */
    fun revoke()

    /** Lets in the device [device] asking to join, or refuses it. */
    fun answer(device: String, approve: Boolean)

    fun setRole(device: String, role: Role)

    fun remove(device: String)

    /** Ends the sharing (the owner) or leaves the document (the others), once confirmed. */
    fun stop()

    /** Works with the others over the internet or not, through the relay of [settings]. */
    fun setInternet(settings: InternetSettings) = Unit

    /** Checks the connection with the other devices now, and shows what works and what does not. */
    fun check() = Unit

    /** The owner of a shared folder lets its editors share what is inside it too, or not. */
    fun setEditorsShareInside(editors: Boolean) = Unit

    /** Shows the sharing of another source of the access instead (a folder around the item). */
    fun open(target: ShareTarget) = Unit

    fun close()
}

/** The widest sharing dialog: the invitation beside the people. */
internal val ShareDialogWidth: Dp = 860.dp

/** The sharing dialog without an invitation (a member who is not the owner). */
internal val ShareDialogNarrowWidth: Dp = 560.dp

/**
 * The sharing of a document: its title and what sharing does, the invitation (its QR code, its
 * link, the role of who joins and whether the owner approves them), who asks to join, who is on
 * the document with their roles, the name of this device, how to stop. The invitation beside the
 * people where it is wide, above them else (a phone).
 *
 * @param name the name chosen for this device ([deviceName] when empty).
 */
@Composable
internal fun ShareContent(
    state: SharingState,
    actions: SharingActions,
    name: String,
    deviceName: String,
    onRename: (String) -> Unit,
    compact: Boolean
) {
    // The options of the next invitation (the first one, or one after revoking)
    var role by remember { mutableStateOf(Role.EDITOR) }
    var approval by remember { mutableStateOf(false) }
    BoxWithConstraints {
        val wide = !compact && state.invites && maxWidth >= 720.dp
        Column(modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = if (compact) 16.dp else 0.dp)) {
            // On a phone what sharing does is said before sharing only
            ShareHeader(compact, explained = !compact || !state.shared, overInternet = state.internet?.enabled == true, kind = state.kind, onClose = actions::close)
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 20.dp)
            ) {
                val invitation: @Composable () -> Unit = {
                    InvitationCard(state, actions, role, approval, onRole = { role = it }, onApproval = { approval = it })
                }
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Box(modifier = Modifier.width(360.dp)) { invitation() }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Notices(state, actions)
                            People(state, actions, name, deviceName, onRename)
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Notices(state, actions)
                        // Who asks to join before the invitation, seen first
                        Requests(state, actions)
                        if (state.invites) invitation()
                        People(state, actions, name, deviceName, onRename, withRequests = false)
                    }
                }
            }
            ShareFooter(state, actions, compact, onShare = { actions.invite(role, approval) })
        }
    }
}

/**
 * "Share the document", what sharing does ([explained]: with the devices of the same network, or
 * wherever they are [overInternet]), the close button of the dialog.
 */
@Composable
private fun ShareHeader(compact: Boolean, explained: Boolean, overInternet: Boolean, kind: InvitationKind, onClose: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(
                    when (kind) {
                        InvitationKind.DOCUMENT -> Res.string.sync_share_title
                        InvitationKind.FOLDER -> Res.string.sync_share_folder_title
                        InvitationKind.LIBRARY -> Res.string.sync_share_library_title
                    }
                ),
                style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (explained) {
                Text(
                    stringResource(
                        when (kind) {
                            InvitationKind.DOCUMENT -> if (overInternet) Res.string.sync_share_explanation_internet else Res.string.sync_share_explanation
                            InvitationKind.FOLDER -> Res.string.sync_share_folder_explanation
                            InvitationKind.LIBRARY -> Res.string.sync_share_library_explanation
                        }
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (!compact) DesignIconButton(PageboardIcons.Close, stringResource(Res.string.sync_close), onClick = onClose)
    }
}

/**
 * Why the devices may not work together, and who invites when it is not this device; once shared,
 * the check of the connection.
 */
@Composable
private fun Notices(state: SharingState, actions: SharingActions) {
    if (state.refused) {
        val text = when {
            state.refusedByOwner -> stringResource(Res.string.sync_share_inside_refused, state.refusedBy ?: stringResource(Res.string.sync_the_library))
            state.kind == InvitationKind.LIBRARY -> stringResource(Res.string.sync_share_library_refused)
            else -> stringResource(Res.string.sync_share_folder_refused)
        }
        Notice(PageboardIcons.TriangleAlert, text, error = true)
    }
    if (state.shared && !state.isOwner) {
        Notice(PageboardIcons.Info, stringResource(Res.string.sync_invite_owner_only, state.owner))
    }
    if (state.shared && state.offline) {
        Notice(PageboardIcons.WifiOff, stringResource(Res.string.sync_no_network))
    }
    if (state.otherVersion) {
        Notice(PageboardIcons.TriangleAlert, stringResource(Res.string.sync_other_version), error = true)
    }
    ProblemNotices(state.problems)
    for (waiting in state.waiting.distinct()) {
        val text = when (waiting.reason) {
            WaitingChanges.Reason.DEVICES_DISAGREE -> stringResource(Res.string.sync_waiting_disagree)
            WaitingChanges.Reason.EARLIER_MISSING -> stringResource(Res.string.sync_waiting_earlier, waiting.name ?: stringResource(Res.string.sync_device_unnamed))
            WaitingChanges.Reason.UNKNOWN_DEVICE -> stringResource(Res.string.sync_waiting_unknown)
        }
        Notice(PageboardIcons.Info, text)
    }
    for (refusal in state.refusals.distinct()) {
        val name = refusal.name ?: stringResource(Res.string.sync_device_unnamed)
        val text = when (refusal.reason) {
            RefusedChanges.Reason.NOT_ALLOWED -> stringResource(Res.string.sync_refused_not_allowed, name)
            RefusedChanges.Reason.NOT_ADMITTED -> stringResource(Res.string.sync_refused_not_admitted, name)
            RefusedChanges.Reason.CLOCK_AHEAD -> stringResource(Res.string.sync_refused_clock, name)
            RefusedChanges.Reason.CLOCK_AHEAD_THERE -> stringResource(Res.string.sync_refused_clock_there, name)
        }
        Notice(PageboardIcons.TriangleAlert, text)
    }
    state.mailbox?.let { mailbox ->
        if (mailbox.full) Notice(PageboardIcons.TriangleAlert, stringResource(Res.string.sync_store_full))
        if (mailbox.newKeyMissing) Notice(PageboardIcons.Info, stringResource(Res.string.sync_store_new_key))
        if (mailbox.missed) Notice(PageboardIcons.Info, stringResource(Res.string.sync_store_missed))
        if (mailbox.leftFor > 0 && !mailbox.full) Notice(PageboardIcons.Info, stringResource(Res.string.sync_store_left))
    }
    for (folder in state.notPassedOn.distinct()) {
        Notice(PageboardIcons.Info, stringResource(Res.string.sync_not_passed_on, folder ?: stringResource(Res.string.sync_the_library)))
    }
    if (state.shared && !state.offline) {
        TextButton(onClick = actions::check) { Text(stringResource(Res.string.sync_check)) }
    }
}

/** A message in a box: the secondary container, or the one of the errors. */
@Composable
internal fun Notice(icon: ImageVector, text: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val container = if (error) colors.errorContainer else colors.secondaryContainer
    val content = if (error) colors.onErrorContainer else colors.onSecondaryContainer
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(container, RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = content)
    }
}

/**
 * The invitation on its card: its QR code and its link with their actions (copy, revoke); the
 * role of who joins and whether the owner approves them (changed: a new invitation in its place).
 * Revoked, or before sharing, the options of the next one.
 */
@Composable
private fun InvitationCard(
    state: SharingState,
    actions: SharingActions,
    role: Role,
    approval: Boolean,
    onRole: (Role) -> Unit,
    onApproval: (Boolean) -> Unit
) {
    val invitation = state.invitation
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(24.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(stringResource(Res.string.sync_share_link), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        if (invitation != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                // Dark on white in both themes, as the cameras read it best
                Image(
                    painter = rememberQrCodePainter(invitation.link),
                    contentDescription = stringResource(Res.string.sync_qr_code),
                    modifier = Modifier
                        .size(168.dp)
                        .background(Color.White, RoundedCornerShape(12.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                        .padding(9.dp)
                )
                Text(stringResource(Res.string.sync_scan_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LinkField(invitation.link)
        } else if (state.shared) {
            Text(stringResource(Res.string.sync_no_invitation), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(Res.string.sync_joining_as), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SegmentedChoice(
                options = listOf(Role.EDITOR, Role.READER),
                selected = invitation?.role ?: role,
                label = { stringResource(roleLabel(it)) },
                icon = { if (it == Role.READER) PageboardIcons.Eye else PageboardIcons.Pencil },
                onSelect = { if (invitation != null) actions.invite(it, invitation.approval) else onRole(it) }
            )
        }
        ApprovalSwitch(
            checked = invitation?.approval ?: approval,
            onCheckedChange = { if (invitation != null) actions.invite(invitation.role, it) else onApproval(it) }
        )

        if (invitation != null) {
            @Suppress("DEPRECATION") // The Clipboard API has no common plain text entry
            val clipboard = LocalClipboardManager.current
            var copied by remember(invitation.link) { mutableStateOf(false) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TonalButton(onClick = {
                    clipboard.setText(AnnotatedString(invitation.link))
                    copied = true
                }) {
                    Icon(if (copied) PageboardIcons.Check else PageboardIcons.Copy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(if (copied) Res.string.sync_link_copied else Res.string.sync_copy_link))
                }
                TextButton(onClick = actions::revoke) { Text(stringResource(Res.string.sync_revoke_invitation)) }
            }
        } else if (state.shared) {
            TonalButton(onClick = { actions.invite(role, approval) }) {
                Icon(PageboardIcons.QrCode, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(Res.string.sync_new_invitation))
            }
        }
    }
}

/** The link of the invitation in its field, copied by the button at its end. */
@Composable
private fun LinkField(link: String) {
    @Suppress("DEPRECATION") // The Clipboard API has no common plain text entry
    val clipboard = LocalClipboardManager.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp))
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(link, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        DesignIconButton(PageboardIcons.Copy, stringResource(Res.string.sync_copy_link), onClick = { clipboard.setText(AnnotatedString(link)) })
    }
}

/** "Approve who joins" and its switch. */
@Composable
private fun ApprovalSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .toggleable(value = checked, role = SemanticsRole.Switch, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(Res.string.sync_approval), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = null,
            thumbContent = if (checked) {
                { Icon(PageboardIcons.Check, contentDescription = null, modifier = Modifier.size(SwitchDefaults.IconSize)) }
            } else null
        )
    }
}

/** Who asks to join, who is on the document, the name of this device. */
@Composable
private fun People(
    state: SharingState,
    actions: SharingActions,
    name: String,
    deviceName: String,
    onRename: (String) -> Unit,
    withRequests: Boolean = true
) {
    if (withRequests) Requests(state, actions)
    if (state.shared) {
        Text(stringResource(Res.string.sync_participants), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            for (member in state.members) MemberRow(member, ownerView = state.isOwner, actions = actions)
        }
        if (state.members.size <= 1 && state.sources.all { it.people.isEmpty() }) {
            Text(stringResource(Res.string.sync_nobody), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // The other sources of the access, read only here: managed (and left) in their own dialogs
        for (source in state.sources) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    source.title?.let { stringResource(Res.string.sync_through_folder, it) } ?: stringResource(Res.string.sync_through_library),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                source.target?.let { target -> TextButton(onClick = { actions.open(target) }) { Text(stringResource(Res.string.sync_open)) } }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (person in source.people) MemberRow(person, ownerView = false, actions = actions)
            }
        }
        state.editorsShareInside?.let { editors -> InsideChoice(editors, actions::setEditorsShareInside) }
    }
    OutlinedTextField(
        value = name,
        onValueChange = onRename,
        label = { Text(stringResource(Res.string.sync_your_name)) },
        placeholder = { Text(deviceName) },
        singleLine = true,
        supportingText = { Text(stringResource(Res.string.sync_your_name_hint)) },
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    )
    state.internet?.let { settings -> InternetSection(settings, actions::setInternet) }
}

/**
 * Working with the others over the internet: its switch, then the relay (its address and its
 * access token), used once confirmed; without a relay of its own, the public relays of the engine
 * (said under the field).
 */
@Composable
private fun InternetSection(settings: InternetSettings, onChange: (InternetSettings) -> Unit) {
    var relay by remember(settings) { mutableStateOf(settings.relay) }
    var token by remember(settings) { mutableStateOf(settings.token) }
    var store by remember(settings) { mutableStateOf(settings.store) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .toggleable(value = settings.enabled, role = SemanticsRole.Switch, onValueChange = { onChange(settings.copy(enabled = it)) }),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(PageboardIcons.Globe, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(Res.string.sync_internet), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(Res.string.sync_internet_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(
                checked = settings.enabled,
                onCheckedChange = null,
                thumbContent = if (settings.enabled) {
                    { Icon(PageboardIcons.Check, contentDescription = null, modifier = Modifier.size(SwitchDefaults.IconSize)) }
                } else null
            )
        }
        if (!settings.enabled) return@Column
        OutlinedTextField(
            value = relay,
            onValueChange = { relay = it.trim() },
            label = { Text(stringResource(Res.string.sync_relay)) },
            placeholder = { Text("relay.example.com") },
            singleLine = true,
            supportingText = { Text(stringResource(if (relay.isBlank()) Res.string.sync_relay_public else Res.string.sync_relay_hint)) },
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it.trim() },
            label = { Text(stringResource(Res.string.sync_relay_token)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        // The store beside a relay of one's own (the public relays have none)
        if (relay.isNotBlank()) {
            OutlinedTextField(
                value = store,
                onValueChange = { store = it.trim() },
                label = { Text(stringResource(Res.string.sync_store)) },
                singleLine = true,
                supportingText = { Text(stringResource(if (store.isBlank()) Res.string.sync_store_none else Res.string.sync_store_hint)) },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (relay != settings.relay || token != settings.token || store != settings.store) {
            TonalButton(onClick = { onChange(settings.copy(relay = relay, token = token, store = if (relay.isBlank()) "" else store)) }, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(Res.string.sync_relay_use))
            }
        }
    }
}

/** The devices asking to join, let in or refused by the owner. */
@Composable
private fun Requests(state: SharingState, actions: SharingActions) {
    for (request in state.requests) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.tertiaryContainer, RoundedCornerShape(18.dp))
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MemberAvatar(request.name, request.color)
            Text(
                stringResource(Res.string.sync_request_short, request.name, stringResource(roleLabel(request.role))),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { actions.answer(request.device, approve = false) }) { Text(stringResource(Res.string.sync_refuse)) }
            Button(onClick = { actions.answer(request.device, approve = true) }) { Text(stringResource(Res.string.sync_approve)) }
        }
    }
}

/**
 * A member of the document: its avatar, its name and its role; the crown of the owner; seen by the
 * owner, the menu changing the role of the others or removing them.
 */
@Composable
private fun MemberRow(member: SharingPerson, ownerView: Boolean, actions: SharingActions) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        MemberAvatar(member.name, member.color)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                if (member.me) stringResource(Res.string.sync_you, member.name) else member.name,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val route = member.route?.let { routeLabel(it) }?.let { stringResource(it) }
            val also = member.alsoThrough.takeIf { it.isNotEmpty() }?.let { stringResource(Res.string.sync_also_through, it.joinToString()) }
            Text(
                listOfNotNull(stringResource(roleLabel(member.role)), also, route).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        when {
            member.role == Role.OWNER -> Icon(
                PageboardIcons.Crown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.padding(end = 8.dp).size(18.dp)
            )
            ownerView && !member.me -> MemberMenu(member, actions)
        }
    }
}

/** The choice of the owner of a shared folder: who may share what is inside it, besides itself. */
@Composable
private fun InsideChoice(editors: Boolean, onChange: (Boolean) -> Unit) {
    Text(stringResource(Res.string.sync_who_shares_inside), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SegmentedChoice(
        options = listOf(false, true),
        selected = editors,
        label = { stringResource(if (it) Res.string.sync_editors_too else Res.string.sync_only_me) },
        onSelect = onChange,
        modifier = Modifier.fillMaxWidth()
    )
}

/** The menu of a member for the owner: reading only or editing, removing it from the document. */
@Composable
private fun MemberMenu(member: SharingPerson, actions: SharingActions) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        DesignIconButton(PageboardIcons.MoreHorizontal, member.name, onClick = { expanded = true }, selected = expanded)
        DesignMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val other = if (member.role == Role.READER) Role.EDITOR else Role.READER
            MenuItem(
                text = stringResource(if (other == Role.READER) Res.string.sync_make_reader else Res.string.sync_make_editor),
                icon = rememberVectorPainter(if (other == Role.READER) PageboardIcons.Eye else PageboardIcons.Pencil),
                onClick = {
                    expanded = false
                    actions.setRole(member.device, other)
                }
            )
            MenuItem(
                text = stringResource(Res.string.sync_remove),
                icon = rememberVectorPainter(PageboardIcons.LogOut),
                destructive = true,
                onClick = {
                    expanded = false
                    actions.remove(member.device)
                }
            )
        }
    }
}

/**
 * The bottom of the dialog: before sharing, cancel and share; then stopping (ending the sharing,
 * the owner; leaving the document, the others) and close.
 */
@Composable
private fun ShareFooter(state: SharingState, actions: SharingActions, compact: Boolean, onShare: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
    ) {
        if (!state.shared) {
            TextButton(onClick = actions::close) { Text(stringResource(Res.string.sync_cancel)) }
            Button(onClick = onShare) {
                Icon(PageboardIcons.UserPlus, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(Res.string.sync_share))
            }
            return@Row
        }
        val stop = stringResource(if (state.isOwner) Res.string.sync_end_sharing else Res.string.sync_leave)
        if (compact) {
            OutlineButton(onClick = actions::stop, contentColor = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f)) {
                Icon(PageboardIcons.LogOut, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stop, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else {
            TextButton(onClick = actions::stop) {
                Icon(PageboardIcons.LogOut, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stop, color = MaterialTheme.colorScheme.error)
            }
            Spacer(modifier = Modifier.weight(1f))
        }
        Button(onClick = actions::close) { Text(stringResource(Res.string.sync_close)) }
    }
}

/** The avatar of a device: the initials of its [name] on its [color], ringed by [ring] when given (avatars overlapping). */
@Composable
internal fun MemberAvatar(name: String, color: Color, size: Dp = 32.dp, ring: Color? = null) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .then(if (ring != null) Modifier.border(2.dp, ring, CircleShape) else Modifier)
            .padding(if (ring != null) 1.dp else 0.dp)
            .background(color, CircleShape)
    ) {
        Text(initialsOf(name), style = MaterialTheme.typography.labelMedium, color = Color.White, maxLines = 1)
    }
}

/** "Marta’s iPad": "MI"; the first letters of the first two words. */
internal fun initialsOf(name: String): String =
    name.split(' ', '-', '_').filter { it.isNotBlank() }.take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "?" }

/** What a connection goes through, as the participants show it; `null` when not known. */
internal fun routeLabel(route: Route): StringResource? = when (route) {
    Route.LOCAL_NETWORK -> Res.string.sync_route_local
    Route.INTERNET_DIRECT -> Res.string.sync_route_direct
    Route.INTERNET_RELAYED -> Res.string.sync_route_relayed
    Route.UNKNOWN -> null
}

internal fun roleLabel(role: Role): StringResource = when (role) {
    Role.OWNER -> Res.string.sync_role_owner
    Role.EDITOR -> Res.string.sync_role_editor
    Role.READER -> Res.string.sync_role_reader
}

/** The colors of the devices: the inks of the design, then a few more. */
private val palette = listOf(
    InkPalette.Green, InkPalette.Violet, InkPalette.Blue, InkPalette.Orange,
    InkPalette.Red, InkPalette.Guide, Color(0xFF00897B), Color(0xFF6D4C41)
)

/** The color of the device [replica], the same on every device. */
internal fun colorOf(replica: String): Color = palette[abs(replica.fold(0) { hash, char -> 31 * hash + char.code } % palette.size)]
