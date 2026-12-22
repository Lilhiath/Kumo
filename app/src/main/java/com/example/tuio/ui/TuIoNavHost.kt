package com.example.tuio.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import android.net.Uri
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.tuio.AppContainer
import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.VerificationMethod
import com.example.tuio.invite.Invite
import com.example.tuio.net.TuIoService
import com.example.tuio.ui.chat.ChatScreen
import com.example.tuio.ui.chat.ChatViewModel
import com.example.tuio.ui.components.appContainer
import com.example.tuio.ui.contacts.AddContactScreen
import com.example.tuio.ui.contacts.ConfirmContactScreen
import com.example.tuio.ui.contacts.ContactDetailScreen
import com.example.tuio.ui.contacts.ContactViewModel
import com.example.tuio.ui.contacts.InviteViewModel
import com.example.tuio.ui.contacts.MyQrScreen
import com.example.tuio.ui.contacts.ShareInviteScreen
import com.example.tuio.ui.guide.GuideScreen
import com.example.tuio.ui.home.ArchivedChatsScreen
import com.example.tuio.ui.home.HomeScreen
import com.example.tuio.ui.home.HomeViewModel
import com.example.tuio.ui.settings.BlockedUsersScreen
import com.example.tuio.ui.settings.LockScreen
import com.example.tuio.ui.settings.SettingsScreen
import com.example.tuio.ui.settings.StorageScreen
import com.example.tuio.ui.settings.StorageViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object Routes {
    const val HOME = "home"
    const val GUIDE = "guide"
    const val SETTINGS = "settings"
    const val STORAGE = "storage"
    const val BLOCKED = "blocked"
    const val LINKED_DEVICES = "linked_devices"
    const val ARCHIVED = "archived"
    const val ADD = "add"
    const val MY_QR = "myqr/{mode}"
    const val SHARE = "share/{mode}"
    const val CONFIRM = "confirm/{payload}/{method}?name={name}&phone={phone}"
    const val CHAT = "chat/{id}?select={select}&focus={focus}"
    const val STARRED = "starred"
    const val CONTACT = "contact/{id}"
    const val MEDIA = "media/{id}"
    const val NEW_GROUP = "newgroup"
    const val SHARE_IN = "sharein"

    fun confirm(invite: Invite, method: VerificationMethod, name: String? = null, phone: String? = null) =
        "confirm/${invite.encode()}/${method.name}?name=${Uri.encode(name.orEmpty())}&phone=${Uri.encode(phone.orEmpty())}"
}

/**
 * UI root.
 * - On first launch shows the full guide + identity creation.
 * - Afterwards, the guide stays reachable from Menu → "Guide and security".
 * - If app lock is on, nothing is visible before authentication.
 */
