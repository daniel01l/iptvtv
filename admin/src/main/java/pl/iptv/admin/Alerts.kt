package pl.iptv.admin

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import pl.iptv.shared.ActivationFormat

/**
 * (2.5) Powiadomienia o aktywacji D-iptv Player – na telefonie i (przez mostek powiadomień Androida / Wear OS) na zegarku:
 *  - nowe urządzenie czeka na aktywację (kod, model, wersja) – z akcją „Aktywuj” bez otwierania aplikacji (także na zegarku);
 *  - ten sam kod z kilku instalacji w ciągu godziny (możliwa kopia urządzenia).
 * Sprawdzanie zgłoszeń w tle co [PERIOD_MIN] min (WorkManager, tylko z siecią) oraz od razu przy otwarciu aplikacji.
 * Każda instalacja powiadamia raz; stan „aktywne / zablokowane” z ostatniej pobranej listy ([Activations.decided]).
 */
object Alerts {
    const val CHANNEL = "activations"
    const val GROUP = "pl.iptv.admin.ACTIVATIONS"
    const val PERIOD_MIN = 15L
    const val ACTION_ACTIVATE = "pl.iptv.admin.ACTIVATE"
    const val EXTRA_CODE = "code"; const val EXTRA_FULL = "full"
    private const val WORK = "activation-alerts"
    private const val SUMMARY_ID = 1

    private lateinit var sp: SharedPreferences
    private fun prefs(c: Context): SharedPreferences {
        if (!::sp.isInitialized) sp = c.applicationContext.getSharedPreferences("alerts", Context.MODE_PRIVATE)
        return sp
    }

    fun enabled(c: Context) = prefs(c).getBoolean("on", true)
    fun setEnabled(c: Context, on: Boolean) { prefs(c).edit().putBoolean("on", on).apply(); if (on) schedule(c) else cancel(c) }

