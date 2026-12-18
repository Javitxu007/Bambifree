package com.shieldstream.tv

import androidx.compose.runtime.Composable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.intro.ResumeIntro
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import com.shieldstream.tv.settings.phoneconfig.AuthorizedLibrary
import com.shieldstream.tv.settings.phoneconfig.AuthorizedLibraryEntry
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.shieldstream.tv.model.RamTestSources
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.shieldstream.tv.details.DetailsScreen
import com.shieldstream.tv.details.PersonScreen
import com.shieldstream.tv.domain.EpisodeTarget
import com.shieldstream.tv.domain.SelectedContentHolder
import com.shieldstream.tv.home.MainScreen
import com.shieldstream.tv.intro.IntroReveal
import com.shieldstream.tv.intro.IntroScreen
import com.shieldstream.tv.intro.IntroViewModel
import com.shieldstream.tv.intro.ProfileLoadingScreen
import com.shieldstream.tv.model.Lang
import com.shieldstream.tv.player.PlayerScreen
import com.shieldstream.tv.settings.AddonsScreen
import com.shieldstream.tv.settings.SettingsScreen
import com.shieldstream.tv.settings.SetupGateViewModel
import com.shieldstream.tv.settings.SetupScreen
import com.shieldstream.tv.settings.profiles.ProfileEditScreen
import com.shieldstream.tv.settings.profiles.ProfileEditViewModel
import com.shieldstream.tv.settings.profiles.ProfilePickerScreen
import com.shieldstream.tv.settings.profiles.ProfilesViewModel
import com.shieldstream.tv.settings.profiles.TraktConnectScreen
import com.shieldstream.tv.settings.requests.RequestsScreen
import com.shieldstream.tv.settings.phoneconfig.PhoneConfigMode
import com.shieldstream.tv.settings.phoneconfig.PhoneConfigScreen
import com.shieldstream.tv.settings.update.UpdatePrompt
import com.shieldstream.tv.ui.component.restartApp
import com.shieldstream.tv.watchnext.WatchNextNavigationViewModel
import com.shieldstream.tv.watchnext.WatchNextRequest
import kotlinx.coroutines.flow.StateFlow