@Composable
fun TuIoRoot(
    pendingInviteLink: String?,
    onInviteLinkConsumed: () -> Unit,
    pendingChatId: Long?,
    onChatConsumed: () -> Unit,
) {
    val container = appContainer()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ready by produceState<Boolean?>(null) {
        container.settings.onboardingDone
            .map { done -> done && withContext(Dispatchers.Default) { container.identity.hasIdentity } }
            .collect { value = it }
    }
    // Any lock: the phone's (fingerprint / face) and/or Kumo's PIN.
    val lockEnabled by container.appLock.active.collectAsStateWithLifecycle()
    val systemLock by container.appLock.enabled.collectAsStateWithLifecycle()
    val locked by container.appLock.locked.collectAsStateWithLifecycle()
    val decoy by container.appLock.decoy.collectAsStateWithLifecycle()

    when (ready) {
        null -> Unit // caricamento (pochi millisecondi)
        false -> {
            // First launch: terms of use first (only once), then the guide and the name.
            val termsAccepted by container.settings.termsAccepted.collectAsStateWithLifecycle(initialValue = null)
            when (termsAccepted) {
                null -> Unit
                false -> com.example.tuio.ui.guide.TermsScreen { scope.launch { container.settings.setTermsAccepted() } }
                true -> GuideScreen(onboarding = true) { name ->
                    scope.launch {
                        withContext(Dispatchers.Default) { container.identity.createIfMissing(name) }
                        container.settings.setOnboardingDone()
                    }
                }
            }
        }
        true -> {
            // Starts the P2P connection (Tor + listening ports) as a foreground service.
            LaunchedEffect(Unit) { TuIoService.start(context) }
            val callState by container.calls.state.collectAsStateWithLifecycle()
            val bannerVisible = com.example.tuio.ui.call.callBannerVisible()
            androidx.compose.foundation.layout.Column {
            com.example.tuio.ui.call.CallBanner()
            androidx.compose.foundation.layout.Box(
                androidx.compose.ui.Modifier.weight(1f).then(
                    // With the call bar at the top, the status bar space is already taken.
                    if (bannerVisible) androidx.compose.ui.Modifier.consumeWindowInsets(androidx.compose.foundation.layout.WindowInsets.statusBars)
                    else androidx.compose.ui.Modifier
                ),
            ) {
            when {
                lockEnabled == null -> Unit
                // During a call Kumo's lock waits (no fingerprint prompt over the call):
                // it unlocks when the call ends.
                lockEnabled == true && locked && callState !is com.example.tuio.net.CallState.Idle ->
                    androidx.compose.material3.Surface(androidx.compose.ui.Modifier.fillMaxSize()) { }
                lockEnabled == true && locked -> LockScreen(systemLock = systemLock == true) {
                    container.appLock.authenticate(context as FragmentActivity)
                }
                // Anti-coercion PIN: an empty Kumo. Links, notifications and shares from other
                // apps are ignored (they would lead to real chats).
                decoy -> {
                    LaunchedEffect(pendingInviteLink, pendingChatId) {
                        if (pendingInviteLink != null) onInviteLinkConsumed()
                        if (pendingChatId != null) onChatConsumed()
                    }
                    DecoyNavHost()
                }
                else -> {
                    val nav = rememberNavController()
                    LaunchedEffect(pendingInviteLink) {
                        val link = pendingInviteLink ?: return@LaunchedEffect
                        // A computer's pairing QR opened with the camera: Linked computers asks to confirm.
                        com.example.tuio.link.LinkProtocol.Qr.parse(link)?.let { qr ->
                            onInviteLinkConsumed()
                            com.example.tuio.ui.settings.PendingPairing.qr.value = qr
                            nav.navigate(Routes.LINKED_DEVICES) { launchSingleTop = true }
                            return@LaunchedEffect
                        }
                        val invite = Invite.parse(link) ?: return@LaunchedEffect
                        onInviteLinkConsumed()
                        if (!container.repository.isOwnInvite(invite)) {
                            nav.navigate(Routes.confirm(invite, VerificationMethod.NONE))
                        }
                    }
                    LaunchedEffect(pendingChatId) {
                        val id = pendingChatId ?: return@LaunchedEffect
                        onChatConsumed()
                        nav.navigate("chat/$id") { popUpTo(Routes.HOME) }
                    }
                    // "Share → Kumo" from another app: pick the chat (only with the app unlocked).
                    val share by container.pendingShare.collectAsStateWithLifecycle()
                    LaunchedEffect(share != null) {
                        if (share != null) nav.navigate(Routes.SHARE_IN) { launchSingleTop = true }
                    }
                    MainNavHost(nav, container)
                }
            }
            }
            }
            // Ongoing / incoming call: screen on top of everything, even above Kumo's lock.
            // (Never in the empty Kumo: there calls don't ring and no real name may appear.)
            if (!decoy) com.example.tuio.ui.call.CallOverlay()
        }
    }
}

/** Navigation of the empty Kumo: home, guide and the restricted settings only. */
@Composable
private fun DecoyNavHost() {
    var screen by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf("home") }
    androidx.activity.compose.BackHandler(enabled = screen != "home") { screen = "home" }
    when (screen) {
        "guide" -> GuideScreen(onboarding = false) { screen = "home" }
        "settings" -> SettingsScreen(
            onBack = { screen = "home" },
            onOpenGuide = { screen = "guide" },
            onOpenStorage = {},
            onOpenBlocked = {},
            onOpenArchived = {},
            restricted = true,
        )
        else -> com.example.tuio.ui.home.DecoyHome(onOpenGuide = { screen = "guide" }, onOpenSettings = { screen = "settings" })
    }
}

