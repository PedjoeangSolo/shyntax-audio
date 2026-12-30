package com.shyntax.audio

import android.app.Activity
import android.view.Choreographer
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.ObserverHandle
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.printToString
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Bukti untuk AppNotIdleException Tahap 6, bukan tebakan perbaikan kesepuluh.
 *
 * Run #237/#238 gagal 4 lalu 3 tes dengan "Compose did not get idle after
 * ~9.000.000 attempts in 60 SECONDS" tepat sesudah membuka Mesin Suara, dan
 * navigasi yang sama lulus-gagal bergantian. Exception-nya tidak menyebut
 * frame mana yang tertunda, jadi run berikutnya harus menjawab tiga
 * pertanyaan yang membedakan semua hipotesis yang tersisa:
 *
 * 1. State apa yang ditulis terus-menerus, dan stack siapa yang menulisnya?
 *    [Snapshot.registerGlobalWriteObserver] dipanggil di thread penulisnya,
 *    jadi stack-nya menunjuk penulis asli, bukan pengirim notifikasi.
 * 2. Apakah Recomposer benar-benar berputar (changeCount naik, invalidations
 *    tidak pernah kosong) atau diam dengan pekerjaan tertunda yang framenya
 *    tidak pernah dikirim Choreographer/Looper?
 * 3. Thread utama sedang apa selagi loop idling berputar? Stack-nya disampel
 *    beberapa kali di tengah kemacetan, bukan sesudahnya.
 *
 * Watchdog hanya membaca. Dia tidak memanggil isIdleNow, tidak men-drain
 * Looper, dan tidak menyentuh state Compose, supaya buktinya tidak mengubah
 * perilaku yang sedang diukur. Hasilnya disimpan di memori lalu dicetak dari
 * tearDown di thread tes, karena stdout thread watchdog belum tentu masuk ke
 * STANDARD_OUT tes yang sama di Gradle.
 */
object FrameDiagnostics {

    private class WriteRecord {
        val count = AtomicLong(0)
        @Volatile var lastStack: String = ""
        @Volatile var lastThread: String = ""
    }

    private val writes = ConcurrentHashMap<String, WriteRecord>()
    private val totalWrites = AtomicLong(0)
    private val dumps = StringBuilder()

    @Volatile private var handle: ObserverHandle? = null
    @Volatile private var watchdog: Thread? = null
    @Volatile private var running = false
    @Volatile private var label = ""
    @Volatile private var startedAtMs = 0L
    @Volatile private var testThread: Thread? = null
    @Volatile private var choreographer: Choreographer? = null
    @Volatile private var decorView: View? = null
    @Volatile private var dumpCount = 0

