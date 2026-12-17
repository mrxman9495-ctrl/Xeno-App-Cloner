package com.xeno.appcloner

import android.app.Activity
import android.app.PendingIntent
import android.app.AlertDialog
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.UserManager
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private val navy = Color.parseColor("#071126")
    private val card = Color.parseColor("#0E1E3D")
    private val cyan = Color.parseColor("#00E5FF")
    private val gold = Color.parseColor("#FFC107")
    private val muted = Color.parseColor("#9FB3C8")

    data class AppItem(val label: String, val pkg: String, val version: String, val info: ApplicationInfo, val sizeBytes: Long, val splits: Int)

    private var allApps: List<AppItem> = emptyList()
    private var showSystem = false
    private var lastQuery = ""
    private var shownApps: List<AppItem> = emptyList()
    private lateinit var adapter: AppAdapter
    private lateinit var statusText: TextView
    private lateinit var rootBtn: Button
    private var rootMode: Boolean
        get() = getSharedPreferences("xeno", MODE_PRIVATE).getBoolean("root_mode", false)
        set(v) { getSharedPreferences("xeno", MODE_PRIVATE).edit().putBoolean("root_mode", v).apply() }
    private val iconCache = mutableMapOf<String, Drawable>()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int = 18, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color); cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }
    private fun tv(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
    private fun actionButton(text: String, bg: Int, fg: Int = navy): Button =
        Button(this).apply {
            this.text = text; textSize = 14f; setTextColor(fg); isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD; background = rounded(bg, 14)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(8) }
        }
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(navy)
            setPadding(dp(16), dp(18), dp(16), dp(10))
        }
        // header
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0)
            addView(tv("XENO App Cloner", 23f, Color.WHITE, true))
            addView(tv("v1.2 • Split clone • Root Mode (optional)", 13f, cyan))
        }
        header.addView(logo); header.addView(titles)
        root.addView(header)

        statusText = tv("App list লোড হচ্ছে…", 13f, muted).apply { setPadding(0, dp(12), 0, dp(4)) }
        root.addView(statusText)

        // top actions
        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dualBtn = actionButton("Dual App Guide", gold).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(6) }
            setOnClickListener { showDualGuide() }
        }
        val profileBtn = actionButton("Work Profile", cyan).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(6) }
            setOnClickListener { openWorkProfile() }
        }
        topRow.addView(dualBtn); topRow.addView(profileBtn)
        root.addView(topRow)
        val infoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val infoBtn = actionButton("কোন app clone হবে / হবে না?", card).apply {
            setTextColor(gold)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) }
            setOnClickListener { showCloneInfo() }
        }
        val sysBtn = actionButton("System app দেখাও", card).apply {
            setTextColor(cyan)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(6) }
            setOnClickListener {
                showSystem = !showSystem
                text = if (showSystem) "System app লুকাও" else "System app দেখাও"
                statusText.text = "App list লোড হচ্ছে…"
                loadApps()
            }
        }
        infoRow.addView(infoBtn); infoRow.addView(sysBtn)
        root.addView(infoRow)
        rootBtn = actionButton("", card).apply {
            setTextColor(gold)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(8) }
            setOnClickListener { toggleRootMode() }
        }
        root.addView(rootBtn)
        updateRootButton()

        val search = EditText(this).apply {
            hint = "App খুঁজো… (নাম বা package)"
            setHintTextColor(muted); setTextColor(Color.WHITE); textSize = 15f
            background = rounded(card, 14, cyan); setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(10) }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { filter(s?.toString() ?: "") }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        root.addView(search)

        adapter = AppAdapter()
        val list = ListView(this).apply {
            divider = null; dividerHeight = dp(8)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) }
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> showAppActions(shownApps[pos]) }
        }
        root.addView(list)
        setContentView(root)
        loadApps()
    }

    private fun loadApps() {
        thread {
            val pm = packageManager
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { showSystem || (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || (it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 }
                .filter { it.packageName != packageName }
                .map { info ->
                    val pi = try { pm.getPackageInfo(info.packageName, 0) } catch (e: Exception) { null }
                    var size = File(info.sourceDir).length()
                    val splits = info.splitSourceDirs?.size ?: 0
                    info.splitSourceDirs?.forEach { size += File(it).length() }
                    AppItem(
                        pm.getApplicationLabel(info).toString(), info.packageName,
                        pi?.versionName ?: "?", info, size, splits
                    )
                }
                .sortedBy { it.label.lowercase() }
            runOnUiThread {
                allApps = apps; filter(lastQuery)
                val profiles = (getSystemService(Context.USER_SERVICE) as UserManager).userProfiles.size
                statusText.text = "${apps.size}টা app পাওয়া গেছে • Profile: ${profiles}টা" +
                    if (profiles > 1) " (Dual/Work profile আছে ✓)" else ""
            }
        }
    }

    private fun filter(q: String) {
        lastQuery = q
        shownApps = if (q.isBlank()) allApps else allApps.filter {
            it.label.contains(q, true) || it.pkg.contains(q, true)
        }
        adapter.notifyDataSetChanged()
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    inner class AppAdapter : BaseAdapter() {
        override fun getCount() = shownApps.size
        override fun getItem(pos: Int) = shownApps[pos]
        override fun getItemId(pos: Int) = pos.toLong()
        override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
            val app = shownApps[pos]
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = rounded(card, 16); setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val icon = ImageView(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
                val d = iconCache.getOrPut(app.pkg) { packageManager.getApplicationIcon(app.info) }
                setImageDrawable(d)
            }
            val texts = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(tv(app.label, 16f, Color.WHITE, true))
                addView(tv("${app.pkg} • v${app.version} • ${fmtSize(app.sizeBytes)}" + if (app.splits > 0) " • split×${app.splits}" else "", 12f, muted))
            }
            val cloneTag = tv("CLONE", 11f, gold, true).apply {
                background = rounded(Color.parseColor("#2A2100"), 10, gold)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            row.addView(icon); row.addView(texts); row.addView(cloneTag)
            return row
        }
    }

    // ---------- app actions ----------
    private fun showAppActions(app: AppItem) {
        val pi = try { packageManager.getPackageInfo(app.pkg, 0) } catch (e: Exception) { null }
        val installed = pi?.let { SimpleDateFormat("dd MMM yyyy", Locale.US).format(Date(it.firstInstallTime)) } ?: "?"
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(14))
            addView(tv(app.label, 20f, Color.WHITE, true))
            addView(tv("${app.pkg}\nVersion ${app.version} • Size ${fmtSize(app.sizeBytes)}" +
                (if (app.splits > 0) " • ${app.splits}টা split APK" else "") +
                "\nInstall: $installed • Target SDK ${app.info.targetSdkVersion}", 13f, muted))
        }
        val dialog = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(content) }).create()
        fun addBtn(text: String, bg: Int, action: () -> Unit) {
            content.addView(actionButton(text, bg).apply { setOnClickListener { dialog.dismiss(); action() } })
        }
        if (app.splits > 0) addBtn("Split Clone বানাও (Muse/বড় app — সেরা)", gold) { confirmClone(app, splitMode = true) }
        addBtn("Clone APK বানাও (এক file, আলাদা account)", if (app.splits > 0) cyan else gold) { confirmClone(app, splitMode = false) }
        addBtn("Clone crash / বের করে দিলে কী করবো?", card) { showCrashGuide(app) }
        (content.getChildAt(content.childCount - 1) as Button).setTextColor(gold)
        if (rootMode) {
            addBtn("Root: Clone data clear করো", card) { rootClearClone(app) }
            (content.getChildAt(content.childCount - 1) as Button).setTextColor(cyan)
            addBtn("Root: Clone-কে সব permission দাও", card) { rootGrantClone(app) }
            (content.getChildAt(content.childCount - 1) as Button).setTextColor(cyan)
            addBtn("Root: Clone force stop + খোলো", card) { rootRestartClone(app) }
            (content.getChildAt(content.childCount - 1) as Button).setTextColor(cyan)
        }
        addBtn("APK Backup / Extract করো", cyan) { extractApk(app) }
        addBtn("Clone Shortcut বানাও (home screen)", card, ) { makeShortcut(app) }
        // fix text color for dark button
        (content.getChildAt(content.childCount - 1) as Button).setTextColor(Color.WHITE)
        addBtn("App খোলো", card) {
            val i = packageManager.getLaunchIntentForPackage(app.pkg)
            if (i != null) startActivity(i) else toast("এই app খোলা যায় না")
        }
        (content.getChildAt(content.childCount - 1) as Button).setTextColor(Color.WHITE)
        addBtn("App Info (Settings)", card) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.pkg}")))
        }
        (content.getChildAt(content.childCount - 1) as Button).setTextColor(Color.WHITE)
        dialog.show()
        dialog.window?.setBackgroundDrawable(rounded(navy, 20, cyan))
    }

    private fun clonePackageName(oldPkg: String): String {
        // Same length as original: lets us rename package references inside
        // dex/native/assets too, so far more apps actually run as clones.
        // Try changing the last letters first, then earlier ones, so a
        // second/third clone of the same app also gets a fresh package.
        val positions = oldPkg.indices.reversed().filter { oldPkg[it].isLetter() }
        for (pos in positions.take(4)) {
            for (c in listOf('x', 'y', 'z', 'q', 'w', 'k', 'j')) {
                if (c == oldPkg[pos]) continue
                val candidate = oldPkg.substring(0, pos) + c + oldPkg.substring(pos + 1)
                val exists = try { packageManager.getPackageInfo(candidate, 0); true } catch (e: Exception) { false }
                if (!exists) return candidate
            }
        }
        return oldPkg + "x"
    }

    private fun knownProblem(app: AppItem): String? {
        val p = app.pkg.lowercase(); val l = app.label.lowercase()
        return when {
            p.contains("bkash") || p.contains("nagad") || p.contains("rocket") ||
            p.contains("bank") || l.contains("bank") || p.contains("paytm") || p.contains("phonepe") ->
                "এটা banking/payment app — clone চলবে না বললেই চলে (signature check)। Dual App / Work Profile ব্যবহার করো।"
            p == "com.netflix.mediaclient" || p.contains("primevideo") || p.contains("hotstar") ->
                "DRM video app — clone-এ video চলবে না।"
            p.contains("freefire") || p.contains("tencent.ig") || p.contains("pubg") || p.contains("codm") ->
                "Anti-cheat game — clone-এ login/ban ঝুঁকি আছে। Clone না করাই ভালো।"
            p.startsWith("com.google.android.") || p == "com.android.vending" ->
                "Google-এর নিজের app — clone চলবে না।"
            p == "com.whatsapp" || p == "com.whatsapp.w4b" ->
                "WhatsApp clone অনেক সময় চলে, কিন্তু registration-এ আটকাতে পারে। Samsung Dual Messenger-এ WhatsApp সবচেয়ে ভালো চলে।"
            p.contains("muse") || l.contains("muse") || p.contains("meta.ai") || l.contains("meta ai") ->
                "Muse / Meta AI clone বানানো যাবে (split merge + streaming v1.1), install-ও হওয়ার কথা। কিন্তু login Google/Meta signature check-এ আটকাতে পারে — clone-এ sign-in না হলে Dual App / Work Profile-এ Muse চালাও, ওখানে login ঠিক থাকে।"
            else -> null
        }
    }

    private fun firebaseWarning(app: AppItem): String? {
        return try {
            val ai = packageManager.getApplicationInfo(app.pkg, PackageManager.GET_META_DATA)
            val keys = ai.metaData?.keySet()?.joinToString(" ")?.lowercase() ?: ""
            if (keys.contains("firebase") || keys.contains("google_app_id") || keys.contains("gcm") || keys.contains("fcm"))
                "এই app-এ Firebase/Google services আছে। Clone-এ push notification আর Google login কাজ নাও করতে পারে (signature বদলে যায়)। App খুললেও login আটকালে Dual App / Work Profile ব্যবহার করো।"
            else null
        } catch (e: Exception) { null }
    }

    private fun showCloneInfo() {
        val msg = "✓ Clone সাধারণত চলে:\n" +
            "• Facebook, Messenger, Instagram, Telegram, IMO (login আবার করতে হবে)\n" +
            "• বেশিরভাগ সাধারণ app, shopping, news, tools\n" +
            "• অনেক offline game\n\n" +
            "⚠ চলতেও পারে, নাও পারে:\n" +
            "• WhatsApp (registration আটকাতে পারে)\n" +
            "• Google login লাগে এমন app\n" +
            "• Split APK-ওয়ালা বড় app — Muse-সহ (v1.1-এ split merge + streaming, install হওয়ার কথা; login signature check-এ আটকাতে পারে)\n" +
            "• Firebase/Google login-ওয়ালা app (push/login নাও চলতে পারে)\n\n" +
            "✗ Clone চলবে না:\n" +
            "• Banking / bKash / Nagad / payment app\n" +
            "• Netflix / Prime Video (DRM)\n" +
            "• Free Fire / PUBG (anti-cheat, ban ঝুঁকি)\n" +
            "• Google-এর নিজের app, Play Store\n\n" +
            "Clone না চললে Dual App / Work Profile-এ সব app-ই চলে — ওটাই সবচেয়ে নিরাপদ উপায়।\n\n" +
            "তোমার Galaxy A07-তে Samsung Dual Messenger আছে: Settings → Advanced features → Dual Messenger।"
        AlertDialog.Builder(this).setTitle("কোন app clone হবে?").setMessage(msg)
            .setPositiveButton("Dual Guide") { _, _ -> showDualGuide() }
            .setNegativeButton("বন্ধ", null).show()
    }

    private fun confirmClone(app: AppItem, splitMode: Boolean = false) {
        val newPkg = clonePackageName(app.pkg)
        val warn = StringBuilder()
        knownProblem(app)?.let { warn.append("⚠ $it\n\n") }
        firebaseWarning(app)?.let { warn.append("⚠ $it\n\n") }
        if (app.sizeBytes > 150L * 1024 * 1024) warn.append("বড় app (${fmtSize(app.sizeBytes)}) — clone হতে কয়েক মিনিট লাগতে পারে, phone-এ প্রায় ${fmtSize(app.sizeBytes * 2)} খালি জায়গা রাখো।\n\n")
        warn.append("Clone package: $newPkg\n")
        warn.append(if (splitMode) "Mode: Split clone — base + সব split আলাদা APK হিসেবে install হবে, resources/native lib ঠিক থাকবে (Muse-এর মতো app-এর জন্য সেরা)।\n\n"
                    else "Mode: এক file-এ merge করা clone। বড় split app crash করলে Split Clone ব্যবহার করো।\n\n")
        if (rootMode) warn.append("Root Mode ON: install root দিয়ে হবে (pm install-multiple), unknown-sources prompt লাগবে না।\n\n")
        warn.append("✓ আলাদা data, আলাদা account login করা যাবে\n")
        warn.append("✓ আসল app-এর কোনো ক্ষতি হবে না\n")
        if (app.splits > 0) warn.append("✓ ${app.splits}টা split APK merge করে দেওয়া হবে\n")
        warn.append("\n⚠ Banking/payment, DRM (Netflix), anti-cheat game (Free Fire/PUBG) clone-এ চলবে না। Google login কিছু app-এ কাজ নাও করতে পারে।\n")
        warn.append("\nClone বানাতে একটু সময় লাগবে।")
        AlertDialog.Builder(this)
            .setTitle("${app.label} Clone")
            .setMessage(warn.toString())
            .setPositiveButton("Clone বানাও") { _, _ -> if (splitMode) buildCloneSplit(app, newPkg) else buildClone(app, newPkg) }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun buildClone(app: AppItem, newPkg: String) {
        val progressText = tv("শুরু হচ্ছে…", 15f, Color.WHITE)
        val bar = ProgressBar(this).apply { isIndeterminate = true }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(18), dp(22), dp(18))
            addView(tv("${app.label} Clone বানানো হচ্ছে", 17f, Color.WHITE, true))
            addView(bar); addView(progressText)
        }
        val dialog = AlertDialog.Builder(this).setView(box).setCancelable(false).create()
        dialog.show(); dialog.window?.setBackgroundDrawable(rounded(navy, 20, cyan))
        thread {
            try {
                val dir = File(getExternalFilesDir(null), "Clones").apply { mkdirs() }
                val out = File(dir, "${app.label.replace(Regex("[^A-Za-z0-9]"), "_")}-clone.apk")
                CloneEngine.makeCloneApk(this, File(app.info.sourceDir), app.pkg, newPkg, out,
                    app.info.splitSourceDirs?.map { File(it) } ?: emptyList()) { msg ->
                    runOnUiThread { progressText.text = msg }
                }
                // also copy to Downloads for keeping
                copyToDownloads(out, "XenoCloner")
                runOnUiThread {
                    dialog.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("Clone তৈরি ✓")
                        .setMessage("${app.label} 2 clone বানানো হয়েছে (${fmtSize(out.length())})।\nDownloads/XenoCloner-এও রাখা হয়েছে।\n\nএখন install করবে?")
                        .setPositiveButton("Install করো") { _, _ -> installApk(out) }
                        .setNegativeButton("পরে", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    dialog.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("Clone হয়নি")
                        .setMessage("এই app-টা clone করা যায়নি: ${e.message}\n\nDual App / Work Profile দিয়ে চেষ্টা করো — ওটা সব app-এ কাজ করে।")
                        .setPositiveButton("Dual Guide") { _, _ -> showDualGuide() }
                        .setNegativeButton("ঠিক আছে", null)
                        .show()
                }
            }
        }
    }

    private fun installApk(file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            toast("আগে XENO App Cloner-কে install permission দাও")
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        val uri = SimpleFileProvider.uriFor(file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun copyToDownloads(file: File, folder: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                true
            } else false
        } catch (e: Exception) { false }
    }

    private fun extractApk(app: AppItem) {
        toast("APK backup হচ্ছে…")
        thread {
            try {
                val files = mutableListOf(File(app.info.sourceDir))
                app.info.splitSourceDirs?.forEach { files.add(File(it)) }
                var ok = 0
                val dir = File(getExternalFilesDir(null), "Backups/${app.pkg}").apply { mkdirs() }
                for ((idx, f) in files.withIndex()) {
                    val name = if (idx == 0) "${app.label.replace(Regex("[^A-Za-z0-9]"), "_")}-${app.version}.apk"
                               else "${app.pkg}-split$idx.apk"
                    val dest = File(dir, name)
                    f.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
                    if (copyToDownloads(dest, "XenoCloner/${app.label}")) ok++
                }
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("Backup হয়ে গেছে ✓")
                        .setMessage("${files.size}টা APK file Downloads/XenoCloner/${app.label} folder-এ রাখা হয়েছে।\n\nShare করে অন্য phone-এও পাঠাতে পারো।")
                        .setPositiveButton("Share করো") { _, _ ->
                            val base = File(dir, "${app.label.replace(Regex("[^A-Za-z0-9]"), "_")}-${app.version}.apk")
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "application/vnd.android.package-archive"
                                putExtra(Intent.EXTRA_STREAM, SimpleFileProvider.uriFor(base))
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(share, "APK share করো"))
                        }
                        .setNegativeButton("ঠিক আছে", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Backup হয়নি: ${e.message}") }
            }
        }
    }

    private fun makeShortcut(app: AppItem) {
        val launch = packageManager.getLaunchIntentForPackage(app.pkg)
        if (launch == null) { toast("এই app-এর shortcut হয় না"); return }
        val sm = getSystemService(ShortcutManager::class.java)
        if (sm == null || !sm.isRequestPinShortcutSupported) { toast("এই launcher-এ shortcut support নাই"); return }
        val drawable = packageManager.getApplicationIcon(app.info)
        val bitmap = if (drawable is BitmapDrawable) drawable.bitmap else {
            val b = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
            val c = Canvas(b); drawable.setBounds(0, 0, 192, 192); drawable.draw(c); b
        }
        val info = ShortcutInfo.Builder(this, "clone_${app.pkg}")
            .setShortLabel("${app.label} 2")
            .setLongLabel("${app.label} 2 (XENO Clone Shortcut)")
            .setIcon(Icon.createWithBitmap(bitmap))
            .setIntent(launch.apply { action = Intent.ACTION_VIEW })
            .build()
        sm.requestPinShortcut(info, null)
        toast("Shortcut home screen-এ যোগ করো। মনে রেখো: shortcut-এ একই account/data থাকবে — আলাদা account-এর জন্য Clone APK বা Dual App লাগবে।")
    }

    // ---------- split clone + installer ----------
    private fun buildCloneSplit(app: AppItem, newPkg: String) {
        val progressText = tv("শুরু হচ্ছে…", 15f, Color.WHITE)
        val bar = ProgressBar(this).apply { isIndeterminate = true }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(18), dp(22), dp(18))
            addView(tv("${app.label} Split Clone বানানো হচ্ছে", 17f, Color.WHITE, true))
            addView(bar); addView(progressText)
        }
        val dialog = AlertDialog.Builder(this).setView(box).setCancelable(false).create()
        dialog.show(); dialog.window?.setBackgroundDrawable(rounded(navy, 20, cyan))
        thread {
            try {
                // Root can read APK paths directly if normal paths fail
                var base = File(app.info.sourceDir)
                var splits = app.info.splitSourceDirs?.map { File(it) } ?: emptyList()
                if (rootMode && (!base.canRead() || splits.any { !it.canRead() })) {
                    val paths = RootManager.apkPaths(app.pkg)
                    if (paths.isNotEmpty()) {
                        val dir = File(getExternalFilesDir(null), "RootApks/${app.pkg}").apply { mkdirs() }
                        val copied = paths.mapIndexed { i, path ->
                            val dest = File(dir, "part$i.apk")
                            if (RootManager.copyApkViaRoot(path, dest)) dest else File(path)
                        }
                        base = copied.first(); splits = copied.drop(1)
                    }
                }
                val outDir = File(getExternalFilesDir(null), "Clones/${app.pkg}-split").apply { mkdirs() }
                val apks = CloneEngine.makeCloneApkSet(this, base, splits, app.pkg, newPkg, outDir) { msg ->
                    runOnUiThread { progressText.text = msg }
                }
                runOnUiThread {
                    dialog.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("Split Clone তৈরি ✓")
                        .setMessage("${app.label} 2 — ${apks.size}টা APK তৈরি।\n\nএখন install করবে?" +
                            if (rootMode) "\n(Root দিয়ে install হবে)" else "")
                        .setPositiveButton("Install করো") { _, _ -> installCloneSet(apks) }
                        .setNegativeButton("পরে", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    dialog.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("Split Clone হয়নি")
                        .setMessage("কারণ: ${e.message}\n\nSecure Folder / Work Profile দিয়ে চেষ্টা করো — ওখানে Muse-ও দ্বিতীয়বার চলে।")
                        .setPositiveButton("Crash Guide") { _, _ -> showCrashGuide(app) }
                        .setNegativeButton("ঠিক আছে", null)
                        .show()
                }
            }
        }
    }

    private fun installCloneSet(apks: List<File>) {
        if (rootMode) {
            toast("Root দিয়ে install হচ্ছে…")
            thread {
                val (ok, out) = RootManager.installApks(apks)
                runOnUiThread {
                    if (ok) toast("Clone install হয়ে গেছে ✓ Home screen-এ দেখো")
                    else AlertDialog.Builder(this).setTitle("Root install হয়নি")
                        .setMessage("$out\n\nসাধারণ install দিয়ে চেষ্টা করবো?")
                        .setPositiveButton("সাধারণ install") { _, _ -> installViaSession(apks) }
                        .setNegativeButton("বাতিল", null).show()
                }
            }
        } else installViaSession(apks)
    }

    private fun installViaSession(apks: List<File>) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            toast("আগে XENO App Cloner-কে install permission দাও")
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        try {
            val installer = packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                for ((i, apk) in apks.withIndex()) {
                    session.openWrite("clone$i.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                }
                val intent = Intent(this, CloneInstallReceiver::class.java)
                val pending = PendingIntent.getBroadcast(
                    this, sessionId, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
            }
            toast("Install শুরু হয়েছে…")
        } catch (e: Exception) {
            toast("Install শুরু হয়নি: ${e.message}")
        }
    }

    // ---------- crash guidance ----------
    private fun showCrashGuide(app: AppItem) {
        val msg = "Clone খুললেই বের করে দিলে / crash করলে:\n\n" +
            "1) Split Clone বানাও — এক-file merge clone-এ split resources (density/language/native lib) ভাঙতে পারে, Muse-এর মতো বড় app এতে crash করে। Split mode-এ সব ঠিক থাকে।\n\n" +
            "2) Clone-এর data clear করে আবার খোলো (Root Mode থাকলে এখান থেকেই করা যায়), সব permission Allow দাও।\n\n" +
            "3) তবু বের করে দিলে বুঝবে app signature check করছে (clone-এর sign আসল app-এর মতো না)। Muse / banking / Netflix জাতীয় app এটা করে — repackaging দিয়ে এটা ঠিক করা যায় না, login-ও আটকাতে পারে (Google/Firebase)।\n\n" +
            "✓ তখন সেরা উপায় — Samsung Secure Folder (তোমার A07-তে আছে):\n" +
            "Settings → Biometrics and security → Secure Folder → Add apps → ${app.label}\n" +
            "Secure Folder-এর ভিতরে দ্বিতীয় copy চলবে, আলাদা account login হবে, signature আসল থাকায় Muse-ও চলবে।\n\n" +
            "অথবা Work Profile / Dual Messenger (messaging app-এর জন্য)।"
        AlertDialog.Builder(this).setTitle("Clone crash হলে").setMessage(msg)
            .setPositiveButton("Secure Folder / Dual Guide") { _, _ -> showDualGuide() }
            .setNegativeButton("বন্ধ", null).show()
    }

    // ---------- root mode ----------
    private fun updateRootButton() {
        val info = RootManager.detect()
        rootBtn.text = if (rootMode) "Root Mode: ON (${info.manager}) — বন্ধ করতে tap করো"
                       else "Root Mode: OFF — চালু করতে tap করো (${info.manager})"
    }

    private fun toggleRootMode() {
        if (rootMode) {
            rootMode = false; updateRootButton(); toast("Root Mode বন্ধ"); return
        }
        val info = RootManager.detect()
        AlertDialog.Builder(this)
            .setTitle("Root Mode চালু করবে?")
            .setMessage("Root পাওয়া গেছে: ${info.manager}\n${info.detail}\n\n" +
                "Root দিয়ে যা হবে:\n" +
                "• Clone install (pm install-multiple, prompt ছাড়া)\n" +
                "• Split APK path পড়া / copy করা\n" +
                "• Clone data clear, permission grant, force stop\n\n" +
                "⚠ KernelSU temporary (jailbreak) root হলে phone restart করলেই root চলে যাবে, আবার root করতে হবে।\n" +
                "⚠ অন্য app-এর private/login data copy করা হবে না।\n\n" +
                "চালু করলে root permission-এর prompt আসবে — Allow দিও।")
            .setPositiveButton("চালু করো") { _, _ ->
                toast("Root permission চাওয়া হচ্ছে…")
                thread {
                    val (ok, out) = RootManager.checkRoot()
                    runOnUiThread {
                        if (ok) { rootMode = true; updateRootButton(); toast("Root Mode ON ✓ $out") }
                        else AlertDialog.Builder(this).setTitle("Root পাওয়া যায়নি")
                            .setMessage("Manager app-এ XENO App Cloner-কে Superuser Allow দাও, তারপর আবার চেষ্টা করো।\n\n$out")
                            .setPositiveButton("ঠিক আছে", null).show()
                    }
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun clonePkgOf(app: AppItem) = clonePackageName(app.pkg)

    private fun rootClearClone(app: AppItem) {
        val clonePkg = clonePkgOf(app)
        AlertDialog.Builder(this).setTitle("Clone data clear?")
            .setMessage("$clonePkg-এর সব data মুছে যাবে (login-সহ)। আসল app-এর কিছু হবে না।")
            .setPositiveButton("Clear করো") { _, _ ->
                thread {
                    val (ok, out) = RootManager.clearData(clonePkg)
                    runOnUiThread { toast(if (ok) "Clone data clear হয়ে গেছে ✓" else "হয়নি: $out (clone install আছে তো?)") }
                }
            }
            .setNegativeButton("বাতিল", null).show()
    }

    private fun rootGrantClone(app: AppItem) {
        val clonePkg = clonePkgOf(app)
        thread {
            val perms = try {
                packageManager.getPackageInfo(app.pkg, PackageManager.GET_PERMISSIONS)
                    .requestedPermissions?.toList() ?: emptyList()
            } catch (e: Exception) { emptyList() }
            val (ok, total) = RootManager.grantAllPermissions(clonePkg, perms)
            runOnUiThread { toast("Permission দেওয়া হয়েছে: $ok/$total") }
        }
    }

    private fun rootRestartClone(app: AppItem) {
        val clonePkg = clonePkgOf(app)
        thread {
            RootManager.forceStop(clonePkg)
            val (ok, out) = RootManager.launch(clonePkg)
            runOnUiThread { toast(if (ok) "Clone খোলা হচ্ছে…" else "খোলা যায়নি: $out") }
        }
    }

    // ---------- dual app / work profile ----------
    private fun showDualGuide() {
        val brand = Build.MANUFACTURER.lowercase()
        val (name, steps) = when {
            brand.contains("samsung") -> "Samsung Dual Messenger" to
                "Settings → Advanced features → Dual Messenger\n→ app বেছে ON করো\n→ home screen-এ দ্বিতীয় icon আসবে, আলাদা account login করো"
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> "Xiaomi Dual Apps" to
                "Settings → Apps → Dual apps\n→ app বেছে ON করো\n→ দ্বিতীয় icon-এ আলাদা account login করো"
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") -> "Clone Apps" to
                "Settings → Apps → Clone Apps / App Cloner\n→ app বেছে clone করো\n→ দ্বিতীয় icon-এ আলাদা account login করো"
            brand.contains("vivo") || brand.contains("iqoo") -> "vivo App Clone" to
                "Settings → Apps → App Clone\n→ app বেছে ON করো\n→ দ্বিতীয় icon-এ আলাদা account login করো"
            brand.contains("infinix") || brand.contains("tecno") || brand.contains("itel") -> "XClone / Dual App" to
                "Settings → Special features → XClone (বা Dual App)\n→ app বেছে clone করো\n→ দ্বিতীয় icon-এ আলাদা account login করো"
            else -> "Dual App" to
                "Settings-এ গিয়ে search করো: \"dual\", \"clone\" বা \"parallel\"\n→ তোমার phone-এর dual app feature থাকলে app বেছে ON করো"
        }
        val msg = "তোমার phone: ${Build.MANUFACTURER} ${Build.MODEL}\n\n$name:\n$steps\n\n" +
            "এটা phone-এর নিজের feature — সব app-এ কাজ করে, banking app-ও।\n\n" +
            "Dual feature না থাকলে Work Profile ব্যবহার করো: আলাদা profile-এ একই app আবার install করে দ্বিতীয় account চালানো যায়, data সম্পূর্ণ আলাদা থাকে।"
        AlertDialog.Builder(this)
            .setTitle("Dual App Guide")
            .setMessage(msg)
            .setPositiveButton("Settings খোলো") { _, _ -> openDualSettings() }
            .setNeutralButton("Work Profile") { _, _ -> openWorkProfile() }
            .setNegativeButton("বন্ধ", null)
            .show()
    }

    private fun openDualSettings() {
        val candidates = listOf(
            ComponentName("com.android.settings", "com.android.settings.Settings\$DualMessengerSettingsActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.xspace.ui.XSpaceSettingActivity"),
            ComponentName("com.coloros.dualapps", "com.coloros.dualapps.settings.DualAppsSettingsActivity"),
            ComponentName("com.transsion.XClone", "com.transsion.XClone.activity.MainActivity"),
            ComponentName("com.vivo.appclone", "com.vivo.appclone.ui.AppCloneActivity")
        )
        for (c in candidates) {
            try {
                startActivity(Intent().apply { component = c; addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                return
            } catch (e: Exception) { /* try next */ }
        }
        startActivity(Intent(Settings.ACTION_SETTINGS))
        toast("Settings-এ \"dual\" বা \"clone\" search করো")
    }

    private fun openWorkProfile() {
        val profiles = (getSystemService(Context.USER_SERVICE) as UserManager).userProfiles.size
        val msg = if (profiles > 1)
            "তোমার phone-এ ইতিমধ্যে ${profiles}টা profile আছে ✓\n\nWork profile-এর Play Store / app drawer থেকে একই app আবার install করলেই দ্বিতীয় copy চলবে, data আলাদা থাকবে।"
        else
            "Work Profile হলো phone-এর ভিতরে আলাদা একটা জায়গা। ওখানে একই app আবার install করে দ্বিতীয় account চালানো যায় — data সম্পূর্ণ আলাদা, সব app-এ কাজ করে।\n\nবানানোর উপায়:\nSettings → Accounts / Users → Work profile (বা \"Set up work profile\")\nকিছু phone-এ Google account দিয়ে setup করতে হয়।\n\nসতর্কতা: work profile মুছলে ওই profile-এর app data-ও মুছে যাবে।"
        AlertDialog.Builder(this)
            .setTitle("Work Profile")
            .setMessage(msg)
            .setPositiveButton("Settings খোলো") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_SYNC_SETTINGS)) }
                catch (e: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
            .setNegativeButton("বন্ধ", null)
            .show()
    }
}