@Composable
private fun MainNavHost(nav: NavHostController, container: AppContainer) {
    val repo = container.repository
    val back: () -> Unit = { nav.popBackStack() }

    NavHost(
        navController = nav,
        startDestination = Routes.HOME,
        enterTransition = Motion.enter,
        exitTransition = Motion.exit,
        popEnterTransition = Motion.popEnter,
        popExitTransition = Motion.popExit,
    ) {
        composable(Routes.HOME) {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val vaultName = androidx.compose.ui.res.stringResource(com.example.tuio.R.string.vault_name)
            HomeScreen(
                viewModel = viewModel { HomeViewModel(repo, container.connections, container.settings) },
                onOpenChat = { nav.navigate("chat/$it") },
                onAddContact = { nav.navigate(Routes.ADD) },
                onOpenGuide = { nav.navigate(Routes.GUIDE) },
                onOpenSettings = { nav.navigate(Routes.SETTINGS) },
                onOpenStorage = { nav.navigate(Routes.STORAGE) },
                onOpenContact = { nav.navigate("contact/$it") },
                onSelectMessages = { nav.navigate("chat/$it?select=true") },
                onNewGroup = { nav.navigate(Routes.NEW_GROUP) },
                onOpenStarred = { nav.navigate(Routes.STARRED) },
                onOpenMessage = { chatId, messageId -> nav.navigate("chat/$chatId?focus=$messageId") },
                onOpenLinkedDevices = { nav.navigate(Routes.LINKED_DEVICES) },
                // The Vault is created on first use and opens like a chat.
                onOpenVault = {
                    scope.launch {
                        val id = repo.ensureVault(vaultName)
                        nav.navigate("chat/$id")
                    }
                },
            )
            // After an error: ask (once) whether to send the log. Nothing is sent without a yes.
            com.example.tuio.ui.settings.CrashReportPrompt()
        }
        composable(Routes.GUIDE) {
            GuideScreen(onboarding = false) { back() }
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = back,
                onOpenGuide = { nav.navigate(Routes.GUIDE) },
                onOpenStorage = { nav.navigate(Routes.STORAGE) },
                onOpenBlocked = { nav.navigate(Routes.BLOCKED) },
                onOpenArchived = { nav.navigate(Routes.ARCHIVED) },
                onOpenLinkedDevices = { nav.navigate(Routes.LINKED_DEVICES) },
            )
        }
        composable(Routes.LINKED_DEVICES) {
            com.example.tuio.ui.settings.LinkedDevicesScreen(onBack = back)
        }
        composable(Routes.BLOCKED) {
            BlockedUsersScreen(onBack = back)
        }
        composable(Routes.ARCHIVED) {
            ArchivedChatsScreen(
                viewModel = viewModel { HomeViewModel(repo, container.connections, container.settings, archived = true) },
                onBack = back,
                onOpenChat = { nav.navigate("chat/$it") },
                onOpenContact = { nav.navigate("contact/$it") },
                onSelectMessages = { nav.navigate("chat/$it?select=true") },
            )
        }
        composable(Routes.STORAGE) {
            StorageScreen(viewModel = viewModel { StorageViewModel(repo) }, onBack = back)
        }
        composable(Routes.ADD) {
            AddContactScreen(
                viewModel = viewModel { InviteViewModel(repo) },
                onBack = back,
                onShowMyQr = { nav.navigate("myqr/${it.name}") },
                onShareInvite = { nav.navigate("share/${it.name}") },
                onInviteFound = { invite, method -> nav.navigate(Routes.confirm(invite, method)) },
            )
        }
        composable(Routes.MY_QR) { entry ->
            MyQrScreen(
                mode = entry.modeArg(),
                viewModel = viewModel { InviteViewModel(repo) },
                onBack = back,
                onInviteScanned = { nav.navigate(Routes.confirm(it, VerificationMethod.QR_IN_PERSON)) },
            )
        }
        composable(Routes.SHARE) { entry ->
            ShareInviteScreen(
                entry.modeArg(),
                viewModel { InviteViewModel(repo) },
                back,
                // "Back to chats" after sending: no more repeated Back presses.
                onDone = { nav.popBackStack(Routes.HOME, inclusive = false) },
            )
        }
        composable(
            Routes.CONFIRM,
            arguments = listOf(
                navArgument("name") { type = NavType.StringType; defaultValue = "" },
                navArgument("phone") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val args = entry.arguments
            ConfirmContactScreen(
                invite = Invite.parse(Invite.SCHEME_PREFIX + args?.getString("payload").orEmpty()),
                method = runCatching { VerificationMethod.valueOf(args?.getString("method")!!) }
                    .getOrDefault(VerificationMethod.NONE),
                initialName = args?.getString("name").orEmpty(),
                initialPhone = args?.getString("phone").orEmpty(),
                viewModel = viewModel { InviteViewModel(repo) },
                onBack = back,
                onSaved = { id -> nav.navigate("chat/$id") { popUpTo(Routes.HOME) } },
            )
        }
        composable(
            Routes.CHAT,
            arguments = listOf(
                navArgument("select") { type = NavType.BoolType; defaultValue = false },
                navArgument("focus") { type = NavType.LongType; defaultValue = -1L },
            ),
        ) { entry ->
            val id = entry.idArg()
            ChatScreen(
                viewModel = viewModel {
                    ChatViewModel(repo, container.attachments, container.connections, container.notifier, container.readReceipts, container::autoDownload, id)
                },
                onBack = back,
                onOpenContact = { nav.navigate("contact/$id") },
                onReconnect = { nav.navigate(Routes.ADD) },
                onOpenMedia = { nav.navigate("media/$id") },
                startInSelection = entry.arguments?.getBoolean("select") == true,
                focusMessageId = entry.arguments?.getLong("focus")?.takeIf { it > 0 },
                onOpenChat = { chatId, text ->
                    container.pendingDraft.value = chatId to text
                    nav.navigate("chat/$chatId")
                },
            )
        }
        composable(Routes.STARRED) {
            com.example.tuio.ui.home.StarredScreen(
                onBack = back,
                onOpenMessage = { chatId, messageId -> nav.navigate("chat/$chatId?focus=$messageId") },
            )
        }
        composable(Routes.SHARE_IN) {
            com.example.tuio.ui.share.ShareTargetScreen { chatId ->
                if (chatId != null) nav.navigate("chat/$chatId") { popUpTo(Routes.HOME) }
                else nav.popBackStack()
            }
        }
        composable(Routes.NEW_GROUP) {
            com.example.tuio.ui.groups.NewGroupScreen(
                viewModel = viewModel { com.example.tuio.ui.groups.NewGroupViewModel(repo) },
                onBack = back,
                onCreated = { id -> nav.navigate("chat/$id") { popUpTo(Routes.HOME) } },
            )
        }
        composable(Routes.CONTACT) { entry ->
            val id = entry.idArg()
            // The same sheet for contacts and groups: chosen by chat type.
            val isGroup by produceState<Boolean?>(null, id) { value = repo.getContact(id)?.isGroup ?: false }
            when (isGroup) {
                null -> Unit
                true -> com.example.tuio.ui.groups.GroupInfoScreen(
                    viewModel = viewModel { com.example.tuio.ui.groups.GroupViewModel(repo, id) },
                    onBack = back,
                    onDeleted = { nav.popBackStack(Routes.HOME, inclusive = false) },
                    onOpenMedia = { nav.navigate("media/$id") },
                    onSelectMessages = { nav.navigate("chat/$id?select=true") { popUpTo(Routes.HOME) } },
                )
                false -> ContactDetailScreen(
                    viewModel = viewModel { ContactViewModel(repo, id) },
                    onBack = back,
                    onDeleted = { nav.popBackStack(Routes.HOME, inclusive = false) },
                    onOpenMedia = { nav.navigate("media/$id") },
                    // Reopens the chat with the selection active (replaces the open one, no duplicates).
                    onSelectMessages = { nav.navigate("chat/$id?select=true") { popUpTo(Routes.HOME) } },
                )
            }
        }
        composable(Routes.MEDIA) { entry ->
            val id = entry.idArg()
            com.example.tuio.ui.chat.MediaScreen(
                viewModel = viewModel { com.example.tuio.ui.chat.MediaViewModel(repo, container.attachments, id) },
                onBack = back,
            )
        }
    }
}

private fun NavBackStackEntry.modeArg(): ConnectionMode =
    runCatching { ConnectionMode.valueOf(arguments?.getString("mode")!!) }.getOrDefault(ConnectionMode.FAST)

private fun NavBackStackEntry.idArg(): Long =
    arguments?.getString("id")?.toLongOrNull() ?: -1L