    /** Panggil sesudah aplikasi settled, sebelum navigasi yang dicurigai. */
    fun start(testLabel: String, activity: Activity) {
        stopQuietly()
        writes.clear()
        totalWrites.set(0)
        synchronized(dumps) { dumps.setLength(0) }
        dumpCount = 0
        label = testLabel
        startedAtMs = System.currentTimeMillis()
        testThread = Thread.currentThread()
        // Choreographer itu per-thread; yang relevan punya thread utama,
        // jadi ditangkap di sini, bukan di thread watchdog.
        choreographer = runCatching { Choreographer.getInstance() }.getOrNull()
        decorView = runCatching { activity.window?.decorView }.getOrNull()
        handle = Snapshot.registerGlobalWriteObserver { state ->
            val key = state.javaClass.name + "@" + System.identityHashCode(state).toString(16)
            val record = writes.getOrPut(key) { WriteRecord() }
            val n = record.count.incrementAndGet()
            totalWrites.incrementAndGet()
            // Sampel stack hanya di penulisan pertama dan tiap 500 sesudahnya:
            // kalau loop-nya memang jutaan penulisan, Throwable per penulisan
            // akan mengubah timing yang sedang diukur.
            if (n == 1L || n % 500L == 0L) {
                record.lastThread = Thread.currentThread().name
                record.lastStack = Throwable().stackTrace
                    .filterNot {
                        it.className.startsWith("androidx.compose.runtime.snapshots") ||
                            it.className.startsWith("com.shyntax.audio.FrameDiagnostics") ||
                            it.className == "androidx.compose.runtime.SnapshotMutableStateImpl" ||
                            it.className.startsWith("androidx.compose.runtime.SnapshotMutable")
                    }
                    .take(14)
                    .joinToString("\n        ") { "at $it" }
            }
        }
        running = true
        watchdog = Thread({
            // Tes normal selesai jauh sebelum dump pertama. Yang macet 60
            // detik kebagian tiga dump, jadi delta antar-dump kelihatan.
            for (delayMs in longArrayOf(15_000L, 15_000L, 20_000L)) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!running) return@Thread
                dumpCount++
                val text = runCatching { buildDump() }
                    .getOrElse { "FRAME-DIAG dump gagal: $it" }
                synchronized(dumps) { dumps.append(text).append('\n') }
                println(text)
                System.out.flush()
            }
        }, "frame-diagnostics-watchdog").apply { isDaemon = true; start() }
    }

    /** Cetak semua bukti dari thread tes, lalu lepas observer-nya. */
    fun stopAndReport() {
        val wasRunning = running
        stopQuietly()
        if (!wasRunning) return
        val collected = synchronized(dumps) { dumps.toString() }
        if (collected.isNotEmpty()) {
            println("FRAME-DIAG[$label] watchdog menangkap $dumpCount dump selagi tes berjalan:")
            println(collected)
        }
        // Ringkasan selalu dicetak, juga saat tesnya lulus: tanpa pembanding
        // dari run yang sehat, angka run yang macet tidak punya garis dasar.
        println(
            "FRAME-DIAG[$label] ringkasan akhir: ${totalWrites.get()} penulisan state global, " +
                "${writes.size} state berbeda, ${System.currentTimeMillis() - startedAtMs} ms sejak navigasi dimulai"
        )
        println(topWrites(limit = 12, withStacks = collected.isNotEmpty()))
        System.out.flush()
    }

    private fun stopQuietly() {
        running = false
        watchdog?.interrupt()
        watchdog = null
        runCatching { handle?.dispose() }
        handle = null
    }

    private fun buildDump(): String {
        val out = StringBuilder()
        out.appendLine(
            "FRAME-DIAG[$label] dump #$dumpCount pada " +
                "${System.currentTimeMillis() - startedAtMs} ms, ${totalWrites.get()} penulisan state"
        )

        out.appendLine("-- Recomposer yang berjalan --")
        val recomposers: Collection<Any> =
            runCatching { Recomposer.runningRecomposers.value }.getOrElse {
                out.appendLine("  runningRecomposers tidak terbaca: $it"); emptyList()
            }
        if (recomposers.isEmpty()) out.appendLine("  (tidak ada)")
        recomposers.forEach { info ->
            out.appendLine(
                "  ${info.javaClass.name}@${System.identityHashCode(info).toString(16)}" +
                    " state=${readProperty(info, "getState")?.let { readProperty(it, "getValue") }}" +
                    " hasPendingWork=${readProperty(info, "getHasPendingWork")}" +
                    " changeCount=${readProperty(info, "getChangeCount")}"
            )
            // Field internalnya yang menentukan: invalidations yang tidak
            // pernah kosong berarti loop rekomposisi sungguhan, sedangkan
            // frameClock yang menunggu dengan invalidations kosong berarti
            // frame-nya yang tidak pernah sampai.
            out.append(dumpFields(info, indent = "    "))
        }

        out.appendLine("-- Penulisan state terbanyak --")
        out.appendLine(topWrites(limit = 15, withStacks = true))

        out.appendLine("-- Antrean Choreographer thread utama --")
        out.appendLine(dumpChoreographer())
        out.appendLine("-- Pesan Looper utama yang tertunda --")
        out.appendLine(dumpLooperQueue())
        out.appendLine("-- AndroidComposeView --")
        out.appendLine(dumpComposeViews())
        out.appendLine("-- IdlingResource terdaftar (nama saja, isIdleNow sengaja tidak dipanggil) --")
        out.appendLine(dumpIdlingResources())

        // Sampel stack thread utama beberapa kali: satu sampel bisa kebetulan
        // jatuh di mana saja, lima sampel menunjuk loop-nya.
        out.appendLine("-- Stack thread tes/utama, 5 sampel --")
        repeat(5) { i ->
            val thread = testThread
            out.appendLine("  sampel ${i + 1} thread=${thread?.name} state=${thread?.state}")
            thread?.stackTrace?.take(25)?.forEach { out.appendLine("    at $it") }
            Thread.sleep(150)
        }
        out.appendLine("-- Thread lain yang RUNNABLE --")
        Thread.getAllStackTraces()
            .filter { (t, _) -> t.state == Thread.State.RUNNABLE && t != testThread && t != Thread.currentThread() }
            .forEach { (t, stack) ->
                out.appendLine("  ${t.name}")
                stack.take(10).forEach { out.appendLine("    at $it") }
            }
        return out.toString()
    }

    private fun topWrites(limit: Int, withStacks: Boolean): String {
        if (writes.isEmpty()) return "  (tidak ada penulisan state global sama sekali)"
        return writes.entries
            .sortedByDescending { it.value.count.get() }
            .take(limit)
            .joinToString("\n") { (key, record) ->
                val head = "  ${record.count.get()}x $key thread=${record.lastThread}"
                if (withStacks && record.lastStack.isNotEmpty()) {
                    head + "\n        " + record.lastStack
                } else head
            }
    }

    private fun dumpChoreographer(): String {
        val c = choreographer ?: return "  (Choreographer tidak tertangkap)"
        return runCatching {
            val out = StringBuilder()
            out.appendLine(
                "  mFrameScheduled=${field(c, "mFrameScheduled")}" +
                    " mLastFrameTimeNanos=${field(c, "mLastFrameTimeNanos")}" +
                    " mFrameIntervalNanos=${field(c, "mFrameIntervalNanos")}"
            )
            val queues = field(c, "mCallbackQueues") as? Array<*>
                ?: return@runCatching out.appendLine("  mCallbackQueues tidak terbaca").toString()
            queues.forEachIndexed { index, queue ->
                if (queue == null) return@forEachIndexed
                var record = field(queue, "mHead")
                var n = 0
                val lines = mutableListOf<String>()
                while (record != null && n < 20) {
                    val action = field(record, "action")
                    lines += "    dueTime=${field(record, "dueTime")}" +
                        " action=${action?.javaClass?.name}@${action?.let { System.identityHashCode(it).toString(16) }}" +
                        " token=${field(record, "token")}"
                    record = field(record, "next")
                    n++
                }
                out.appendLine("  antrean $index: $n callback")
                lines.forEach { out.appendLine(it) }
            }
            out.toString().trimEnd()
        }.getOrElse { "  Choreographer gagal dibaca: $it" }
    }

    private fun dumpLooperQueue(): String = runCatching {
        val looper = Looper.getMainLooper() ?: return@runCatching "  (tidak ada Looper utama)"
        val queue = field(looper, "mQueue") ?: return@runCatching "  mQueue tidak terbaca"
        var message = field(queue, "mMessages")
        val lines = mutableListOf<String>()
        var n = 0
        while (message != null && n < 30) {
            lines += "  when=${field(message, "when")} what=${field(message, "what")}" +
                " target=${field(message, "target")?.javaClass?.name}" +
                " callback=${field(message, "callback")?.javaClass?.name}"
            message = field(message, "next")
            n++
        }
        if (lines.isEmpty()) "  (antrean kosong)" else lines.joinToString("\n")
    }.getOrElse { "  Looper gagal dibaca: $it" }

    private fun dumpComposeViews(): String = runCatching {
        val root = decorView ?: return@runCatching "  (decor view tidak tertangkap)"
        val found = mutableListOf<View>()
        fun walk(view: View) {
            if (view.javaClass.name.contains("AndroidComposeView")) found += view
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
        if (found.isEmpty()) return@runCatching "  (tidak ketemu di decor view)"
        found.joinToString("\n") { view ->
            "  ${view.javaClass.name} attached=${view.isAttachedToWindow} " +
                "layoutRequested=${view.isLayoutRequested} dirty=${view.isDirty}\n" +
                dumpFields(view, indent = "    ") {
                    val n = it.lowercase()
                    "pending" in n || "dirty" in n || "measure" in n || "layout" in n ||
                        "draw" in n || "invalid" in n || "frame" in n || "recomposer" in n
                }.trimEnd()
        }
    }.getOrElse { "  AndroidComposeView gagal dibaca: $it" }

    private fun dumpIdlingResources(): String = runCatching {
        val registryClass = Class.forName("androidx.test.espresso.IdlingRegistry")
        val registry = registryClass.getMethod("getInstance").invoke(null)
        val resources = runCatching {
            registryClass.getMethod("getResources").invoke(registry) as? Collection<*>
        }.getOrNull() ?: return@runCatching "  getResources() tidak ada di versi ini"
        if (resources.isEmpty()) "  (tidak ada)"
        else resources.joinToString("\n") { r ->
            "  ${r?.javaClass?.name} name=${r?.let { readProperty(it, "getName") }}"
        }
    }.getOrElse { "  IdlingRegistry tidak terbaca: $it" }

    private fun dumpFields(
        obj: Any,
        indent: String,
        keep: (String) -> Boolean = { true }
    ): String {
        val out = StringBuilder()
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            cls.declaredFields
                .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && keep(it.name) }
                .forEach { f ->
                    val value = runCatching { f.isAccessible = true; f.get(obj) }
                        .getOrElse { "<tidak terbaca: ${it.javaClass.simpleName}>" }
                    out.appendLine("$indent${f.name} = ${describe(value)}")
                }
            cls = cls.superclass
        }
        return out.toString()
    }

    private fun describe(value: Any?): String = when (value) {
        null -> "null"
        is Collection<*> ->
            "${value.javaClass.simpleName}(size=${value.size}) " +
                value.take(6).joinToString(", ", "[", "]") { describe(it) }
        is Map<*, *> -> "${value.javaClass.simpleName}(size=${value.size}) keys=" +
            value.keys.take(6).joinToString(", ", "[", "]") { describe(it) }
        is Array<*> -> "Array(size=${value.size})"
        is Number, is Boolean, is CharSequence, is Enum<*> -> value.toString().take(200)
        else -> "${value.javaClass.name}@${System.identityHashCode(value).toString(16)} " +
            runCatching { value.toString() }.getOrDefault("").replace('\n', ' ').take(220)
    }

    private fun field(obj: Any, name: String): Any? {
        var cls: Class<*>? = obj.javaClass
        while (cls != null) {
            runCatching {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            }
            cls = cls.superclass
        }
        return null
    }

    private fun readProperty(obj: Any, getter: String): Any? =
        runCatching { obj.javaClass.getMethod(getter).invoke(obj) }
            .getOrElse { "<$getter tidak ada>" }
}

