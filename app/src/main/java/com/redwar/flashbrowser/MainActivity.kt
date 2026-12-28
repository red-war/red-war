package com.redwar.flashbrowser

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.util.Patterns
import android.view.Menu
import android.view.MenuItem
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.autofill.AutofillManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import androidx.lifecycle.Lifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.redwar.core.Account
import com.redwar.core.Accounts
import com.redwar.core.GameLink
import com.redwar.core.GamePage
import com.redwar.core.Login
import com.redwar.flashbrowser.databinding.ActivityMainBinding
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Has the player log in through QQ Games once, and from then on opens the game directly. They can do that for several accounts, but only
 * one of them is open at a time. Other pages can be browsed too, with an address bar that is hidden otherwise.
 */
class MainActivity : ComponentActivity() {
    private enum class Screen { LOGIN, GAME, BROWSER }

    private lateinit var binding: ActivityMainBinding
    private lateinit var flash: FlashSupport
    private lateinit var game: NativeGame
    private val monitor by lazy { PerformanceMonitor(binding.performance, ::measure) }

    /** Shows the current page. */
    private lateinit var web: PageView
    private val prefs by lazy { getPreferences(MODE_PRIVATE) }

    /** The WebView reads this from other threads. */
    @Volatile
    private var screen = Screen.LOGIN
    private var toolbarVisible = false

    /** Whether the system bars are hidden too. Logging in is easier with them. */
    private val immersive get() = !toolbarVisible && screen != Screen.LOGIN

    private var loading = false
    private var loadFailed = false
    private var pageErrors = 0
    private var outOfMemory = false
    private var gameCrashed = false

    /** When the process of a page has ended last. */
    private var pageLostAt = 0L

    /** Whether the player has just logged in. If the game doesn't open then, it's not because the login has expired. */
    private var loginIsNew = false
    private var clearStorageAfterLoading = false

