package com.authrec

import android.app.Activity
import android.app.Dialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import com.authrec.ui.Glass
import com.authrec.ui.GlassDialog
import com.authrec.ui.UiKit
import com.authrec.ui.dp
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * "Check for updates": asks GitHub for AuthRec's releases, shows what is newer (pre-releases too)
 * and installs the one chosen. **Only on the user's tap**: nothing is looked up when the app opens
 * (owner, 2026-12-31: asking for the network by itself would be odd), and the request says nothing
 * about the phone or its user.
 *
 * What is downloaded has to be the file GitHub lists (size and SHA-256), AuthRec, no older than
 * what's installed, and signed with the installed app's certificate; then Android's own installer
 * asks and installs. A copy signed with another certificate (a debug build, a fork's) can't be
 * replaced by a release: Android would want it uninstalled first, which deletes its settings and
 * looks, so there it only says so.
 */
internal object Updates {
    private const val TAG = "AuthRec"
    private const val API = "https://api.github.com/repos/lahaan/AuthRec/releases?per_page=30"
    private const val DOWNLOADS = "https://github.com/lahaan/AuthRec/releases/download/"
    /** SHA-256 of the certificate the releases on GitHub are signed with. */
    private const val RELEASE_CERT = "d7fb302435d275c53c9b31edd88c83b8b9186142cf25c2272facc00eb4fa8357"

    /** A message for the user, as it is. */
    private class Told(message: String) : IOException(message)

    /** One check or download; [conn] is there to be cut off from outside. */
    private class Job {
        @Volatile var cancelled = false
        @Volatile var conn: HttpURLConnection? = null
        fun cancel() {
            cancelled = true
            // (Closing a connection is network work, which the main thread mayn't do.)
            Thread { runCatching { conn?.disconnect() } }.start()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var job: Job? = null
    /** Carries on once the user is back from the system's "Install unknown apps" screen. */
    private var afterPermission: (() -> Unit)? = null

    private fun dir(context: Context) = File(context.cacheDir, "update")

    /** [turn]: the pose the controls are in, for the dialogs (see [GlassDialog]). */
    fun check(activity: CameraActivity, turn: Int = 0) {
        if (refuseNow(activity, turn)) return
        job?.cancel()
        afterPermission = null
        val j = Job().also { job = it }
        val kit = UiKit(activity, glass = true)
        val installed = installed(activity).versionName ?: "0"
        val wait = GlassDialog.message(activity, kit, "Checking for updates…", "Asking GitHub for AuthRec's releases.",
            listOf(GlassDialog.Action("Cancel") { j.cancel() }), turn)
        wait.setOnCancelListener { j.cancel() }
        Thread({
            dir(activity).deleteRecursively()
            val result = runCatching { fetch(j) }
            main.post {
                if (j.cancelled || activity.isDestroyed) return@post
                wait.dismiss()
                result.onFailure { e ->
                    EventLog.log("Update check failed: $e")
                    tell(activity, turn, "Couldn't check for updates", why(e))
                }.onSuccess { all ->
                    val offers = Releases.offers(all, installed)
                    EventLog.log("Update check: $installed installed, ${if (offers.isEmpty()) "nothing newer" else "newer: " + offers.joinToString { it.tag }}")
                    if (offers.isEmpty()) {
                        tell(activity, turn, "You have the newest version", "AuthRec $installed. Nothing newer on GitHub, pre-releases included.")
                    } else offer(activity, turn, installed, offers)
                }
            }
        }, "update check").start()
    }

    /** From the camera's onResume: back from the permission screen, with it or without. */
    fun resumed(activity: CameraActivity) {
        val go = afterPermission ?: return
        afterPermission = null
        if (activity.packageManager.canRequestPackageInstalls()) go()
        else tell(activity, 0, "Not updated", "Android only lets AuthRec install an update once you allow it there. Nothing was downloaded.")
    }

    // ---- What's new ----

    private fun offer(a: CameraActivity, turn: Int, installed: String, offers: List<Releases.Release>) {
        val kit = UiKit(a, glass = true)
        // Told before anything is downloaded: Android would turn the release down at the very end.
        val ours = certificates(installed(a, PackageManager.GET_SIGNING_CERTIFICATES)).let { it.isEmpty() || RELEASE_CERT in it }
        var chosen = offers.first()
        val title = kit.label("", 18f).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        val facts = kit.label("", 12f, dim = true)
        val notes = kit.label("", 14f, dim = true).apply { setLineSpacing(0f, 1.15f) }
        fun show() {
            title.text = "AuthRec ${chosen.name}"
            facts.text = (if (chosen.preRelease) "Pre-release: newer, but tried less · " else "") +
                "${date(chosen.date)} · ${mb(chosen.apkBytes)} · you have $installed"
            notes.text = Releases.plainNotes(chosen.notes).ifEmpty { "(No notes.)" }
        }
        val text = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.dp(24), a.dp(20), a.dp(24), a.dp(4))
            addView(title)
            addView(facts, below(a, 2))
            if (offers.size > 1) {
                var mark: (Int) -> Unit = {}
                val (row, m) = kit.segmented(offers.map { it.name + if (it.preRelease) "" else " (full release)" }) { i ->
                    chosen = offers[i]
                    mark(i)
                    show()
                }
                mark = m
                m(0)
                addView(row, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = a.dp(10) })
            }
            if (ours) addView(kit.label("Your settings, looks and clips stay. AuthRec closes while it's installed; open it again afterwards.", 14f), below(a, 10))
            else addView(kit.label("This is a test build, signed with another key than the releases: Android can't update " +
                "it in place. Uninstalling it first would delete AuthRec's settings and looks (clips and photos stay).", 14f), below(a, 10))
            addView(notes, below(a, 10))
        }
        show()
        GlassDialog.show(a, kit, ScrollView(a).apply { addView(text) },
            if (ours) listOf(GlassDialog.Action("Not now"), GlassDialog.Action("Update", main = true) { allowed(a, turn) { download(a, turn, chosen) } })
            else listOf(GlassDialog.Action("Open on GitHub") { open(a, turn, chosen.page) }, GlassDialog.Action("OK", main = true)), turn)
    }

    private fun open(a: Activity, turn: Int, page: String) {
        runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page))) }
            .onFailure { tell(a, turn, "No browser", page) }
    }

    /** Runs [go] once Android lets AuthRec ask for an install, by way of its settings screen if need be. */
    private fun allowed(a: Activity, turn: Int, go: () -> Unit) {
        if (a.packageManager.canRequestPackageInstalls()) return go()
        val kit = UiKit(a, glass = true)
        GlassDialog.message(a, kit, "One permission first", "Android asks whether AuthRec may install apps. It's used for this " +
            "update only; you can take it back afterwards. The next screen is Android's: switch it on for AuthRec, then come back.",
            listOf(GlassDialog.Action("Cancel"), GlassDialog.Action("Continue", main = true) {
                afterPermission = go
                runCatching { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}"))) }
                    .onFailure {
                        afterPermission = null
                        tell(a, turn, "Not updated", "This phone has no screen for allowing it. Get the APK from github.com/lahaan/AuthRec/releases.")
                    }
            }), turn)
    }

    // ---- Download and install ----

    private fun download(a: CameraActivity, turn: Int, release: Releases.Release) {
        if (refuseNow(a, turn)) return
        val j = Job().also { job = it }
        val kit = UiKit(a, glass = true)
        val state = kit.label("Connecting…", 14f, dim = true)
        val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(Glass.ACCENT)
        }
        val dialog = GlassDialog.show(a, kit, LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.dp(24), a.dp(20), a.dp(24), a.dp(4))
            addView(kit.label("Updating to ${release.name}", 18f).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
            addView(state, below(a, 10))
            addView(bar, below(a, 8))
        }, listOf(GlassDialog.Action("Cancel") { j.cancel() }), turn)
        dialog.setOnCancelListener { j.cancel() }
        keepOpen(dialog)
        var shown = 0L
        Thread({
            val file = File(dir(a).apply { deleteRecursively(); mkdirs() }, "AuthRec.apk")
            val result = runCatching {
                fetchApk(j, release, file) { done ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - shown > 100 || done == release.apkBytes) {
                        shown = now
                        main.post {
                            state.text = "${mb(done)} of ${mb(release.apkBytes)}"
                            bar.progress = (done * 1000 / release.apkBytes.coerceAtLeast(1)).toInt()
                        }
                    }
                }
                main.post { state.text = "Checking it…" }
                verify(a, file)
                if (j.cancelled) throw IOException("cancelled")
                if (a.capturing) throw Told("Stop the recording first, then update.")
                main.post { state.text = "Handing it to Android…" }
                install(a, turn, file, release)
            }
            dir(a).deleteRecursively()  // the installer has its own copy
            main.post {
                if (!a.isDestroyed) dialog.dismiss()
                if (j.cancelled || a.isDestroyed) return@post
                result.onFailure { e ->
                    EventLog.log("Update to ${release.tag} failed: $e")
                    tell(a, turn, "Not updated", why(e))
                }
            }
        }, "update").start()
    }

    /** A tap beside the panel closes a dialog; with a download behind it that would be a slip that costs it. */
    private fun keepOpen(dialog: Dialog) {
        dialog.findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)?.setOnClickListener(null)
    }

    /** Checks the file is an AuthRec this phone can put over the installed one. */
    private fun verify(context: Context, file: File) {
        val mine = installed(context, PackageManager.GET_SIGNING_CERTIFICATES)
        val theirs = context.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw Told("The download isn't an app this phone can read.")
        if (theirs.packageName != context.packageName) throw Told("The download isn't AuthRec (${theirs.packageName}).")
        if (theirs.longVersionCode < mine.longVersionCode) throw Told("That version is older than the one installed, and Android only goes forward.")
        // (An archive's certificates may come back empty on some Androids: then the installer, which checks them anyway, decides.)
        val certs = certificates(theirs)
        if (certs.isNotEmpty() && certs != certificates(mine)) {
            throw Told("The download is signed with another key than this copy of AuthRec, so Android can't update it in place. Nothing was changed.")
        }
    }

    /** Copies [file] into an install session; Android then asks the user and installs. */
    private fun install(a: Activity, turn: Int, file: File, release: Releases.Release) {
        val app = a.applicationContext
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(file.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("AuthRec", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out, 1 shl 16) }
                    session.fsync(out)
                }
                asked = Asked(a, turn, release.tag)
                val status = PendingIntent.getBroadcast(app, id, Intent(app, Status::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                EventLog.log("Update to ${release.tag}: handed to the installer")
                session.commit(status.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    /** Whose tap the running install came from. */
    private class Asked(val activity: Activity, val turn: Int, val tag: String)
    private var asked: Asked? = null

    /**
     * What Android's installer has to say: first its question to the user, to be opened by us, then
     * how it ended (not a success: Android closes the app for that one). In the manifest and not
     * exported, as it opens an intent it is handed: no other app may send it one.
     */
    class Status : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val from = asked ?: return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                val ask = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                runCatching { from.activity.startActivity(ask) }.onFailure { Log.w(TAG, "installer's question", it) }
                return
            }
            asked = null
            val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            EventLog.log("Update to ${from.tag}: installer status $status ${message ?: ""}")
            when (status) {
                PackageInstaller.STATUS_SUCCESS -> {}
                PackageInstaller.STATUS_FAILURE_ABORTED -> tell(from.activity, from.turn, "Not updated", "The installation was cancelled. AuthRec is as it was.")
                else -> tell(from.activity, from.turn, "Not updated", "Android turned the update down: ${message ?: "status $status"}. AuthRec is as it was.")
            }
        }
    }

    // ---- GitHub ----

    private fun fetch(j: Job): List<Releases.Release> {
        val conn = connect(j, API).apply { setRequestProperty("Accept", "application/vnd.github+json") }
        try {
            val code = conn.responseCode
            if ((code == 403 || code == 429) && conn.getHeaderField("X-RateLimit-Remaining") == "0") {
                val at = conn.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
                throw Told("GitHub answers only so many of these an hour from one network, and that's used up." +
                    (at?.let { " Try again after ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it * 1000))}." } ?: " Try again later."))
            }
            if (code != 200) throw Told("GitHub answered with an error (HTTP $code). Try again later.")
            return parse(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    /** GitHub's list as [Releases.Release]s, without drafts and those with no APK of ours. */
    private fun parse(json: String): List<Releases.Release> {
        val list = JSONArray(json)
        return (0 until list.length()).mapNotNull { i ->
            val r = list.getJSONObject(i)
            if (r.optBoolean("draft")) return@mapNotNull null
            val assets = r.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") && it.getString("browser_download_url").startsWith(DOWNLOADS) } ?: return@mapNotNull null
            val tag = r.getString("tag_name")
            Releases.Release(tag, r.optBoolean("prerelease") || '-' in tag, r.optString("published_at"),
                if (r.isNull("body")) "" else r.optString("body"), r.getString("html_url"),
                apk.getString("browser_download_url"), apk.getLong("size"),
                if (apk.isNull("digest")) null else apk.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"))
        }
    }

    private fun fetchApk(j: Job, release: Releases.Release, file: File, progress: (Long) -> Unit) {
        val conn = connect(j, release.apkUrl)
        val sha = MessageDigest.getInstance("SHA-256")
        var done = 0L
        try {
            if (conn.responseCode != 200) throw Told("GitHub answered with an error (HTTP ${conn.responseCode}). Try again later.")
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (j.cancelled) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        done += n
                        if (done > release.apkBytes) break
                        out.write(buf, 0, n)
                        sha.update(buf, 0, n)
                        progress(done)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        val hash = sha.digest().joinToString("") { "%02x".format(it) }
        if (done != release.apkBytes || (release.sha256 != null && !hash.equals(release.sha256, ignoreCase = true))) {
            throw Told("The download came out different from the file on GitHub. Nothing was installed; try again.")
        }
    }

    /** (Redirects are followed, and HttpURLConnection never leaves HTTPS for HTTP by one.) */
    private fun connect(j: Job, url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 20_000
        useCaches = false
        setRequestProperty("User-Agent", "AuthRec")
        j.conn = this
    }

    // ---- Small things ----

    /** The camera is needed for something else just now: says so and returns true. */
    private fun refuseNow(a: CameraActivity, turn: Int): Boolean {
        if (!a.capturing) return false
        tell(a, turn, "Recording", "Stop the recording first, then update.")
        return true
    }

    private fun why(e: Throwable) = when (e) {
        is Told -> e.message!!
        is IOException -> "No connection to GitHub. Check that the phone is online and try again."
        else -> "Something went wrong: ${e.message ?: e.javaClass.simpleName}"
    }

    private fun tell(a: Activity, turn: Int, title: String, text: String) {
        if (a.isDestroyed) return
        GlassDialog.message(a, UiKit(a, glass = true), title, text, listOf(GlassDialog.Action("OK", main = true)), turn)
    }

    private fun installed(context: Context, flags: Int = 0): PackageInfo = context.packageManager.getPackageInfo(context.packageName, flags)

    private fun certificates(info: PackageInfo): Set<String> = info.signingInfo?.apkContentsSigners.orEmpty().map { s ->
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }.toSet()

    private fun below(a: Activity, margin: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = a.dp(margin) }

    private fun mb(bytes: Long) = "%.1f MB".format(bytes / 1e6)

    private fun date(iso: String) = runCatching {
        val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(iso)!!
        SimpleDateFormat("d MMM yyyy", Locale.UK).format(utc)
    }.getOrDefault(iso.take(10))
}