/**
 * Gambar frame yang tertunda, karena Choreographer Robolectric kadang tidak
 * pernah menjadwalkannya.
 *
 * Buktinya dari run #240, bukan tebakan. Dua tes yang macet 60 detik hanya
 * menulis 12 dan 13 state global sepanjang tesnya, jadi tidak ada loop
 * rekomposisi, animasi tak berujung, atau polling yang meminta frame.
 * Komposisi dan layout-nya sudah selesai (`layoutRequested=false`), tapi
 * `AndroidComposeView` masih `dirty=true` dengan 100 dan 105 `dirtyLayers`,
 * sementara kelima antrean Choreographer kosong dan `mFrameScheduled=false`
 * di ketiga dump. Thread utama berputar di
 * `ComposeIdlingResource.isIdleNow -> advanceTimeByFrame`: jam tes bisa
 * memajukan rekomposisi, tapi draw di Android digerakkan Choreographer, dan
 * frame yang tidak pernah dijadwalkan tidak akan pernah digambar. Itulah
 * kenapa navigasi yang sama lulus-gagal bergantian — tergantung apakah
 * traversal-nya sempat terdaftar sebelum Looper dikuras.
 *
 * Perbaikannya melakukan draw itu sendiri, persis seperti tangkapan
 * screenshot yang sudah terbukti, lalu mengulang selama masih ada layer
 * kotor. Tidak ada asersi, tes, atau timeout yang diubah; layarnya tetap
 * harus benar-benar terkomposisi, ter-layout, dan tergambar.
 */
