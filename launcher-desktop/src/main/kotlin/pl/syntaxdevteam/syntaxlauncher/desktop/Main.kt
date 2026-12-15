package pl.syntaxdevteam.syntaxlauncher.desktop

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import java.awt.GraphicsEnvironment
import pl.syntaxdevteam.syntaxlauncher.core.java.MojangJavaRuntimeManager
import pl.syntaxdevteam.syntaxlauncher.core.instance.MinecraftInstanceRepository
import pl.syntaxdevteam.syntaxlauncher.core.loader.ModLoaderRegistry
import pl.syntaxdevteam.syntaxlauncher.core.loader.FabricLoaderProvider
import pl.syntaxdevteam.syntaxlauncher.core.loader.QuiltLoaderProvider
import pl.syntaxdevteam.syntaxlauncher.core.loader.NeoForgeLoaderProvider
import pl.syntaxdevteam.syntaxlauncher.core.loader.ForgeLoaderProvider
import pl.syntaxdevteam.syntaxlauncher.core.launch.LaunchPlanBuilder
import pl.syntaxdevteam.syntaxlauncher.core.launch.MinecraftLaunchCoordinator
import pl.syntaxdevteam.syntaxlauncher.core.launch.MinecraftProcessManager
import pl.syntaxdevteam.syntaxlauncher.core.minecraft.MinecraftPlatform
import pl.syntaxdevteam.syntaxlauncher.core.minecraft.MinecraftPreparationService
import pl.syntaxdevteam.syntaxlauncher.core.minecraft.MinecraftVersionCatalog
import pl.syntaxdevteam.syntaxlauncher.core.minecraft.MinecraftVersionResolver
import pl.syntaxdevteam.syntaxlauncher.core.network.DownloadManager
import pl.syntaxdevteam.syntaxlauncher.core.network.LauncherHttpClientFactory
import pl.syntaxdevteam.syntaxlauncher.core.storage.LauncherPaths
import pl.syntaxdevteam.syntaxlauncher.core.storage.LauncherPreferencesStore
import pl.syntaxdevteam.syntaxlauncher.core.storage.MinecraftInstallationLayout
import pl.syntaxdevteam.syntaxlauncher.desktop.i18n.LauncherLanguageHost
import pl.syntaxdevteam.syntaxlauncher.desktop.discord.DiscordPresence
import pl.syntaxdevteam.syntaxlauncher.desktop.ui.SyntaxLauncherApp
import pl.syntaxdevteam.syntaxlauncher.desktop.ui.rememberBrandingPainter
import pl.syntaxdevteam.syntaxlauncher.desktop.ui.StartupUpdateGate
import pl.syntaxdevteam.syntaxlauncher.desktop.ui.WindowControls
import pl.syntaxdevteam.syntaxlauncher.desktop.ui.WindowResizeHandles
import pl.syntaxdevteam.syntaxlauncher.core.update.UpdatePlatform
import pl.syntaxdevteam.syntaxlauncher.core.update.StartupUpdater
import pl.syntaxdevteam.syntaxlauncher.core.update.GitHubLauncherReleases
import pl.syntaxdevteam.syntaxlauncher.core.update.LauncherVersion