@Composable
fun AppNavHost(
    holder: SelectedContentHolder,
    onExit: () -> Unit,
    watchNextRequest: StateFlow<WatchNextRequest?>,
    onWatchNextHandled: (WatchNextRequest) -> Unit,
    resumeIntro: StateFlow<ResumeIntro?>,
    onResumeIntroDone: (ResumeIntro) -> Unit,
) {
    val navController = rememberNavController()
    val gate: SetupGateViewModel = hiltViewModel()
    val watchNextNavigation: WatchNextNavigationViewModel = hiltViewModel()
    // Al abrir en frío, la intro de Bambi (mientras se precarga el Inicio) va ENCIMA de "¿Quién está viendo?", que ya
    // está debajo: al terminar, la película avanza y el fotograma siguiente es esa pantalla (reveal 0→1, IntroReveal).
    val start = remember { if (gate.needsSetup) "setup" else "profiles" }
    var coldIntro by remember { mutableStateOf(!gate.needsSetup) }
    var reveal by remember { mutableFloatStateOf(if (coldIntro) 0f else 1f) }
    // Para que el gato vaya fluido, lo pesado (montar la navegación y "¿Quién está viendo?") se hace con la intro
    // quieta en rojo: primero se pinta la intro, luego se monta lo de debajo y, ya montado, arranca la animación.
    var hostAllowed by remember { mutableStateOf(!coldIntro) }
    var hostComposed by remember { mutableStateOf(!coldIntro) }
    // Hasta que arranca la animación, lo de debajo se pinta en su sitio (tapado por la intro, que es opaca): así la
    // GPU ya lo tiene preparado y no da un tirón la primera vez que aparece en el fotograma de la película.
    var introRunning by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!hostAllowed) {
            withFrameNanos { }
            withFrameNanos { }
            hostAllowed = true
        }
    }
    // La ventana arranca con el rojo de la intro (tema) para que no haya negro mientras abre la app; en cuanto la
    // intro termina (o si no hay intro) vuelve a negro, que es lo que debe asomar en las transiciones.
    val activity = LocalContext.current as? android.app.Activity
    LaunchedEffect(coldIntro) {
        if (!coldIntro) activity?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
    }
    val intro: IntroViewModel = hiltViewModel()
    // Mientras se ve la intro, la precarga deja para después lo que no corre prisa (ver HomePreloader.setUiBusy).
    LaunchedEffect(coldIntro) {
        intro.setUiBusy(coldIntro)
        if (!coldIntro) {
            kotlinx.coroutines.delay(ICON_WARM_DELAY_MS)
            intro.warmAllProfileIcons()
        }
    }
    val request by watchNextRequest.collectAsState()
    // Si se abre desde "Seguir viendo" de Android TV, la intro es más corta.
    val quickIntro = remember { watchNextRequest.value != null }
    val currentEntry by navController.currentBackStackEntryFlow.collectAsState(initial = null)

    LaunchedEffect(request?.requestedAtNs) {
        if (request != null && navController.currentDestination?.route in WATCH_NEXT_INTERRUPT_ROUTES) {
            navController.popBackStack("main", inclusive = false)
        }
    }

    LaunchedEffect(request, currentEntry?.destination?.route) {
        val pending = request ?: return@LaunchedEffect
        if (currentEntry?.destination?.route != "main") return@LaunchedEffect

        val resolved = watchNextNavigation.resolve(pending)
        if (resolved != null) {
            holder.selectItem(resolved.item, resolved.target, playImmediately = true)
            onWatchNextHandled(pending)
            navController.navigate("details") { launchSingleTop = true }
        } else {
            onWatchNextHandled(pending)
        }
    }
    val toMainFresh = {
        navController.navigate("main") { popUpTo(navController.graph.id) { inclusive = true } }
    }

    Box(Modifier.fillMaxSize()) {
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                // Durante la salida de la intro, esta pantalla es el fotograma siguiente de la tira de película.
                if (coldIntro && !introRunning) return@graphicsLayer
                val s = IntroReveal.scale(reveal)
                scaleX = s
                scaleY = s
                translationY = size.height * IntroReveal.appOffset(reveal)
            },
    ) {
    if (hostAllowed) {
    NavHost(navController = navController, startDestination = start) {
        composable("ram_samples") { entry ->
            RamSamplesScreen(
                onPlay = { id -> if (entry.isVisible()) {
                    val source = RamTestSources.make(id)
                    holder.playQueue(listOf(source), source.title, fromStart = true)
                    navController.navigate("player") { launchSingleTop = true }
                } },
                onPlayImported = { uri -> if (entry.isVisible()) {
                    val source = AuthorizedTorrentSources.make(uri)
                    holder.playQueue(listOf(source), source.title, fromStart = true)
                    navController.navigate("player") { launchSingleTop = true }
                } },
                onOpenLink = { navController.navigate("authorized_link") },
                onOpenLibrary = { navController.navigate("authorized_library") },
                onOpenBambi = { navController.popBackStack() },
            )
        }
        composable("authorized_library") { entry ->
            AuthorizedLibraryScreen(
                onConfigure = { navController.navigate("phone_config") },
                onPlay = { record -> if (entry.isVisible()) {
                    val source = record.playbackSource()
                    holder.playQueue(listOf(source), record.title + " · " + record.label, fromStart = true)
                    navController.navigate("player") { launchSingleTop = true }
                } },
                onBack = { navController.popBackStack() },
            )
        }
        composable("authorized_link") { entry ->
            AuthorizedLinkScreen(
                onPlay = { source -> if (entry.isVisible()) {
                    holder.playQueue(listOf(source), source.title, fromStart = true)
                    navController.navigate("player") { launchSingleTop = true }
                } },
                onBack = { navController.popBackStack() },
            )
        }
        composable("setup") {
            val toProfiles = {
                navController.navigate("profiles") { popUpTo("setup") { inclusive = true } }
            }
            SetupScreen(
                onFinish = toProfiles,
                onExit = toProfiles,
                onOpenPhone = { navController.navigate("phone_setup") },
                onOpenRamTest = { navController.navigate("ram_samples") },
            )
        }
        composable("profile_loading") {
            val profiles: ProfilesViewModel = hiltViewModel()
            val active by profiles.active.collectAsState()
            ProfileLoadingScreen(
                initial = active.initial,
                avatar = active.avatar,
                image = active.avatarImage,
                awaitReady = intro::awaitReady,
                onReady = toMainFresh,
            )
        }
        composable("profiles") { entry ->
            ProfilePickerScreen(
                onSelected = {
                    if (entry.isVisible()) {
                        // Si el Inicio de este perfil ya está preparado se entra directo; si no, avatar + anillo.
                        if (intro.isReady()) toMainFresh() else navController.navigate("profile_loading")
                    }
                },
                onEdit = { id -> if (entry.isVisible()) navController.navigate("profile_edit/$id") },
                onAdd = { if (entry.isVisible()) navController.navigate("profile_edit/${ProfileEditViewModel.NEW}") },
            )
            // El aviso de actualización es un diálogo (va por encima de todo): que espere a que acabe la intro.
            if (!coldIntro) UpdatePrompt()
        }
        composable("profile_edit/{id}") { entry ->
            ProfileEditScreen(
                onDone = { if (entry.isVisible()) navController.popBackStack() },
                onConnectTrakt = { id -> if (entry.isVisible()) navController.navigate("trakt_connect/$id") },
            )
        }
        composable("trakt_connect/{id}") { entry ->
            TraktConnectScreen(onDone = { if (entry.isVisible()) navController.popBackStack() })
        }
        composable("setup_again") {
            SetupScreen(
                onFinish = { navController.popBackStack() },
                onExit = { navController.popBackStack() },
                onOpenPhone = { navController.navigate("phone_setup_again") },
            )
        }
        composable("main") { entry ->
            val profiles: ProfilesViewModel = hiltViewModel()
            val active by profiles.active.collectAsState()
            MainScreen(
                onExit = onExit,
                onOpenDownloads = { if (entry.isVisible()) navController.navigate("downloads") },
                profileInitial = active.initial,
                profileAvatar = active.avatar,
                profileImage = active.avatarImage,
                onSwitchProfile = { if (entry.isVisible()) navController.navigate("profiles") },
                onOpenItem = { item ->
                    if (entry.isVisible()) {
                        holder.selectItem(item)
                        navController.navigate("details")
                    }
                },
                onContinue = { item, info ->
                    if (entry.isVisible()) {
                        val target = info.season?.let { season ->
                            info.episode?.let { episode -> EpisodeTarget(season, episode) }
                        }
                        holder.selectItem(item, target)
                        navController.navigate("details")
                    }
                },
                onOpenNewEpisode = { item, episode ->
                    if (entry.isVisible()) {
                        holder.selectItem(item, EpisodeTarget(episode.season, episode.number))
                        navController.navigate("details")
                    }
                },
                onUpNext = { item, episode ->
                    if (entry.isVisible()) {
                        holder.selectItem(
                            item,
                            EpisodeTarget(episode.season, episode.number),
                        )
                        navController.navigate("details")
                    }
                },
                onPlaySomething = { item, target ->
                    if (entry.isVisible()) {
                        holder.selectItem(item, target, playImmediately = true)
                        navController.navigate("details")
                    }
                },
                onOpenSettings = { navController.navigate("settings") },
            )
            UpdatePrompt()
        }
        composable("details") { entry ->
            val context = LocalContext.current
            DetailsScreen(
                onBack = { if (entry.isVisible()) navController.popBackStack() },
                onPlay = { if (entry.isVisible()) navController.navigate("player") },
                onOpenPerson = { id -> if (entry.isVisible()) navController.navigate("person/$id") },
                onOpenTrailer = { keys -> if (entry.isVisible()) com.shieldstream.tv.player.TrailerActivity.start(context, keys) },
                onOpenItem = { item ->
                    if (entry.isVisible()) {
                        holder.selectItem(item)
                        navController.navigate("details")
                    }
                },
            )
        }
        composable("downloads") { entry ->
            com.shieldstream.tv.home.DownloadsRoute(
                onPlay = { if (entry.isVisible()) navController.navigate("player") },
            )
        }
        composable("person/{id}") { entry ->
            PersonScreen(
                onOpenItem = { item ->
                    if (entry.isVisible()) {
                        holder.selectItem(item)
                        navController.navigate("details")
                    }
                },
            )
        }
        composable("player") {
            // Keep background poster prefetch paused for the entire playback destination.
            DisposableEffect(Unit) {
                intro.setUiBusy(true)
                onDispose { intro.setUiBusy(false) }
            }
            PlayerScreen(
                onBack = { navController.popBackStack() },
                onSleepTimerFinished = {
                    if (!navController.popBackStack("main", inclusive = false)) toMainFresh()
                },
            )
        }
        composable("settings") {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenSetup = { navController.navigate("setup_again") },
                onOpenPhoneConfig = { navController.navigate("phone_config") },
                onOpenAddons = { navController.navigate("addons") },
                onOpenRequests = { navController.navigate("requests") },
                onOpenRamTest = { navController.navigate("ram_samples") },
            )
        }
        composable("addons") { entry ->
            AddonsScreen(onBack = { if (entry.isVisible()) navController.popBackStack() })
        }
        composable("requests") { entry ->
            RequestsScreen(onBack = { if (entry.isVisible()) navController.popBackStack() })
        }
        composable("phone_config") { entry ->
            PhoneConfigScreen(onDone = { if (entry.isVisible()) navController.popBackStack() })
        }
        composable("phone_setup") { entry ->
            val context = LocalContext.current
            PhoneConfigScreen(
                mode = PhoneConfigMode.SETUP,
                onDone = { if (entry.isVisible()) navController.popBackStack() },
                onFinishSetup = { language ->
                    if (language != Lang.current) {
                        restartApp(context)
                    } else {
                        navController.navigate("profiles") { popUpTo("setup") { inclusive = true } }
                    }
                },
            )
        }
        composable("phone_setup_again") { entry ->
            val context = LocalContext.current
            PhoneConfigScreen(
                mode = PhoneConfigMode.SETUP,
                onDone = { if (entry.isVisible()) navController.popBackStack() },
                onFinishSetup = { language ->
                    if (language != Lang.current) {
                        restartApp(context)
                    } else {
                        navController.popBackStack("settings", inclusive = false)
                    }
                },
            )
        }
    }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        withFrameNanos { }
        hostComposed = true
    }
    }
    }
    if (coldIntro) {
        IntroScreen(
            onStartPreload = intro::start,
            awaitReady = intro::awaitReady,
            onFinished = { coldIntro = false },
            quick = quickIntro,
            onReveal = { reveal = it },
            fadeFromBlack = false,
            holdStart = !hostComposed,
            onAnimationStart = { introRunning = true },
        )
    } else {
        ResumeIntroOverlay(resumeIntro, currentEntry?.destination?.route, intro, onResumeIntroDone) { reveal = it }
    }
    }
}