object PendingFrame {

    /**
     * waitUntil pengganti saat jam tes dijeda: majukan frame + kuras looper
     * tiap putaran supaya restore async (IO) benar-benar terkomposisi, tanpa
     * sinkronisasi idle Espresso yang berputar 60 detik (run 52020562857)
     * dan tanpa jam beku yang membuat kondisi tak pernah terpenuhi
     * (run 52022834956). Timeout sama 10 detik, asersi tidak diubah.
     */
    fun await(
        rule: ComposeTestRule,
        activity: Activity,
        timeoutMillis: Long = 10_000,
        condition: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        var lastError: Throwable? = null
        while (true) {
            stepAndDraw(rule, activity)
            val result = runCatching { condition() }
            if (result.getOrDefault(false)) return
            lastError = result.exceptionOrNull()
            check(System.currentTimeMillis() < deadline) {
                val tree = runCatching {
                    rule.onRoot().printToString().take(1500)
                }.getOrElse { "unreadable: $it" }
                "Condition still not satisfied after $timeoutMillis ms" +
                    (lastError?.let { " (lastError=$it)" } ?: "") +
                    "\n$tree"
            }
            Thread.sleep(50)
        }
    }

    fun settle(rule: ComposeTestRule, activity: Activity) {
        repeat(10) { step ->
            stepAndDraw(rule, activity)
            // Always run at least 4 frames so popup/sheet attachment and
            // zero-duration scroll/transition animations complete before any
            // subsequent fetchSemanticsNode calls waitForIdle on a paused clock.
            if (step >= 3 && dirtyLayerCount(activity) == 0) return
        }
    }