fun main(args: Array<String>) {
    // Read-only packaged-runtime acceptance; bypass all account, storage, updater and UI initialization.
    if (args.size in 1..2 && args[0] == "--verify-mojang-https") {
        kotlinx.coroutines.runBlocking {
            val client = LauncherHttpClientFactory.create(LauncherBuildInfo.version)
            try {
                val manifest = MinecraftVersionCatalog(client).fetchManifest()
                val selected = manifest.versions.single { it.id == manifest.latestRelease }
                val metadata = MinecraftVersionResolver(client).resolve(selected)
                check(metadata.id == selected.id && metadata.mainClass.isNotBlank())
                val result = "NETWORK_PROBE_OK catalog=${manifest.versions.size} metadata=${metadata.id}"
                if (args.size == 2) java.nio.file.Files.writeString(java.nio.file.Path.of(args[1]), result,
                    java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
                println(result)
            } finally { client.close() }
        }
        return
    }
    val paths = LauncherPaths.resolve()
    val factoryReset = FactoryReset(paths)
    val startupStrings = pl.syntaxdevteam.syntaxlauncher.desktop.i18n.UiStrings(
        pl.syntaxdevteam.syntaxlauncher.desktop.i18n.UiLanguage.from(java.util.Locale.getDefault().language))
    if (!factoryReset.register()) {
        javax.swing.JOptionPane.showMessageDialog(null, startupStrings.text("reset.pending"))
        return
    }
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { factoryReset.close() } })
    if (factoryReset.consumeFailure()) {
        javax.swing.JOptionPane.showMessageDialog(null, startupStrings.text("reset.incomplete"))
    }
    java.nio.file.Files.createDirectories(paths.logsDir)
    runCatching { java.nio.file.Files.setPosixFilePermissions(paths.logsDir,
        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) }
    System.setProperty("syntaxlauncher.logs", paths.logsDir.toString())
    val platform = MinecraftPlatform.detect()
    val httpClient = LauncherHttpClientFactory.create(LauncherBuildInfo.version)
    val downloader = DownloadManager(httpClient)
    val updateRoot = paths.dataDir.resolve("launcher-updates")
    val preferences = LauncherPreferencesStore(paths.configDir.resolve("settings.properties"))
    val handoff = DesktopUpdateHandoff.parse(args, updateRoot)
    val updatePlatform = UpdatePlatform.detect()
    val startupLog = org.slf4j.LoggerFactory.getLogger("LauncherStartup")
    // Fail closed for unreadable flags: do not override or repair a malformed settings file.
    val automaticUpdates = runCatching { kotlinx.coroutines.runBlocking {
        preferences.loadAutomaticUpdatesEnabled()
    } }.onFailure { startupLog.warn("Could not read automatic update settings", it) }.getOrDefault(false)
    val developerModeAtStartup = runCatching { kotlinx.coroutines.runBlocking {
        preferences.loadDeveloperMode()
    } }.getOrDefault(false)
    val packaged = System.getProperty("jpackage.app-path") != null
    val updater = if (automaticUpdates && packaged && updatePlatform != null) {
        StartupUpdater(
            GitHubLauncherReleases(httpClient), downloader,
            updateRoot, paths.cacheDir.resolve("launcher-updates"), updatePlatform,
            LauncherVersion.parse(LauncherBuildInfo.version),
            selectedChannel = { preferences.initializeUpdateChannel(LauncherBuildInfo.updateChannel) },
            currentChannel = LauncherBuildInfo.updateChannel, currentBuild = LauncherBuildInfo.revision)
    } else {
        startupLog.info("Automatic update check skipped: enabled={}, packaged={}, platform={}, arch={}",
            automaticUpdates, packaged, updatePlatform?.id ?: "unsupported", System.getProperty("os.arch"))
        null
    }
    val processManager = MinecraftProcessManager(paths.logsDir)
    val modLoaders = ModLoaderRegistry(listOf(
        FabricLoaderProvider(httpClient), QuiltLoaderProvider(httpClient),
        NeoForgeLoaderProvider(httpClient, downloader), ForgeLoaderProvider(httpClient, downloader),
    ))
    val runtimeManager = MojangJavaRuntimeManager(httpClient, downloader, paths.runtimesDir)
    val versionCatalog = MinecraftVersionCatalog(httpClient, cacheFile = paths.cacheDir.resolve("minecraft/version_manifest_v2.json"))
    val instanceRepository = MinecraftInstanceRepository(paths.dataDir.resolve("instances"),
        paths.dataDir.resolve("instance-trash"), MinecraftInstallationLayout.from(paths))
    val optiFine = pl.syntaxdevteam.syntaxlauncher.core.content.OptiFineCatalog(
        httpClient, downloader, instanceRepository, versionCatalog, runtimeManager, platform)
    val microsoftSignIn = System.getenv("SYNTAXLAUNCHER_MICROSOFT_CLIENT_ID")
        ?.trim()?.takeIf { it.isNotEmpty() }
        .let { it ?: "4e52f347-1d66-468f-b379-9168778636dc" }
        .let { clientId -> runCatching { DesktopMicrosoftSignIn(httpClient, clientId) }.getOrNull() }
    val accounts = pl.syntaxdevteam.syntaxlauncher.core.account.AccountManager(
        paths.configDir.resolve("accounts.properties"),
        pl.syntaxdevteam.syntaxlauncher.core.account.OsRefreshTokenVault(paths.configDir.resolve("credentials")),
        applicationId = microsoftSignIn?.clientId ?: "syntaxlauncher-unconfigured",
        refresh = { credential ->
            checkNotNull(microsoftSignIn) { "Microsoft sign-in is not configured." }.refresh(credential)
        },
    )
    val session = DesktopLauncherSession(
        versionCatalog = versionCatalog,
        versionResolver = MinecraftVersionResolver(httpClient),
        coordinator = MinecraftLaunchCoordinator(
            preparation = MinecraftPreparationService(downloader),
            runtimes = runtimeManager,
            plans = LaunchPlanBuilder(launcherVersion = LauncherBuildInfo.version),
            processes = processManager,
            layout = MinecraftInstallationLayout.from(paths),
            platform = platform,
            loaders = modLoaders,
        ),
        processManager = processManager,
        preferences = preferences,
        legacyLayout = MinecraftInstallationLayout.from(paths),
        instances = instanceRepository,
        optiFine = optiFine,
        launcherPaths = paths,
        httpClient = httpClient,
        loaders = modLoaders,
        microsoftSignIn = microsoftSignIn,
        accounts = accounts,
    )

    application {
        val discordId = System.getenv("SYNTAXLAUNCHER_DISCORD_APPLICATION_ID")
            ?.trim()?.takeIf { DiscordPresence.validApplicationId(it) } ?: LauncherBuildInfo.discordApplicationId
        LaunchedEffect(discordId, processManager) {
            if (DiscordPresence.validApplicationId(discordId)) {
                session.initializeDiscordSettings()
                DiscordPresence(discordId, platform.os).publish(
                    processManager.status, { session.discordPresenceEnabled }, session::discordGameDetails,
                )
            }
        }
        // Respect smaller laptop desktops; short windows remain fully usable via sidebar scrolling.
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        // Never create a window larger than the actual usable desktop bounds.
        val initialWidth = minOf(1440, (screen.width - 40).coerceAtLeast(400)).dp
        val initialHeight = minOf(840, (screen.height - 40).coerceAtLeast(400)).dp
        val windowState = rememberWindowState(width = initialWidth, height = initialHeight)
        val closeLauncher = { if (!session.factoryResetBusy) session.close { exitApplication() } }
        Window(
            onCloseRequest = closeLauncher,
            title = "Syntax Launcher · v" + LauncherBuildInfo.version +
                (if (developerModeAtStartup) " · " + LauncherBuildInfo.buildLabel else ""),
            icon = rememberBrandingPainter("branding/syntaxlauncher-icon.png"),
            state = windowState,
            undecorated = true,
            resizable = true,
        ) {
            window.minimumSize = java.awt.Dimension(400, 400)
            LauncherLanguageHost(session.preferences) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                StartupUpdateGate(updater, handoff, onTransferred = closeLauncher, developerMode = developerModeAtStartup) {
                    SyntaxLauncherApp(
                        session = session,
                        chromeInset = 144.dp,
                        headerDragArea = { content -> WindowDraggableArea { content() } },
                        onFactoryReset = {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                session.requestFactoryReset(factoryReset)
                                closeLauncher()
                            }
                        },
                    )
                }
                WindowResizeHandles(window, windowState.placement == WindowPlacement.Maximized)
                WindowControls(
                    state = windowState,
                    onClose = closeLauncher,
                    modifier = Modifier.align(Alignment.TopEnd)
                        .padding(end = 16.dp, top = if (maxWidth < 760.dp) 18.dp else 24.dp),
                )
            }
            }
        }
    }
}