@Composable
private fun ResumeIntroOverlay(
    resumeIntro: StateFlow<ResumeIntro?>,
    route: String?,
    intro: IntroViewModel,
    onDone: (ResumeIntro) -> Unit,
    onReveal: (Float) -> Unit,
) {
    val pending by resumeIntro.collectAsState()
    val request = pending ?: return
    // No tapa el reproductor ni la configuración inicial, ni repite la intro del arranque.
    if (route == null || route in NO_RESUME_INTRO_ROUTES) {
        LaunchedEffect(request) { onDone(request) }
        return
    }
    key(request.at) {
        DisposableEffect(Unit) {
            intro.setUiBusy(true)
            onDispose { intro.setUiBusy(false) }
        }
        IntroScreen(
            onStartPreload = { if (request.reload) intro.refresh() else intro.start() },
            awaitReady = intro::awaitReady,
            onFinished = { onDone(request) },
            onReveal = onReveal,
        )
    }
}

/** Margen tras la intro antes de bajar los iconos de perfil que falten (que no coincida con la entrada al Inicio). */
private const val ICON_WARM_DELAY_MS = 8_000L

private val NO_RESUME_INTRO_ROUTES = setOf("intro", "player", "setup", "phone_setup", "profile_loading", "ram_samples", "authorized_link", "authorized_library")