    fun scrollTo(
        rule: ComposeTestRule,
        activity: Activity,
        node: SemanticsNodeInteraction
    ): SemanticsNodeInteraction {
        // Settle pending frames while paused, then let performScrollTo's
        // BringIntoView coroutine advance the Compose clock so its internal
        // waitForIdle cannot spin to OOM (runs 52024007122, 52030392604).
        settle(rule, activity)
        val previous = rule.mainClock.autoAdvance
        rule.mainClock.autoAdvance = true
        try {
            node.performScrollTo()
        } finally {
            rule.mainClock.autoAdvance = previous
        }
        settle(rule, activity)
        return node
    }

    private fun stepAndDraw(rule: ComposeTestRule, activity: Activity) {
        // Drain completed IO->Main continuations first, flush global snapshot
        // writes into Recomposer invalidations, advance one Compose frame, then
        // drain newly posted popup/layout work and draw all windows.
        runCatching { org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle() }
        runCatching { Snapshot.sendApplyNotifications() }
        runCatching { rule.mainClock.advanceTimeByFrame() }
        runCatching { org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle() }
        drawAllWindows(activity)
    }

    private fun windowRoots(activity: Activity): List<View> {
        val views = runCatching {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val instance = wmgClass.getMethod("getInstance").invoke(null)
            val viewsField = wmgClass.getDeclaredField("mViews").apply { isAccessible = true }
            (viewsField.get(instance) as? List<*>)?.filterIsInstance<View>().orEmpty()
        }.getOrDefault(emptyList())
        val decor = activity.window?.decorView
        return when {
            views.isNotEmpty() -> views
            decor != null -> listOf(decor)
            else -> emptyList()
        }
    }

    private fun drawAllWindows(activity: Activity) {
        windowRoots(activity).forEach { root ->
            // Robolectric vector draw-cache can NPE on Bitmap.createBitmap
            // inside view.draw (run 52020562857); a failed draw must not
            // fail the test, the semantics assertions still decide.
            runCatching {
                if (root.width <= 0 || root.height <= 0) return@runCatching
                val bitmap = android.graphics.Bitmap.createBitmap(
                    root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888
                )
                try {
                    root.draw(android.graphics.Canvas(bitmap))
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    private fun dirtyLayerCount(activity: Activity): Int {
        var total = 0
        fun walk(view: View) {
            if (view.javaClass.name.contains("AndroidComposeView")) {
                runCatching {
                    val f = view.javaClass.getDeclaredField("dirtyLayers")
                    f.isAccessible = true
                    total += (f.get(view) as? Collection<*>)?.size ?: 0
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        windowRoots(activity).forEach { walk(it) }
        return total
    }
}