    /** The windows that pages have opened over theirs, with the topmost last. */
    private val popups = ArrayDeque<WebView>()
    private var activities: ActivityPreviewDialog? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(it.resultCode, it.data))
        fileCallback = null
    }

    private val importFlow = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(binding.automation::readFrom)
    }
    private val exportFlow = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let(binding.automation::writeTo)
    }

    /** The game goes on in the background either way, only without the notification if the player doesn't agree. */
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** Whether the game goes on when the app is left. A flow is always done to its end. */
    private val goesOn get() = screen == Screen.GAME && (stayOnline || binding.automation.isRunning)

    /** Whether the game currently goes on while the app is in the background. */
    private var inBackground = false

    private val goOffline = Runnable {
        binding.automation.interrupt()
        // The browser takes care of pausing pages that it knows to be hidden.
        web.staysActive = false
        web.onPause()
        GameService.stop(this)
    }

    /** As long as the game loads, it doesn't notice that the server has closed the connection, and waits forever. */
    private val offerReload = Runnable {
        if (game.current == null || game.isConnected) return@Runnable
        ErrorReport.note("no connection while the game loads")
        AlertDialog.Builder(this)
            .setMessage(R.string.connection_lost)
            .setPositiveButton(R.string.reload) { _, _ -> reload() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = when {
            binding.drawer.isOpen -> binding.drawer.close()
            binding.accounts.isOpen -> binding.accounts.goBack()
            customViewCallback != null -> hideCustomView()
            popups.isNotEmpty() -> popups.last().let { if (it.canGoBack()) it.goBack() else closePopup(it) }
            binding.automation.back() -> {}
            screen == Screen.GAME -> showMenu()
            immersive -> setToolbarVisible(true)
            else -> web.goBack()
        }
    }

    private val accounts by lazy {
        Accounts(File(filesDir, "accounts.json")).also { accounts ->
            // Until version 2.4, there was only one
            val link = prefs.getString("game_link", null) ?: return@also
            if (accounts.logins.isEmpty()) {
                val login = accounts.onLoggedIn(link, null, playerName())
                accounts.current = accounts.add(login, prefs.getString("game_server", null)?.toIntOrNull()?.plus(1))
                cookieOwner = login.id
            }
            prefs.edit { remove("game_link").remove("game_server") }
        }
    }

    /** Whose login the browser has. That of the others is gone from there, but their links work without it. */
    private var cookieOwner: String?
        get() = prefs.getString("cookie_owner", null)
        set(value) = prefs.edit { putString("cookie_owner", value) }

    /** Who the player was asked to log in as again, unless it's about somebody else. */
    private var wantedLogin: Login? = null

    /** Lets the player have their password saved by the phone. The app itself never gets to know it. */
    private val autofill by lazy { getSystemService(AutofillManager::class.java) }

    /** In its fullscreen mode, the game keeps its list of friends right below the screen. */
    private var hideFriends: Boolean
        get() = prefs.getBoolean("hide_friends", true)
        set(value) = prefs.edit { putBoolean("hide_friends", value) }

    /** How large to show the game, in percent. */
    private var iconSize: Int
        get() = prefs.getInt("icon_size", 100)
        set(value) = prefs.edit { putInt("icon_size", value) }

    private var virtualMouse: Boolean
        get() = prefs.getBoolean("virtual_mouse", false)
        set(value) = prefs.edit { putBoolean("virtual_mouse", value) }

    /** Whether the game stays connected while the app is in the background. */
    private var stayOnline: Boolean
        get() = prefs.getBoolean("stay_online", true)
        set(value) = prefs.edit { putBoolean("stay_online", value) }

    /** Whether to show as many pictures per second as the screen can. The game itself doesn't get any faster by that. */
    private var smooth: Boolean
        get() = prefs.getBoolean("smooth", true)
        set(value) = prefs.edit { putBoolean("smooth", value) }

    private var showPerformance: Boolean
        get() = prefs.getBoolean("show_performance", false)
        set(value) = prefs.edit { putBoolean("show_performance", value) }

    /** Whether to tell what the virtual mouse points at. It can still be on from a test version, but only those have it. */
    private var debugMode: Boolean
        get() = BuildConfig.HAS_DEBUG_MODE && prefs.getBoolean("debug_mode", false)
        set(value) = prefs.edit { putBoolean("debug_mode", value) }

    /** See [GameSettings.usesPage]. */
    private var compatible: Boolean
        get() = prefs.getBoolean(GameSettings.COMPATIBLE, false)
        set(value) = prefs.edit(commit = true) { putBoolean(GameSettings.COMPATIBLE, value) }

    /** Whether the player has opened the game's menu before. */
    private var menuKnown: Boolean
        get() = prefs.getBoolean("menu_known", false)
        set(value) = prefs.edit { putBoolean("menu_known", value) }

    private val menuPulse by lazy {
        ObjectAnimator.ofPropertyValuesHolder(
            binding.floatingMenu,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.3f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.3f),
        ).apply {
            duration = 600
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
    }

    private var flashEnabled: Boolean
        get() = prefs.getBoolean("flash", true)
        set(value) = prefs.edit { putBoolean("flash", value) }

    private var fitToScreen: Boolean
        get() = prefs.getBoolean("fit_to_screen", true)
        set(value) = prefs.edit { putBoolean("fit_to_screen", value) }

    private val defaultFit get() = if (fitToScreen) FlashFit.AUTO else FlashFit.OFF

    /** On by default: Flash only ever existed on desktop pages, and sites tend to hide it from mobile browsers. */
    private var desktopSite: Boolean
        get() = prefs.getBoolean("desktop_site", true)
        set(value) = prefs.edit { putBoolean("desktop_site", value) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT))
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.browser) { view, insets ->
            val bars = insets.getInsets(Type.systemBars() or Type.displayCutout())
            val keyboard = insets.getInsets(Type.ime()).bottom
            binding.game.onKeyboardChange(keyboard)
            val bottom = if (binding.game.isVisible) bars.bottom else max(bars.bottom, keyboard)
            view.setPadding(0, bars.top, 0, bottom)
            val sides = if (screen == Screen.GAME) max(max(bars.left, bars.right), cornerMargin(insets)) else 0
            val left = max(bars.left, sides)
            val right = max(bars.right, sides)
            binding.toolbar.updateLayoutParams<ViewGroup.MarginLayoutParams> { updateMargins(left = left, right = right) }
            binding.content.setPadding(left, 0, right, 0)
            binding.drawer.setSafeArea(left, bars.top, right, bars.bottom)
            binding.accounts.setSafeArea(left, bars.top, right, bars.bottom)
            binding.automation.setSafeArea(left, bars.top, right, bars.bottom)
            game.setSides(sides)
            WindowInsetsCompat.CONSUMED
        }
        onBackPressedDispatcher.addCallback(this, backCallback)

        setUpControls()
        setUpWebView()
        intent.data?.let(::open) ?: enterGame()
        watchForBusyPage()
        if (ErrorReport.hasNews) offerReport()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let(::open)
    }

    override fun onStart() {
        super.onStart()
        ErrorReport.onActivityShown()
        game.current?.setInBackground(false)
        leaveBackground()
        updateMonitor()
        updateDebugMode()
        if (game.isPageLost) loadGame()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onPause() {
        binding.automation.onLeave()
        if (!goesOn) web.onPause()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        ErrorReport.onActivityHidden()
        monitor.isRunning = false
        binding.debug.isActive = false
        // Even if it isn't supposed to go on, it does until Android freezes the app.
        game.current?.setInBackground(true)
        if (!goesOn || isFinishing) return
        inBackground = true
        flash.setInBackground(true)
        GameService.start(this)
        onConnectionChange(isConnected)
    }

    override fun onDestroy() {
        activities?.dismiss()
        binding.automation.stopClicker()
        leaveBackground()
        binding.root.removeCallbacks(offerReload)
        binding.root.removeCallbacks(checkBusy)
        binding.root.removeCallbacks(showBusy)
        if (menuPulse.isStarted) menuPulse.cancel()
        flash.close()
        // Unlike a refresh, this must also stop the page's scripts and polling on old WebViews.
        game.setEnabled(false)
        popups.forEach { it.destroy() }
        web.destroy()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ErrorReport.note("asked to free memory, level $level")
    }

    private fun leaveBackground() {
        if (!inBackground) return
        inBackground = false
        web.staysActive = goesOn
        flash.setInBackground(false)
        binding.root.removeCallbacks(goOffline)
        GameService.stop(this)
    }

    private val isConnected get() = flash.isConnected || game.isConnected

    /** Without a connection, there's no point in going on in the background, unless the game is about to open one. */
    private fun onConnectionChange(connected: Boolean) {
        if (!inBackground) return
        binding.root.removeCallbacks(goOffline)
        if (connected && binding.automation.isRunning) return
        binding.root.postDelayed(goOffline, if (connected) GameService.MAX_TIME else CONNECTION_TIMEOUT)
    }

    /** What was still going on in the background can have been the only reason to stay there. */
    private fun onRunChange() {
        web.staysActive = goesOn
        if (inBackground && !goesOn) goOffline.run() else onConnectionChange(isConnected)
    }

    private fun open(url: Uri) = if (GameLink.isOne("$url")) onLoggedIn("$url") else browse("$url")

    private fun browse(url: String) {
        switchTo(Screen.BROWSER)
        web.loadUrl(url)
    }

    private fun enterGame() {
        val login = accounts.current?.login
        if (login?.link == null) logIn(login) else playGame()
    }

    private fun reload() = when {
        gameCrashed || game.isPageLost -> playGame()
        else -> web.reload()
    }

    /** Opens the page of the game on QQ Games. Once the player has logged in, it opens the game with a [GameLink]. Without a login, it's for a new one. */
    private fun logIn(login: Login?) {
        wantedLogin = login
        switchTo(Screen.LOGIN)
        offerSaving()
        if (login != null && login.id == cookieOwner) return web.loadUrl(GameLink.LOGIN_PAGE)
        // The page would go on with somebody else otherwise
        cookieOwner = null
        CookieManager.getInstance().removeAllCookies { if (screen == Screen.LOGIN) web.loadUrl(GameLink.LOGIN_PAGE) }
    }

    private fun onLoggedIn(link: String) {
        val login = accounts.onLoggedIn(link, wantedLogin, playerName())
        wantedLogin = null
        cookieOwner = login.id
        loginIsNew = true
        val last = accounts.current?.takeIf { it.login === login }
        accounts.current = last ?: accounts.of(login).firstOrNull() ?: accounts.add(login, GameLink.serverOf(link))
        playGame()
    }

    /** What to call a new login. */
    private fun playerName(): String {
        val cookies = CookieManager.getInstance().getCookie(GameLink.LOGIN_PAGE).orEmpty()
        return Regex("""\buin=o?0*(\d{5,})""").find(cookies)?.let { Accounts.nameFor(it.groupValues[1]) }.orEmpty()
    }

    /** The game that is open closes, since there can only be one. */
    private fun openAccount(account: Account) {
        accounts.current = account
        if (account.login.hasToLogIn) logIn(account.login) else playGame()
    }

    private fun removeLogin(login: Login) {
        val wasCurrent = accounts.current?.login === login
        accounts.remove(login)
        if (login.id == cookieOwner) {
            cookieOwner = null
            CookieManager.getInstance().removeAllCookies(null)
        }
        // The game saves its data when its page closes, so that has to happen first.
        if (accounts.logins.isEmpty()) clearStorageAfterLoading = true
        if (wasCurrent) logIn(null)
    }

    /** Has the phone ask the player whether to save what they have logged in with. It only does that if there's something new. */
    private fun savePassword() {
        if (autofill?.isEnabled == true) autofill.commit()
    }

    /** Tells once that the phone could do that, as it's switched off on many of them. */
    private fun offerSaving() {
        val autofill = autofill ?: return
        if (autofill.isEnabled || !autofill.isAutofillSupported || prefs.getBoolean("saving_offered", false)) return
        prefs.edit { putBoolean("saving_offered", true) }
        AlertDialog.Builder(this)
            .setMessage(R.string.saving_message)
            .setPositiveButton(R.string.switch_on) { _, _ ->
                for (action in listOf(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE, Settings.ACTION_SETTINGS)) try {
                    return@setPositiveButton startActivity(Intent(action).apply { if (action != Settings.ACTION_SETTINGS) data = Uri.parse("package:$packageName") })
                } catch (_: ActivityNotFoundException) {
                    // Some phones only have it somewhere in their settings
                }
            }
            .setNegativeButton(R.string.no_thanks, null)
            .show()
    }

    private fun playGame() {
        // What the game has used until it crashed is only given back along with its process.
        if (gameCrashed) return restart()
        requestNotifications()
        switchTo(Screen.GAME)
        loadGame()
    }

    private fun loadGame() = accounts.current?.link?.let(web::loadUrl)

    /** Asks once. The game takes a while to load anyway. */
    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || prefs.getBoolean("notifications_requested", false)) return
        prefs.edit { putBoolean("notifications_requested", true) }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /**
     * With an expired login the page still loads, only without the game. That can also happen while the server is being
     * maintained, so the link stays until there's a new one.
     */
    private fun checkLogin() = web.evaluateJavascript(HAS_FLASH) { hasFlash ->
        when {
            screen != Screen.GAME -> {}
            hasFlash == "true" -> {
                loginIsNew = false
                accounts.current?.login?.isExpired = false
                applyGameSettings()
            }
            game.isPageLost -> {}
            loginIsNew -> toast(R.string.game_unavailable)
            else -> {
                toast(R.string.login_expired)
                val login = accounts.current?.login
                login?.isExpired = true
                logIn(login)
            }
        }
    }

    /** Applies what can be changed while the game runs. */
    private fun applyGameSettings() {
        // If it's larger, some windows don't fit any more, and flows couldn't get to all of their buttons
        val scale = if (binding.automation.isRunning) 1f else iconSize / 100f
        game.setWorking(binding.automation.isRunning)
        val (footerWidth, footerHeight) = if (hideFriends) 0f to 0f else GamePage.FRIENDS_SIZE
        flash.setFooter(footerWidth, footerHeight)
        flash.setScale(scale)
        flash.setMouse(virtualMouse)
        game.setFooter(footerWidth, footerHeight)
        game.setScale(scale)
        game.setLetterboxed(!fitToScreen)
        game.setSmooth(smooth)
        updateRefreshRate()
        binding.game.hasMouse = virtualMouse
    }

    private fun measure(onMeasured: (Figures?) -> Unit) {
        val stats = (game.current ?: return flash.measure(onMeasured)).getStats() ?: return onMeasured(null)
        val figures = Figures(
            time = SystemClock.elapsedRealtime().toDouble(),
            pictures = stats.pictures,
            drawingTime = stats.drawingTime / 1_000.0,
            frames = stats.frames,
            frameTime = stats.frameTime / 1_000.0,
            frameRate = stats.frameRate.toDouble(),
            reactionTime = stats.reactionTime.takeIf { it >= 0 }?.div(1_000),
            // The second figure is the number of pages that are in use.
            memory = File("/proc/self/statm").readText().split(' ')[1].toLong() * Os.sysconf(OsConstants._SC_PAGESIZE),
            latency = stats.latency.takeIf { it >= 0 }?.div(1_000),
            busyTime = stats.busyTime / 1_000,
        )
        onMeasured(figures)
    }

    private val screenMode get() = ContextCompat.getDisplayOrDefault(this).mode

    /** Phones often keep their highest refresh rate for apps that ask for it. */
    private fun updateRefreshRate() {
        val current = screenMode
        val fastest = ContextCompat.getDisplayOrDefault(this).supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate }
            ?.takeIf { smooth && binding.game.isVisible }
        binding.game.refreshRate = fastest?.refreshRate ?: 0f
        val mode = fastest?.modeId ?: 0
        if (window.attributes.preferredDisplayModeId != mode) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = mode }
        }
    }

    private fun confirmCompatible() {
        AlertDialog.Builder(this)
            .setMessage(R.string.compatible_message)
            .setPositiveButton(R.string.switch_mode) { _, _ ->
                compatible = !compatible
                // Some of this can only be decided when the app starts.
                restart()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Opens the app again, in a new process. */
    private fun restart() {
        saveEverything()
        startActivity(Intent.makeRestartActivityTask(componentName))
        endProcess()
    }

    private fun confirmExit() {
        AlertDialog.Builder(this)
            .setMessage(R.string.exit_message)
            .setPositiveButton(R.string.exit) { _, _ -> exit() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Unlike when the player only leaves the app, nothing of it goes on, and the system gets back all of its memory. */
    private fun exit() {
        finishAndRemoveTask()
        saveEverything()
        endProcess()
    }

    /** Waits for what would otherwise be written later. */
    private fun saveEverything() {
        prefs.edit(commit = true) {}
        CookieManager.getInstance().flush()
        game.closeAndWait()
    }

    private fun endProcess() {
        ErrorReport.onExit()
        Runtime.getRuntime().exit(0)
    }

    /** The player can have changed to another server in the game. That becomes an account of its own. */
    private fun onServer(server: Int?, level: Int?) {
        val account = accounts.current ?: return
        if (server != null) accounts.visit(account, server, level)
    }

    private fun offerReport() {
        ErrorReport.hasNews = false
        AlertDialog.Builder(this)
            .setMessage(R.string.crash_message)
            .setPositiveButton(R.string.export) { _, _ -> exportReport() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Without this, the game would just stop, usually while it still loads. */
    private fun onOutOfMemory() {
        if (outOfMemory) return
        outOfMemory = true
        ErrorReport.note("page is out of memory")
        AlertDialog.Builder(this)
            .setMessage(R.string.out_of_memory)
            .setPositiveButton(R.string.retry) { _, _ -> web.reload() }
            .setNeutralButton(R.string.export_report) { _, _ -> exportReport() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Lets the player pass the report on to another app, such as a messenger. */
    private fun exportReport() {
        thread {
            val report = try {
                ErrorReport.create(applicationContext, describeSettings(), links())
            } catch (_: IOException) {
                runOnUiThread { toast(R.string.export_failed) }
                return@thread
            }
            runOnUiThread { share(report) }
        }
    }

    private fun links() = accounts.logins.mapNotNull { it.link }

    private fun describeSettings() =
        "screen $screen, toolbar $toolbarVisible, icon size $iconSize, virtual mouse $virtualMouse, " +
            "stay online $stayOnline, hide friends $hideFriends, fit to screen $fitToScreen, flash $flashEnabled, " +
            "desktop site $desktopSite, server ${accounts.current?.server}, accounts ${accounts.all.size}, native ${game.isEnabled}, smooth $smooth, " +
            "screen ${screenMode.refreshRate} Hz, sides ${binding.game.sides}, performance ${monitor.summary}"

    /** Lets the player choose the app that a text file goes to. */
    private fun share(file: File) {
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(this, "$packageName.reports", file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, file.name))
    }

    private fun recordDetails() {
        if (!DetailLog.isOn) {
            DetailLog.start(applicationContext, describeSettings())
            if (!DetailLog.isRecording) return toast(R.string.export_failed)
            game.current?.setDetailed(true)
            return toast(R.string.record_details_hint)
        }
        game.current?.setDetailed(false)
        val recording = DetailLog.stop(applicationContext) ?: return toast(R.string.export_failed)
        val links = links()
        thread {
            try {
                val file = ErrorReport.newFile(applicationContext, "红警大战详细日志")
                DetailLog.export(recording, file, links)
                // Older phones have no such place that apps can write to on their own
                val place = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) null else FlowFiles(this).download(file)
                runOnUiThread { if (place == null) share(file) else offerDetails(file, place) }
            } catch (_: IOException) {
                runOnUiThread { toast(R.string.export_failed) }
            }
        }
    }

    private fun offerDetails(file: File, place: String) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.details_saved, place))
            .setPositiveButton(R.string.send) { _, _ -> share(file) }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun switchTo(newScreen: Screen) {
        binding.drawer.close(animate = false)
        binding.accounts.close(animate = false)
        ErrorReport.note("screen $newScreen")
        binding.automation.onGameChange(isThere = false)
        game.close()
        screen = newScreen
        popups.toList().forEach(::closePopup)
        toolbarVisible = newScreen == Screen.BROWSER
        requestedOrientation =
            if (newScreen == Screen.GAME) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        // The game must stay open when it opens another page.
        web.settings.setSupportMultipleWindows(newScreen != Screen.BROWSER)
        updateLayout()
    }

    private fun setToolbarVisible(visible: Boolean) {
        toolbarVisible = visible
        updateLayout()
        if (screen != Screen.BROWSER) return
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        flash.fit(if (immersive) FlashFit.ALWAYS else defaultFit) { width, height ->
            if (immersive) {
                requestedOrientation =
                    if (width > height) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
        }
    }

    private fun updateLayout() {
        web.staysActive = goesOn
        binding.toolbar.isVisible = toolbarVisible
        binding.floatingMenu.isVisible = !toolbarVisible
        binding.mouse.isVisible = screen == Screen.GAME && virtualMouse
        updateMonitor()
        updateDebugMode()
        binding.browser.setBackgroundResource(if (immersive) android.R.color.black else R.color.toolbar)
        binding.root.keepScreenOn = immersive
        WindowCompat.getInsetsController(window, binding.root).run {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (immersive || customViewCallback != null) hide(Type.systemBars()) else show(Type.systemBars())
        }
        ViewCompat.requestApplyInsets(binding.browser)
        updateNavigation()
        updateMenuHint()
    }

    private fun updateMonitor() {
        monitor.isRunning = screen == Screen.GAME && showPerformance
    }

    private fun updateDebugMode() {
        binding.debug.isActive = screen == Screen.GAME && debugMode && virtualMouse && game.isEnabled && !binding.automation.isBusy
        // It has panels of its own, which stay next to that with the flows
        val (left, right) = binding.automation.covered
        binding.debug.setPadding(left, 0, right, 0)
    }

    /**
     * How far the game, which has buttons in its corners, has to stay away from the sides of a screen with round ones.
     * At this distance, they only cut off a few pixels.
     */
    private fun cornerMargin(insets: WindowInsetsCompat): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 0
        val corners = listOf(
            RoundedCorner.POSITION_TOP_LEFT,
            RoundedCorner.POSITION_TOP_RIGHT,
            RoundedCorner.POSITION_BOTTOM_LEFT,
            RoundedCorner.POSITION_BOTTOM_RIGHT,
        )
        return corners.maxOf { insets.toWindowInsets()?.getRoundedCorner(it)?.radius ?: 0 } * 2 / 3
    }

    private fun updateNavigation() {
        binding.back.isEnabled = web.canGoBack()
        binding.forward.isEnabled = web.canGoForward()
        val isSheetOpen = binding.drawer.isOpen || binding.accounts.isOpen
        backCallback.isEnabled = isSheetOpen || customViewCallback != null || popups.isNotEmpty() || immersive || web.canGoBack()
    }

    private fun setUpControls() = with(binding) {
        back.setOnClickListener { web.goBack() }
        forward.setOnClickListener { web.goForward() }
        reload.setOnClickListener { if (loading) web.stopLoading() else web.reload() }
        fullscreen.setOnClickListener { setToolbarVisible(false) }
        drawer.prepare = ::prepareMenu
        drawer.select = ::onMenuAction
        drawer.onVisibility = ::onSheetVisibility
        accounts.accounts = this@MainActivity.accounts
        accounts.findOpen = { this@MainActivity.accounts.current?.takeIf { screen == Screen.GAME } }
        accounts.onOpen = ::openAccount
        accounts.onLogIn = ::logIn
        accounts.onRemove = ::removeLogin
        accounts.openMenu = { openMenu(isBack = true) }
        accounts.onVisibility = ::onSheetVisibility
        menu.setOnClickListener { showMenu() }
        address.setOnFocusChangeListener { _, focused -> if (!focused) showUrl() }
        address.setOnEditorActionListener { _, _, _ ->
            open(Uri.parse(toUrl(address.text.toString().trim())))
            web.requestFocus()
            WindowCompat.getInsetsController(window, address).hide(Type.ime())
            true
        }
        floatingMenu.position = PointF(prefs.getFloat("menu_x", 0f), prefs.getFloat("menu_y", 0.9f))
        floatingMenu.onMoved = { prefs.edit { putFloat("menu_x", it.x).putFloat("menu_y", it.y) } }
        floatingMenu.setOnClickListener { showMenu() }
        floatingMenu.onPlaced = ::placeMenuHint
        binding.game.onPointerIconChange = mouse::invalidate
        debug.game = binding.game
        debug.mouse = mouse
        automation.game = binding.game
        automation.canClick = {
            screen == Screen.GAME && this@MainActivity.game.isConnected && binding.game.isVisible && popups.isEmpty()
        }
        automation.menuButton = floatingMenu
        automation.onRun = {
            applyGameSettings()
            onRunChange()
            iconSize
        }
        automation.pickFile = { importFlow.launch(arrayOf("*/*")) }
        automation.createFile = { exportFlow.launch(it) }
        automation.openMenu = { openMenu(isBack = true) }
        automation.isOnLeft = ::isMenuOnLeft
        automation.onSide = { automation.side = it }
        automation.onVisibility = {
            updateNavigation()
            updateDebugMode()
        }
        menuHint.setOnClickListener { showMenu() }
        menuHint.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeMenuHint() }
    }

    /** What's behind an open sheet can't be used. */
    private fun onSheetVisibility(open: Boolean) {
        if (open) binding.automation.stopClicker()
        binding.browser.importantForAccessibility =
            if (open) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        updateNavigation()
    }

    /** Points out the menu until the player has opened it, as there is nothing else that tells how to change servers. */
    private fun updateMenuHint() {
        val visible = screen == Screen.GAME && !toolbarVisible && !menuKnown
        if (visible == binding.menuHint.isVisible) return
        binding.menuHint.isVisible = visible
        if (visible) menuPulse.start() else menuPulse.run { end(); setCurrentFraction(0f) }
    }

    private fun placeMenuHint() = with(binding) {
        val onLeft = floatingMenu.position.x < 0.5f
        val gap = 16 * resources.displayMetrics.density
        menuHint.setText(if (onLeft) R.string.menu_hint_left else R.string.menu_hint_right)
        menuHint.x =
            if (onLeft) floatingMenu.x + floatingMenu.width + gap
            else floatingMenu.x - menuHint.width - gap
        menuHint.y = (floatingMenu.y + (floatingMenu.height - menuHint.height) / 2f)
            .coerceIn(0f, (content.height - menuHint.height).coerceAtLeast(0).toFloat())
    }

    /** Opens what was closed last, so that there's no way to go every time. */
    private fun showMenu() {
        val automation = binding.automation
        val isLast = automation.isNext || automation.isBusy
        if (!automation.isOpen && isLast && binding.game.isVisible) automation.show() else openMenu()
    }

    private fun openMenu(isBack: Boolean = false) {
        if (screen == Screen.GAME) menuKnown = true
        updateMenuHint()
        WindowCompat.getInsetsController(window, binding.root).hide(Type.ime())
        val mode = when (screen) {
            Screen.GAME -> if (game.isEnabled) R.string.menu_native else R.string.menu_compatible
            Screen.LOGIN -> R.string.menu_login
            Screen.BROWSER -> R.string.menu_browser
        }
        binding.drawer.open(isMenuOnLeft, mode, isBack)
    }

    /** The menu and the panel are always at the same side. Unless the player has chosen one, that's where the button is. */
    private val isMenuOnLeft get() = binding.automation.side ?: (!toolbarVisible && binding.floatingMenu.position.x < 0.5f)

    private fun prepareMenu(menu: Menu) {
        menu.findItem(R.id.close_window).isVisible = popups.isNotEmpty()
        menu.findItem(R.id.enter_game).isVisible =
            screen == Screen.BROWSER || (screen == Screen.LOGIN && accounts.current?.login?.link != null)
        menu.setGroupVisible(R.id.game, screen == Screen.GAME)
        menu.setGroupVisible(R.id.page, toolbarVisible)
        menu.findItem(R.id.automation).run {
            isVisible = screen == Screen.GAME && game.isEnabled
            isEnabled = binding.game.isVisible && popups.isEmpty()
        }
        menu.findItem(R.id.accounts).titleCondensed = accounts.current?.title.orEmpty()
        menu.findItem(R.id.clicker).run {
            isVisible = screen == Screen.GAME && game.isEnabled
            isEnabled = binding.automation.canClick() && !binding.automation.isBusy
        }
        menu.findItem(R.id.virtual_mouse).isChecked = virtualMouse
        menu.findItem(R.id.icon_size).subMenu!!.run {
            if (size() == 0) {
                ICON_SIZES.forEach { add(R.id.icon_size, it, 0, "$it%") }
                setGroupCheckable(R.id.icon_size, true, true)
            }
            findItem(iconSize)?.isChecked = true
        }
        menu.findItem(R.id.hide_friends).isChecked = hideFriends
        menu.findItem(R.id.stay_online).isChecked = stayOnline
        menu.findItem(R.id.smooth).run {
            isChecked = smooth
            isVisible = screen == Screen.GAME && game.isEnabled
        }
        menu.findItem(R.id.show_performance).isChecked = showPerformance
        menu.findItem(R.id.debug_mode).run {
            isChecked = debugMode && virtualMouse
            isVisible = BuildConfig.HAS_DEBUG_MODE && screen == Screen.GAME && game.isEnabled
        }
        menu.findItem(R.id.record_details).run {
            isChecked = DetailLog.isOn
            isVisible = BuildConfig.HAS_DEBUG_MODE && screen == Screen.GAME && game.isEnabled
        }
        menu.findItem(R.id.compatible).run {
            isChecked = !game.isEnabled
            isEnabled = GamePlayer.isSupported
        }
        menu.findItem(R.id.fit_to_screen).isChecked = fitToScreen
        menu.findItem(R.id.show_toolbar).isChecked = toolbarVisible
        menu.findItem(R.id.desktop_site).isChecked = desktopSite
        menu.findItem(R.id.flash).run {
            isChecked = flash.isEnabled
            isEnabled = flash.isSupported
        }
    }

    private fun onMenuAction(item: MenuItem) {
        ErrorReport.note("menu: ${item.title}")
        if (item.groupId == R.id.icon_size) {
            iconSize = item.itemId
            applyGameSettings()
        }
        when (item.itemId) {
            R.id.close_window -> popups.lastOrNull()?.let(::closePopup)
            R.id.enter_game -> enterGame()
            R.id.reload -> reload()
            R.id.choose_server -> web.evaluateJavascript("showServerList()", null)
            R.id.accounts -> binding.accounts.open(isMenuOnLeft, isInPlace = true)
            R.id.automation -> binding.automation.openHome()
            R.id.clicker -> binding.automation.openClicker()
            R.id.activity_preview -> {
                activities?.dismiss()
                activities = ActivityPreviewDialog(this).apply {
                    setOnDismissListener { if (activities === this) activities = null }
                    show()
                }
            }
            R.id.virtual_mouse -> {
                virtualMouse = !virtualMouse
                applyGameSettings()
                updateLayout()
                if (virtualMouse) toast(R.string.virtual_mouse_hint)
            }
            R.id.hide_friends -> {
                hideFriends = !hideFriends
                applyGameSettings()
            }
            R.id.stay_online -> {
                stayOnline = !stayOnline
                web.staysActive = goesOn
            }
            R.id.smooth -> {
                smooth = !smooth
                applyGameSettings()
            }
            R.id.show_performance -> {
                showPerformance = !showPerformance
                updateMonitor()
            }
            R.id.debug_mode -> {
                debugMode = !(debugMode && virtualMouse)
                if (debugMode) virtualMouse = true
                applyGameSettings()
                updateLayout()
                if (debugMode) toast(R.string.debug_mode_hint)
            }
            R.id.record_details -> recordDetails()
            R.id.compatible -> confirmCompatible()
            R.id.export_report -> exportReport()
            R.id.exit -> confirmExit()
            R.id.show_toolbar -> setToolbarVisible(!toolbarVisible)
            R.id.fit_to_screen -> {
                fitToScreen = !fitToScreen
                applyPreferences()
                flash.fit(defaultFit)
                applyGameSettings()
            }
            R.id.flash -> {
                flashEnabled = !flashEnabled
                applyPreferences()
                web.reload()
            }
            R.id.desktop_site -> {
                desktopSite = !desktopSite
                applyPreferences()
                web.reload()
            }
        }
    }

    private fun setUpWebView() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        web = binding.web
        flash = FlashSupport(web, ::onConnectionChange)
        game = NativeGame(web, binding.game, GameListener())
        setUpPage()
        if (!flash.isSupported && !game.isEnabled) toast(R.string.webview_too_old)
    }

    /**
     * Has a new view take the place of the page's, which can't be used any more after its process has ended. The game goes on
     * without its page until that has loaded again. In the background, that would only lead to the same again.
     */
    private fun replacePage() {
        val lost = web
        web = PageView(this)
        binding.content.run {
            addView(web, indexOfChild(lost), lost.layoutParams)
            removeView(lost)
        }
        lost.destroy()
        flash.close()
        flash = FlashSupport(web, ::onConnectionChange)
        game.onPageLost(web)
        setUpPage()

        val now = SystemClock.elapsedRealtime()
        val isRepeated = pageLostAt != 0L && now - pageLostAt < MIN_PAGE_TIME
        pageLostAt = now
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !isRepeated) {
            web.staysActive = goesOn
            loadGame()
        }
    }

    private fun setUpPage() {
        web.webViewClient = PageClient()
        web.webChromeClient = ChromeClient()
        web.setDownloadListener { url, userAgent, disposition, mimeType, _ ->
            if (flash.isEnabled && flash.isSwf(url, mimeType)) flash.play(url)
            else download(url, userAgent, disposition, mimeType)
        }
        web.onPointerIconChange = binding.mouse::invalidate
        if (!binding.game.isVisible) binding.mouse.page = web
        applyPreferences()
    }

    private fun configure(view: WebView) = view.settings.run {
        javaScriptEnabled = true
        domStorageEnabled = true
        mediaPlaybackRequiresUserGesture = false
        useWideViewPort = true
        loadWithOverviewMode = true
        builtInZoomControls = true
        displayZoomControls = false
        userAgentString = if (desktopSite) desktopUserAgent() else null
    }

    private fun applyPreferences() {
        val runsNatively = !GameSettings.usesPage(this)
        flash.configure(flashEnabled && flash.isSupported, defaultFit, withoutGame = runsNatively)
        game.setEnabled(flashEnabled && runsNatively)
        configure(web)
    }

    private fun desktopUserAgent(): String {
        val chrome = Regex("""Chrome/[\d.]+""").find(WebSettings.getDefaultUserAgent(this))?.value
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) $chrome Safari/537.36"
    }

    private fun toUrl(input: String) = when {
        URLUtil.isNetworkUrl(input) -> input
        Patterns.WEB_URL.matcher(input).matches() -> "http://$input"
        else -> SEARCH_URL + Uri.encode(input)
    }

    private fun showUrl() {
        // Nobody else must get to see the login, for example in a screenshot
        val url = web.url?.let { if (GameLink.isOne(it)) it.substringBefore('?') else it }
        if (!binding.address.isFocused) binding.address.setText(url)
    }

    private fun setLoading(value: Boolean) {
        loading = value
        binding.progress.isVisible = value
        binding.reload.setImageResource(if (value) R.drawable.ic_stop else R.drawable.ic_reload)
        binding.reload.contentDescription = getString(if (value) R.string.stop else R.string.reload)
    }

    private val checkBusy = Runnable { watchForBusyPage() }
    private val showBusy = Runnable { binding.busy.isVisible = true }

    /** A script that runs for long freezes the page, as the game does while it starts. Shows that it still works. */
    private fun watchForBusyPage() {
        if (isDestroyed) return
        game.current?.getStats()?.let { stats ->
            binding.busy.isVisible = stats.busyTime > 2_000_000
            binding.root.postDelayed(checkBusy, 1_000)
            return
        }
        binding.root.postDelayed(showBusy, 2_000)
        web.evaluateJavascript("0") {
            if (isDestroyed) return@evaluateJavascript
            binding.root.removeCallbacks(showBusy)
            binding.busy.isVisible = false
            binding.root.postDelayed(checkBusy, 1_000)
        }
    }

    private fun openPopup(): WebView {
        binding.automation.interrupt()
        val popup = WebView(this)
        configure(popup)
        popup.webViewClient = WindowClient()
        popup.webChromeClient = web.webChromeClient
        popup.setDownloadListener { url, userAgent, disposition, mimeType, _ ->
            download(url, userAgent, disposition, mimeType)
        }
        popups.add(popup)
        binding.content.addView(popup, binding.content.indexOfChild(binding.progress))
        updateNavigation()
        return popup
    }

    private fun closePopup(popup: WebView) {
        if (!popups.remove(popup)) return
        binding.content.removeView(popup)
        // It can have been the one for buying Q coins, see pay.js
        popups.lastOrNull()?.evaluateJavascript("window.onCoinsClosed && onCoinsClosed()", null)
        updateNavigation()
        // This can be in response to a call from the window itself, which has to return first.
        binding.root.post(popup::destroy)
    }

    /** Opens a page for paying that is made for computers. It only offers what Tencent doesn't refuse on phones. */
    private fun payHere(url: String, width: Int, height: Int) {
        val page = openPopup()
        page.settings.userAgentString = desktopUserAgent()
        page.webViewClient = PayClient()
        val room = binding.content.run { max(width, height * this.width / max(this.height, 1)) }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val script = assets.open("pay.js").bufferedReader().use { it.readText() }
            WebViewCompat.addDocumentStartJavaScript(page, script.replace("/* width */", "$room").replace("/* coins */", COINS), setOf(PAY_ORIGIN))
        }
        page.loadUrl("$url&disable_channels=$REFUSED_CHANNELS")
    }

    /** Opens a page for paying that is made for phones. */
    private fun payOnPhonePage(url: String) {
        val page = openPopup()
        // Unlike that of the game, the page has to know that this is a phone
        page.settings.userAgentString = null
        page.webViewClient = WindowClient(isPaying = true)
        page.loadUrl(url)
    }

    /** Has the player choose where to pay. With a computer, there are more ways to do that. */
    private fun offerPayment(url: String, width: Int, height: Int) {
        AlertDialog.Builder(this)
            .setMessage(R.string.pay_message)
            .setPositiveButton(R.string.pay_here) { _, _ -> payHere(url, width, height) }
            .setNeutralButton(R.string.copy_pay_link) { _, _ ->
                val clip = ClipData.newPlainText(getString(R.string.app_name), url)
                // Has the system not show it on the screen
                clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                toast(R.string.pay_link_copied)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun hideCustomView() {
        val callback = customViewCallback ?: return
        customViewCallback = null
        binding.customView.removeAllViews()
        binding.customView.isVisible = false
        callback.onCustomViewHidden()
        updateLayout()
    }

    private fun download(url: String, userAgent: String, disposition: String?, mimeType: String?) {
        if (!URLUtil.isNetworkUrl(url)) return toast(R.string.download_unsupported)
        val name = URLUtil.guessFileName(url, disposition, mimeType)
        val request = DownloadManager.Request(Uri.parse(url))
            .setMimeType(mimeType)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .addRequestHeader("User-Agent", userAgent)
        CookieManager.getInstance().getCookie(url)?.let { request.addRequestHeader("Cookie", it) }
        // Before Android 10 the shared folder needs a storage permission.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        } else {
            request.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, name)
        }
        getSystemService(DownloadManager::class.java).enqueue(request)
        toast(R.string.download_started)
    }

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private inner class GameListener : NativeGame.Listener {
        override fun onNavigate(url: String, inNewWindow: Boolean, body: String?) {
            val page = if (inNewWindow) openPopup() else web
            if (body == null) page.loadUrl(url) else page.postUrl(url, body.toByteArray())
        }

        override fun onPay(url: String, width: Int, height: Int) {
            if (binding.automation.isClicking) binding.automation.stopClicker() else offerPayment(url, width, height)
        }

        override fun onPayOnPhone(url: String) {
            if (binding.automation.isClicking) binding.automation.stopClicker() else payOnPhonePage(url)
        }

        override fun onStart(info: GameLink.Info) = onServer(info.server, info.level)

        override fun onConnectionChange(connected: Boolean) {
            if (!connected) binding.automation.stopClicker()
            this@MainActivity.onConnectionChange(connected)
            binding.root.removeCallbacks(offerReload)
            if (!connected && game.age < LOADING_TIME) binding.root.postDelayed(offerReload, RECONNECTION_TIME)
        }

        override fun onVisibilityChange(visible: Boolean) {
            if (!visible) {
                binding.drawer.close(animate = false)
                binding.accounts.close(animate = false)
            }
            binding.backdrop.isVisible = visible
            binding.automation.onGameChange(isThere = visible)
            binding.mouse.page = if (visible) binding.game else web
            updateRefreshRate()
            ViewCompat.requestApplyInsets(binding.browser)
        }

        override fun onCrash() {
            gameCrashed = true
            AlertDialog.Builder(this@MainActivity)
                .setMessage(R.string.game_crashed)
                .setPositiveButton(R.string.reopen) { _, _ -> reload() }
                .setNeutralButton(R.string.export_report) { _, _ -> exportReport() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
                // The user could be about to tap something in the game.
                .setCanceledOnTouchOutside(false)
        }
    }

    /** Does what the page and the windows that it opens have in common. Those for paying go on in other apps by themselves. */
    private open inner class WindowClient(private val isPaying: Boolean = false) : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (screen != Screen.LOGIN) return null
            // The page only goes to another one after the player has logged in, and what they have entered is still there at this moment
            val isDone = GameLink.isOne("${request.url}")
            if (isDone || request.isForMainFrame) runOnUiThread(::savePassword)
            if (!isDone) return null
            runOnUiThread { if (screen == Screen.LOGIN) onLoggedIn("${request.url}") }
            // The game takes the place of the whole page, so it doesn't need to load inside of it.
            return WebResourceResponse("text/html", "utf-8", ByteArray(0).inputStream())
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame || request.url.scheme in WEB_SCHEMES) return false
            // Hand mailto:, tel: and the like to other apps. Local files must stay out of reach of web pages.
            if ((request.hasGesture() || isPaying) && request.url.scheme !in LOCAL_SCHEMES) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url).addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (_: ActivityNotFoundException) {
                    toast(R.string.no_app_for_link)
                }
            }
            return true
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            closePopup(view)
            return true
        }
    }

    private inner class PayClient : WindowClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if ("${request.url}" != COINS) return super.shouldOverrideUrlLoading(view, request)
            payOnPhonePage(COINS)
            return true
        }
    }

    private inner class PageClient : WindowClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
            super.shouldInterceptRequest(view, request) ?: flash.intercept(request)

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            game.onPageStarted()
            view.isInvisible = false
            loadFailed = false
            pageErrors = 0
            outOfMemory = false
            setLoading(!game.isPageLost)
            showUrl()
        }

        override fun onPageFinished(view: WebView, url: String) {
            PageProcess.onPageLoaded(view.context)
            setLoading(false)
            showUrl()
            if (url == GameLink.LOGIN_PAGE) {
                // Going back to the game with the previous login makes no sense.
                view.clearHistory()
                if (clearStorageAfterLoading) WebStorage.getInstance().deleteAllData()
                clearStorageAfterLoading = false
            }
            if (screen == Screen.GAME && GameLink.isOne(url) && !loadFailed) checkLogin()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (screen == Screen.GAME && GameLink.isOne(url)) onServer(GameLink.serverOf(url), null)
            showUrl()
            updateNavigation()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            loadFailed = true
            // The browser's own page about it shows the whole address, which for the game is as good as a password
            view.isInvisible = GameLink.isOne("${request.url}")
            if (game.isPageLost) return
            AlertDialog.Builder(this@MainActivity)
                .setMessage(R.string.load_failed)
                .setPositiveButton(R.string.retry) { _, _ -> web.reload() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (request.isForMainFrame) loadFailed = true
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            ErrorReport.note("page is gone, crashed: ${detail.didCrash()}, priority: ${detail.rendererPriorityAtExit()}")
            if (game.current != null) {
                replacePage()
                return true
            }
            ErrorReport.hasNews = true
            // The WebView is unusable from here on, so start over.
            (view.parent as ViewGroup).removeView(view)
            toast(R.string.page_crashed)
            startActivity(Intent.makeRestartActivityTask(componentName))
            return true
        }
    }

    private inner class ChromeClient : WebChromeClient() {
        override fun onProgressChanged(view: WebView, progress: Int) {
            if (view === web) binding.progress.progress = progress
        }

        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR && pageErrors++ < MAX_PAGE_ERRORS) {
                ErrorReport.note("page error: ${message.message().take(1_000)}")
            }
            if (message.message() == OUT_OF_MEMORY) onOutOfMemory()
            return false
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            (resultMsg.obj as WebView.WebViewTransport).webView = openPopup()
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) = closePopup(window)

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            customViewCallback = callback
            binding.customView.addView(view)
            binding.customView.isVisible = true
            updateLayout()
        }

        override fun onHideCustomView() = hideCustomView()

        override fun onShowFileChooser(
            view: WebView,
            callback: ValueCallback<Array<Uri>>,
            params: FileChooserParams,
        ): Boolean {
            try {
                fileChooser.launch(params.createIntent())
            } catch (_: ActivityNotFoundException) {
                return false
            }
            fileCallback = callback
            return true
        }
    }

    private companion object {
        const val HAS_FLASH = "document.querySelector('object, embed, ruffle-object, ruffle-embed') !== null"
        const val SEARCH_URL = "https://www.bing.com/search?q="
        const val PAY_ORIGIN = "https://pay.qq.com"

        /** Where phones buy Q coins. */
        const val COINS = "$PAY_ORIGIN/h5/index.shtml?m=buy&c=qqacct_save"

        /** WeChat and the wallet of QQ. The codes that they need are only made for computers. */
        const val REFUSED_CHANNELS = "wechat,qqwallet"
        const val CONNECTION_TIMEOUT = 3 * 60_000L

        /** How long the game can take to load, and to open another connection after one was closed. */
        const val LOADING_TIME = 2 * 60_000L
        const val RECONNECTION_TIME = 10_000L

        /** If the process of a page ends sooner than this, loading the page again probably wouldn't help. */
        const val MIN_PAGE_TIME = 60_000L
        const val MAX_PAGE_ERRORS = 50

        /** What Ruffle writes to the console right before it stops. */
        const val OUT_OF_MEMORY = "Ruffle is out of memory"
        val ICON_SIZES = listOf(100, 115, 130, 150)
        val WEB_SCHEMES = setOf("http", "https", "about", "blob", "data", "javascript")
        val LOCAL_SCHEMES = setOf("file", "content")
    }
}