private val WATCH_NEXT_INTERRUPT_ROUTES = setOf("details", "player", "settings")

private fun NavBackStackEntry.isVisible() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

/** Temporary integration entry; the main Bambi navigation and PlayerScreen remain unchanged. */
@Composable
private fun RamSamplesScreen(onPlay: (String) -> Unit, onPlayImported: (String) -> Unit, onOpenLink: () -> Unit, onOpenLibrary: () -> Unit, onOpenBambi: () -> Unit) {
    var error by remember { mutableStateOf<String?>(null) }
    val fallback = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri?.scheme == "content") onPlayImported(uri.toString())
        else if (uri != null) error = "Selecciona un documento válido."
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri?.scheme == "content") onPlayImported(uri.toString())
        else if (uri != null) error = "Selecciona un documento válido."
    }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Bambi by Bichu · reproducción RAM",
                style = androidx.compose.material3.MaterialTheme.typography.headlineMedium)
            Text("Selecciona contenido propio o autorizado. BitTorrent conecta con otros peers.")
            Button(onClick = onOpenLibrary, modifier = Modifier.focusRequester(first)) { Text("Mi biblioteca · elegir vídeo y fuente") }
            Button(onClick = onOpenLink) { Text("Abrir enlace magnet o HTTP/HTTPS") }
            Button(onClick = {
                error = null
                runCatching { picker.launch(arrayOf("*/*")) }.onFailure {
                    runCatching { fallback.launch("*/*") }.onFailure {
                        error = "No hay selector de documentos disponible en este dispositivo."
                    }
                }
            }) { Text("Abrir archivo .torrent autorizado") }
            error?.let { Text(it) }
            Text("Pruebas · Blender Foundation CC BY 3.0")
            Button(onClick = { onPlay(RamTestSources.TEARS) }) { Text("Tears of Steel") }
            Button(onClick = { onPlay(RamTestSources.SINTEL) }) { Text("Sintel") }
            Button(onClick = { onPlay(RamTestSources.STRESS) }) { Text("Estrés local · 1080p / 30 min / 3+ GB") }
            Button(onClick = onOpenBambi) { Text("Volver") }
        }
    }
}