    fun ensureChannel(c: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Aktywacje D-iptv Player", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Nowe urządzenia czekające na aktywację i możliwe kopie urządzeń"
            enableVibration(true)
        })
    }

    /** Okresowe sprawdzanie w tle (WorkManager; w Robolectric pomijane). */
    fun schedule(c: Context) {
        if (Build.FINGERPRINT == "robolectric" || !enabled(c)) return
        runCatching {
            val req = androidx.work.PeriodicWorkRequestBuilder<AlertWorker>(PERIOD_MIN, java.util.concurrent.TimeUnit.MINUTES)
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build()
            androidx.work.WorkManager.getInstance(c).enqueueUniquePeriodicWork(WORK, androidx.work.ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
    private fun cancel(c: Context) { if (Build.FINGERPRINT != "robolectric") runCatching { androidx.work.WorkManager.getInstance(c).cancelUniqueWork(WORK) } }

    /** Instalacje już zgłoszone powiadomieniem (każda raz). */
    private fun notified(c: Context): MutableSet<String> = prefs(c).getStringSet("done", emptySet())!!.toMutableSet()
    private fun markNotified(c: Context, keys: Collection<String>) {
        val s = notified(c); s += keys
        prefs(c).edit().putStringSet("done", if (s.size > 400) s.toList().takeLast(300).toSet() else s).apply()
    }

    /** Co zgłosić z nowych zgłoszeń: (czeka na aktywację, możliwe kopie). Czyste – bez powiadamiania. */
    fun pick(added: List<Activations.Seen>, done: Set<String>, decided: (String, String) -> Boolean, dup: (String, String) -> Int):
        Pair<List<Activations.Seen>, List<Activations.Seen>> {
        val latest = added.groupBy { it.code to it.edition }.map { (_, v) -> v.maxBy { it.ts } }
        val waiting = latest.filter { !decided(it.code, it.edition) && key(it) !in done }
        val copies = latest.filter { decided(it.code, it.edition) && dup(it.code, it.edition) > 1 && dupKey(it) !in done }
        return waiting to copies
    }
    fun key(s: Activations.Seen) = "w|${s.code}|${s.edition}|${s.install}"
    fun dupKey(s: Activations.Seen) = "d|${s.code}|${s.edition}|${s.install}"

    /** Sprawdzenie zgłoszeń i powiadomienia; zwraca liczbę wysłanych powiadomień. Poza wątkiem głównym. */
    fun check(c: Context): Int {
        Admin.init(c); Activations.init(c)
        if (!enabled(c) || Activations.publicKey.isBlank()) return 0
        runCatching { Activations.pollCheckins() }.getOrElse { return 0 }
        val (waiting, copies) = pick(Activations.lastAdded, notified(c), Activations::decided) { code, ed -> Activations.duplicates(code, ed) }
        waiting.forEach { notifyWaiting(c, it) }
        copies.forEach { notifyCopy(c, it) }
        markNotified(c, waiting.map(::key) + copies.map(::dupKey))
        if (waiting.size + copies.size > 1) summary(c)
        return waiting.size + copies.size
    }

    fun idFor(code: String, edition: String) = (code + edition).hashCode() and 0x7FFFFFFF or 0x100

    private fun openIntent(c: Context): PendingIntent = PendingIntent.getActivity(c, 0,
        Intent(c, ActivationsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun edName(edition: String) = if (edition == "full") "pełna" else "test"

    fun notifyWaiting(c: Context, s: Activations.Seen) {
        ensureChannel(c)
        val full = s.edition == "full"
        val code = s.code
        val b = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_admin)
            .setContentTitle("Nowe urządzenie czeka na aktywację")
            .setContentText("$code • ${s.model.ifBlank { "urządzenie" }} • ${edName(s.edition)} ${s.version}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("Kod: $code\nUrządzenie: ${s.model.ifBlank { "?" }}\nWersja: D-iptv Player ${edName(s.edition)} ${s.version}"))
            .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openIntent(c)).setAutoCancel(true).setGroup(GROUP).setWhen(s.ts).setShowWhen(true)
        val wear = NotificationCompat.WearableExtender()
        if (Activations.hasKey && Activations.token.isNotBlank()) {
            val pi = PendingIntent.getBroadcast(c, idFor(s.code, s.edition), Intent(c, ActivateReceiver::class.java).setAction(ACTION_ACTIVATE)
                .putExtra(EXTRA_CODE, s.code).putExtra(EXTRA_FULL, full), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val act = NotificationCompat.Action.Builder(R.drawable.ic_admin, "Aktywuj (${edName(s.edition)})", pi).build()
            b.addAction(act); wear.addAction(act)
        }
        post(c, idFor(s.code, s.edition), b.extend(wear))
    }

    fun notifyCopy(c: Context, s: Activations.Seen) {
        ensureChannel(c)
        val code = s.code
        val b = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_admin)
            .setContentTitle("Możliwa kopia urządzenia")
            .setContentText("$code zgłosił się z kilku instalacji (${edName(s.edition)}) w ciągu godziny")
            .setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(openIntent(c)).setAutoCancel(true).setGroup(GROUP)
        post(c, idFor(s.code, "dup" + s.edition), b.extend(NotificationCompat.WearableExtender()))
    }

    private fun summary(c: Context) {
        val b = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_admin).setContentTitle("Aktywacje D-iptv Player")
            .setContentText("Nowe zgłoszenia urządzeń").setGroup(GROUP).setGroupSummary(true).setAutoCancel(true).setContentIntent(openIntent(c))
        post(c, SUMMARY_ID, b)
    }

    /** Wynik akcji „Aktywuj” w miejscu powiadomienia (telefon i zegarek). */
    fun notifyDone(c: Context, code: String, full: Boolean, error: String?) {
        ensureChannel(c)
        val b = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_admin)
            .setContentTitle(if (error == null) "Aktywowano ${code}" else "Nie aktywowano ${code}")
            .setContentText(error ?: "Wersja ${edName(if (full) "full" else "test")} – urządzenie odblokuje się w ciągu kilku sekund")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT).setContentIntent(openIntent(c)).setAutoCancel(true).setGroup(GROUP).setOnlyAlertOnce(true)
        post(c, idFor(code, if (full) "full" else "test"), b.extend(NotificationCompat.WearableExtender()))
    }

    private fun post(c: Context, id: Int, b: NotificationCompat.Builder) {
        runCatching { NotificationManagerCompat.from(c).notify(id, b.build()) }   // bez zgody na powiadomienia (Android 13+) – SecurityException
    }
}

/** (2.5) Sprawdzanie zgłoszeń w tle. */
class AlertWorker(c: Context, p: androidx.work.WorkerParameters) : androidx.work.CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { Alerts.check(applicationContext) }; Result.success()
    }
}

/** (2.5) „Aktywuj” z powiadomienia (telefon / zegarek): zapis podpisanej listy w repozytorium bez otwierania aplikacji. */
class ActivateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Alerts.ACTION_ACTIVATE) return
        val code = i.getStringExtra(Alerts.EXTRA_CODE) ?: return
        val full = i.getBooleanExtra(Alerts.EXTRA_FULL, true)
        val pending: PendingResult? = goAsync()
        Thread {
            try {
                Admin.init(c); Activations.init(c)
                val err = runCatching { Activations.setStatus(code, full, ActivationFormat.ACTIVE) }.exceptionOrNull()?.message
                Alerts.notifyDone(c, code, full, err)
            } finally { pending?.finish() }
        }.start()
    }
}
