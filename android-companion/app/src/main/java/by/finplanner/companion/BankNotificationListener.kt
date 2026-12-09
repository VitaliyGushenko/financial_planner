package by.finplanner.companion

import android.app.Notification
import android.content.ComponentName
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Слушает уведомления выбранных банков, разбирает текст и пишет операцию в Firestore.
 * Работает без Google Play Services: только HTTPS и REST.
 *
 * Умеет и ручное считывание: пока уведомление висит в шторке, его можно забрать
 * по кнопке в приложении, даже если в этот момент служба была отключена.
 */
class BankNotificationListener : NotificationListenerService() {

    /** Итог обработки одного уведомления — общий для авто- и ручного считывания. */
    data class Outcome(val kind: Kind, val title: String, val text: String) {
        enum class Kind { SAVED, DUPLICATE, SKIPPED, FAILED, IGNORED }
    }

    companion object {
        @Volatile
        private var connected: BankNotificationListener? = null

        /** Живой экземпляр службы нужен, чтобы прочитать активные уведомления из шторки. */
        fun instance(): BankNotificationListener? = connected
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = this
        val prefs = Prefs(applicationContext)
        prefs.listenerConnectedAt = System.currentTimeMillis()
        prefs.log("Служба уведомлений подключена")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (connected === this) {
            connected = null
        }
        val prefs = Prefs(applicationContext)
        prefs.listenerConnectedAt = 0L
        prefs.log("Служба уведомлений отключена — перезапускаю")
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(this, BankNotificationListener::class.java)
                )
            } catch (error: Exception) {
                prefs.log("Не удалось перезапустить службу: ${error.message}")
            }
        }, 1500)
    }

    override fun onDestroy() {
        if (connected === this) {
            connected = null
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) {
            return
        }
        Thread {
            try {
                val outcome = process(sbn, manual = false) ?: return@Thread
                notifyOutcome(outcome)
            } catch (error: Exception) {
                Prefs(applicationContext).log("Ошибка обработки: ${error.message}")
                OperationNotifier.post(
                    applicationContext,
                    false,
                    "Ошибка обработки уведомления",
                    error.message?.take(160) ?: "Неизвестная ошибка",
                )
            }
        }.start()
    }

    /**
     * Обрабатывает одно уведомление. null — уведомление не наше или пустое.
     * manual = true — ручное считывание из шторки: отметку «последний пуш» не трогаем.
     */
    fun process(sbn: StatusBarNotification, manual: Boolean): Outcome? {
        val prefs = Prefs(applicationContext)
        val pkg = sbn.packageName ?: return null
        if (sbn.isOngoing || !prefs.selectedPackages.contains(pkg)) {
            return null
        }
        val full = notificationText(sbn)
        if (full.isBlank()) {
            return null
        }
        if (!manual) {
            // Отметка «пуш дошёл» нужна для диагностики: видно, работает ли служба вообще.
            prefs.lastPushAt = System.currentTimeMillis()
            prefs.lastPushPackage = pkg
        }
        return handle(prefs, pkg, full, sbn.postTime)
    }

    private fun notificationText(sbn: StatusBarNotification): String {
        val extras = sbn.notification?.extras ?: return ""
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString(" ").orEmpty()
        val body = listOf(big, text, lines).maxByOrNull { it.length }.orEmpty()
        return listOf(title, body).filter { it.isNotBlank() }.joinToString(" ").trim()
    }

    private fun notifyOutcome(outcome: Outcome) {
        when (outcome.kind) {
            Outcome.Kind.SAVED -> OperationNotifier.post(
                applicationContext, true, outcome.title, outcome.text
            )
            Outcome.Kind.DUPLICATE, Outcome.Kind.SKIPPED -> OperationNotifier.post(
                applicationContext, null, outcome.title, outcome.text
            )
            Outcome.Kind.FAILED -> OperationNotifier.post(
                applicationContext, false, outcome.title, outcome.text
            )
            Outcome.Kind.IGNORED -> Unit
        }
    }

    private fun handle(prefs: Prefs, pkg: String, full: String, postedAt: Long): Outcome {
        val uid = prefs.uid
        if (uid.isNullOrBlank() || prefs.refreshToken.isNullOrBlank()) {
            prefs.log("Пропуск: не выполнен вход")
            return Outcome(
                Outcome.Kind.FAILED,
                "Операция не записана",
                "Нет входа в приложение — откройте его и войдите в аккаунт.",
            )
        }
        val auth = AuthApi(prefs)
        val token = auth.token()
        if (token.isNullOrBlank()) {
            prefs.log("Пропуск: токен не получен, войдите заново")
            return Outcome(
                Outcome.Kind.FAILED,
                "Операция не записана",
                "Сессия истекла — откройте приложение и войдите заново.",
            )
        }
        val api = FirestoreApi(auth)

        val parsed = BankParser.parse(full)
        if (parsed == null) {
            if (!BankParser.looksLikeBank(full)) {
                return Outcome(Outcome.Kind.IGNORED, "", "")
            }
            api.addInbox(uid, pkg, full, "unparsed")
            prefs.log("Не распознано — во входящие")
            return Outcome(
                Outcome.Kind.FAILED,
                "Не удалось разобрать уведомление",
                "Отправлено во «Входящие банка»: ${full.take(120)}",
            )
        }

        val sign = if (parsed.kind == "income") "+" else "−"
        val amountLabel = "$sign${money(parsed.amount)} BYN"
        val merchant = parsed.merchant?.takeIf { it.isNotBlank() }
        val details = listOfNotNull(
            merchant,
            parsed.cardMask?.let { "карта *$it" },
        ).joinToString(" · ")
        val summary = details.ifBlank { "Банковская операция" }

        val accounts = api.accounts(uid, token)
        val defaultId = api.defaultAccountId(uid, token)
        val defaultAccount = accounts.firstOrNull { it.id == defaultId }
        val byMask = accounts.firstOrNull { it.cardMask != null && it.cardMask == parsed.cardMask }

        // Рабочая карта известна, а уведомление пришло по другой карте — такие пуши не нужны.
        val workingMask = defaultAccount?.cardMask
        if (
            byMask == null &&
            !workingMask.isNullOrBlank() &&
            parsed.cardMask != null &&
            parsed.cardMask != workingMask
        ) {
            prefs.log("Пропуск: карта *${parsed.cardMask} — рабочая *$workingMask")
            return Outcome(
                Outcome.Kind.SKIPPED,
                "Операция пропущена: $amountLabel",
                "$summary — карта *${parsed.cardMask} не рабочая (рабочая *$workingMask)",
            )
        }

        val account = byMask
            ?: defaultAccount
            ?: accounts.singleOrNull { it.type == "card" }
        if (account == null) {
            api.addInbox(uid, pkg, full, "no-account")
            prefs.log("Нет счёта: маска *${parsed.cardMask ?: "?"} не найдена, основной счёт не выбран")
            return Outcome(
                Outcome.Kind.FAILED,
                "Операция не записана: $amountLabel",
                "$summary — карта не привязана к счёту. Выберите счёт в настройках веб-приложения.",
            )
        }

        val rules = api.rules(uid, token)
        val rule = RulePicker.pick(rules, full, parsed.kind)

        val dateKey = parsed.dateKey
            ?: SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(postedAt))
        val timeIso = parsed.timeIso ?: isoUtc(postedAt)

        // Ключ по содержимому операции: повторная доставка того же пуша даст тот же id,
        // и Firestore ответит «уже существует» вместо второй операции.
        val docId = if (parsed.balance != null || parsed.timeIso != null) {
            sha1(
                listOf(
                    pkg,
                    parsed.kind,
                    money(parsed.amount),
                    parsed.cardMask ?: "-",
                    parsed.balance?.let { money(it) } ?: "-",
                    parsed.timeIso ?: "-",
                    parsed.merchant ?: "-",
                ).joinToString("|")
            )
        } else {
            sha1("$pkg|$postedAt|$full")
        }
        val delta = if (parsed.kind == "income") parsed.amount else -parsed.amount

        val tx = FirestoreApi.NewTransaction(
            kind = parsed.kind,
            amount = parsed.amount,
            accountId = account.id,
            categoryId = rule?.categoryId,
            subcategoryId = rule?.subcategoryId,
            dateKey = dateKey,
            timeIso = timeIso,
            merchant = parsed.merchant,
            cardMask = parsed.cardMask,
            rawText = full,
            balanceDelta = delta,
        )

        val result = api.createTransaction(uid, docId, tx, accountExists = true)
        val duplicate = result.code == 409 ||
            (result.code == 400 && (result.body.contains("ALREADY_EXISTS") || result.body.contains("FAILED_PRECONDITION")))
        return when {
            result.code in 200..299 -> {
                val category = rule?.categoryId ?: "без категории"
                prefs.log("Добавлено: $sign${money(parsed.amount)} · ${merchant ?: "банк"} · $category")
                val text = listOfNotNull(
                    merchant ?: "Банковская операция",
                    parsed.cardMask?.let { "карта *$it" },
                    if (rule == null) "без категории" else null,
                ).joinToString(" · ")
                Outcome(Outcome.Kind.SAVED, "Записано: $amountLabel", text)
            }
            duplicate -> {
                prefs.log("Дубль пропущен")
                Outcome(
                    Outcome.Kind.DUPLICATE,
                    "Операция уже была: $amountLabel",
                    "$summary — повтор не записан",
                )
            }
            else -> {
                val reason = "HTTP ${result.code} ${result.body.replace("\n", " ").take(140)}"
                prefs.log("Ошибка записи: $reason")
                api.addInbox(uid, pkg, full, "error")
                Outcome(
                    Outcome.Kind.FAILED,
                    "Не удалось записать: $amountLabel",
                    "$summary — $reason",
                )
            }
        }
    }

    private fun money(value: Double): String = String.format(Locale.US, "%.2f", value)

    private fun isoUtc(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))

    private fun sha1(value: String): String =
        MessageDigest.getInstance("SHA-1")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