@Composable
private fun AuthorizedLinkScreen(onPlay: (com.shieldstream.tv.model.StreamSource) -> Unit, onBack: () -> Unit) {
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 680.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Abrir enlace autorizado", style = androidx.compose.material3.MaterialTheme.typography.headlineMedium)
            Text("Introduce un magnet o un enlace directo de vídeo propio o con permiso. El magnet conecta con otros peers.")
            OutlinedTextField(value = link, onValueChange = { if (it.length <= 16384) { link = it; error = null } },
                modifier = Modifier.fillMaxWidth().focusRequester(first), label = { Text("Enlace") }, singleLine = true,
                isError = error != null)
            error?.let { Text(it) }
            Button(onClick = {
                runCatching { AuthorizedTorrentSources.makeLink(link) }
                    .onSuccess(onPlay).onFailure { error = it.message ?: "Enlace no válido" }
            }, enabled = link.isNotBlank()) { Text("Reproducir") }
            Button(onClick = onBack) { Text("Volver") }
        }
    }
}

@Composable
private fun AuthorizedLibraryScreen(onConfigure: () -> Unit, onPlay: (AuthorizedLibraryEntry) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val library = remember(context) { AuthorizedLibrary(context) }
    var entries by remember { mutableStateOf(library.entries()) }
    var selected by remember { mutableStateOf<String?>(null) }
    val first = remember { FocusRequester() }
    // Navigation back from either the phone pairing page or player refreshes the stored sources.
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner, library) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                entries = library.entries()
                if (selected != null && entries.none { it.title == selected }) selected = null
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    BackHandler(enabled = selected != null) { selected = null }
    LaunchedEffect(selected) { withFrameNanos { }; runCatching { first.requestFocus() } }
    val grouped = entries.groupBy { it.title }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 64.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text(selected ?: "Mi biblioteca", style = androidx.compose.material3.MaterialTheme.typography.headlineMedium)
        }
        item {
            Button(onClick = { if (selected == null) onConfigure() else selected = null }, modifier = Modifier.focusRequester(first)) {
                Text(if (selected == null) "Configurar desde el móvil" else "Volver a los vídeos")
            }
        }
        if (selected == null) {
            if (grouped.isEmpty()) item { Text("Guarda tus vídeos y fuentes escaneando el QR desde el móvil.") }
            items(grouped.keys.toList(), key = { it }) { title ->
                Button(onClick = { selected = title }, modifier = Modifier.fillMaxWidth()) {
                    Text("$title · "+(grouped[title]?.size ?: 0)+" fuentes")
                }
            }
        } else {
            items(selected?.let { grouped[it] }.orEmpty(), key = { it.id }) { record ->
                Button(onClick = { onPlay(record) }, modifier = Modifier.fillMaxWidth()) {
                    Text(record.label + if (com.shieldstream.tv.model.AuthorizedTorrentSources.validMagnet(record.link)) " · P2P" else " · HTTP")
                }
            }
        }
        item { Button(onClick = { if (selected != null) selected = null else onBack() }) { Text("Volver") } }
    }
}
