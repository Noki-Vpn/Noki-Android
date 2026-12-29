package com.noki.vpn

import com.noki.vpn.data.BackendException
import com.noki.vpn.data.BackendPayment
import com.noki.vpn.data.BackendPaymentConfig
import com.noki.vpn.data.BackendPromo
import com.noki.vpn.ui.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException
import java.net.URI

data class PaymentCheckoutState(
    val config: BackendPaymentConfig? = null,
    val methodCode: String? = null,
    val isLoading: Boolean = false,
    val isSubmitting: Boolean = false,
    val isChecking: Boolean = false,
    val payment: BackendPayment? = null,
    val launchUrl: String? = null,
    val error: String? = null,
    val result: PaymentCheckoutResult? = null,
    val history: List<BackendPayment> = emptyList(),
    val historyLoading: Boolean = false,
    val historyError: String? = null,
    val promo: BackendPromo? = null,
    val promoPlanCode: String? = null,
    val promoBusy: Boolean = false,
    val promoError: String? = null,
    val promoMessage: String? = null,
)

enum class PaymentCheckoutResult {
    SUCCESS,
    FAILURE,
}

internal fun isSafePaymentUrl(value: String): Boolean = runCatching {
    val uri = URI(value)
    uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
        (uri.port == -1 || uri.port == 443)
}.getOrDefault(false)

/** Owns the native checkout lifecycle. Paid status is accepted only from the account API. */
internal class PaymentCheckoutWorkflow(
    private val scope: CoroutineScope,
    private val currentState: () -> AppUiState,
    private val publishState: (AppUiState) -> Unit,
    private val currentAuthAttempt: () -> AuthSessionAttempt?,
    private val isCurrent: (AuthSessionAttempt) -> Boolean,
    private val loadConfig: suspend () -> BackendPaymentConfig,
    private val create: suspend (AuthSessionAttempt, String, Int?, String?) -> BackendPayment,
    private val loadPayments: suspend (AuthSessionAttempt) -> List<BackendPayment>,
    private val restorePaymentId: () -> String?,
    private val savePaymentId: (String?) -> Unit,
    private val onPaid: () -> Unit,
    private val applyPromo: suspend (AuthSessionAttempt, String, String?, Boolean) -> BackendPromo,
    private val pollDelayMillis: Long = 3_000,
) {
    private var generation = 0L
    private var configJob: Job? = null
    private var submitJob: Job? = null
    private var statusJob: Job? = null
    private var historyJob: Job? = null
    private var promoJob: Job? = null
    private var promoRevision = 0L
    private var statusRevision = 0L
    private val state get() = currentState().paymentCheckout

    private fun update(value: PaymentCheckoutState) {
        publishState(currentState().copy(paymentCheckout = value))
    }

    fun clearPromo() {
        promoRevision++
        promoJob?.cancel()
        promoJob = null
        update(state.copy(promo = null, promoPlanCode = null, promoBusy = false, promoError = null, promoMessage = null))
    }

    fun submitPromo(code: String, planCode: String?) {
        if (promoJob != null || submitJob != null || code.isBlank() || currentState().currentDeviceAccessRole.equals("invited", true)) return
        val attempt = currentAuthAttempt() ?: return
        val owner = generation
        val revision = ++promoRevision
        update(state.copy(promoBusy = true, promo = null, promoError = null, promoMessage = null, promoPlanCode = planCode))
        promoJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                var result = applyPromo(attempt, code.trim(), planCode, planCode == null)
                if (owner != generation || revision != promoRevision || !isCurrent(attempt)) return@launch
                if (planCode != null && result.kind == "days") result = applyPromo(attempt, code.trim(), null, true)
                if (owner != generation || revision != promoRevision || !isCurrent(attempt)) return@launch
                val message = if (result.kind == "days") tr(currentState().personalizationSettings.language, "Добавлено дней: ${result.value}", "Days added: ${result.value}")
                    else tr(currentState().personalizationSettings.language, "Скидка по промокоду ${result.value}%", "Promo discount ${result.value}%")
                update(state.copy(promoBusy = false, promo = result, promoMessage = message))
                if (result.kind == "days") onPaid()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (owner == generation && revision == promoRevision && isCurrent(attempt)) update(state.copy(promoBusy = false, promoError = readable(error)))
            } finally { if (owner == generation && revision == promoRevision) promoJob = null }
        }.also { it.start() }
    }

    fun loadHistory() {
        if (historyJob != null || currentState().currentDeviceAccessRole.equals("invited", true)) return
        val attempt = currentAuthAttempt() ?: return
        val owner = generation
        update(state.copy(historyLoading = true, historyError = null))
        historyJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val rows = loadPayments(attempt)
                if (owner == generation && isCurrent(attempt)) update(state.copy(history = rows, historyLoading = false))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (owner == generation && isCurrent(attempt)) update(state.copy(historyLoading = false, historyError = readable(error)))
            } finally {
                if (owner == generation) historyJob = null
            }
        }.also { it.start() }
    }

    fun prepare() {
        if (configJob != null) return
        val attempt = currentAuthAttempt() ?: return
        val owner = generation
        update(state.copy(isLoading = true, error = null))
        configJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val config = loadConfig()
                if (owner != generation || !isCurrent(attempt)) return@launch
                val selected = state.methodCode?.takeIf { code -> config.methods.any { it.code == code && it.enabled } }
                    ?: config.methods.firstOrNull { it.enabled }?.code
                update(state.copy(config = config, methodCode = selected, isLoading = false))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (owner == generation && isCurrent(attempt)) update(state.copy(isLoading = false, error = readable(error)))
            } finally {
                if (owner == generation) configJob = null
            }
        }.also { it.start() }
    }

    fun selectMethod(code: String) {
        if (submitJob != null || state.config?.methods?.none { it.code == code && it.enabled } != false) return
        update(state.copy(methodCode = code, error = null))
    }

    fun submit(planCode: String) {
        if (submitJob != null || state.promoBusy || currentState().currentDeviceAccessRole.equals("invited", true)) return
        val config = state.config ?: return
        val method = config.methods.firstOrNull { it.code == state.methodCode && it.enabled } ?: return
        if (!config.configured || !config.checkoutEnabled) return
        if (currentState().plans.none { it.code == planCode && it.monthlyPriceRub > 0 }) return
        val attempt = currentAuthAttempt() ?: return
        val owner = generation
        stopChecking()
        val promoCode = state.promo?.takeIf { it.kind == "discount" && state.promoPlanCode == planCode }?.code
        update(state.copy(isSubmitting = true, error = null, launchUrl = null, result = null))
        submitJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val payment = create(attempt, planCode, method.id, promoCode)
                if (owner != generation || !isCurrent(attempt)) return@launch
                require(payment.planCode == planCode && payment.publicId.isNotBlank()) { "invalid_payment_response" }
                savePaymentId(payment.publicId)
                when (payment.status.lowercase()) {
                    "paid" -> {
                        update(state.copy(
                            payment = payment,
                            isSubmitting = false,
                            result = PaymentCheckoutResult.SUCCESS,
                        ))
                        onPaid()
                    }
                    "pending" -> {
                        update(state.copy(payment = payment, isSubmitting = false))
                        reopen()
                    }
                    else -> update(state.copy(
                        payment = payment,
                        isSubmitting = false,
                        result = PaymentCheckoutResult.FAILURE,
                    ))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (owner == generation && isCurrent(attempt)) {
                    update(state.copy(isSubmitting = false, error = readable(error, creatingPayment = true)))
                }
            } finally {
                if (owner == generation) submitJob = null
            }
        }.also { it.start() }
    }

    fun reopen() {
        val payment = state.payment ?: return
        val url = payment.paymentUrl
        if (payment.status != "pending") return
        if (url == null || !isSafePaymentUrl(url)) {
            browserFailed()
            return
        }
        update(state.copy(launchUrl = url, error = null))
    }

    fun consumeLaunchUrl() = update(state.copy(launchUrl = null))

    fun dismissResult() = update(state.copy(result = null))

    fun browserFailed() = update(state.copy(launchUrl = null, error = tr(
        currentState().personalizationSettings.language,
        "Не удалось открыть платёжную страницу. Попробуйте открыть её ещё раз.",
        "Could not open the payment page. Please try opening it again.",
    )))

    fun refreshStatus() {
        if (statusJob != null || submitJob != null) return
        val id = state.payment?.publicId ?: restorePaymentId() ?: return
        val attempt = currentAuthAttempt() ?: return
        val owner = generation
        update(state.copy(isChecking = true, error = null))
        val revision = ++statusRevision
        statusJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                repeat(10) { index ->
                    val payment = loadPayments(attempt).firstOrNull { it.publicId == id }
                    if (owner != generation || revision != statusRevision || !isCurrent(attempt)) return@launch
                    if (payment == null) {
                        savePaymentId(null)
                        update(state.copy(payment = null, isChecking = false))
                        return@launch
                    }
                    val previousStatus = state.payment?.status?.lowercase()
                    val status = payment.status.lowercase()
                    val result = when {
                        status == "paid" && previousStatus != "paid" -> PaymentCheckoutResult.SUCCESS
                        status in PAYMENT_FAILURE_STATUSES && previousStatus != status -> PaymentCheckoutResult.FAILURE
                        else -> state.result
                    }
                    update(state.copy(payment = payment, result = result))
                    if (status == "paid" && previousStatus != "paid") onPaid()
                    if (status != "pending") return@launch
                    if (index < 9) delay(pollDelayMillis)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (owner == generation && revision == statusRevision && isCurrent(attempt)) update(state.copy(error = readable(error)))
            } finally {
                if (owner == generation && revision == statusRevision) {
                    if (isCurrent(attempt)) update(state.copy(isChecking = false))
                    statusJob = null
                }
            }
        }.also { it.start() }
    }

    fun stopChecking() {
        statusRevision++
        statusJob?.cancel()
        statusJob = null
        update(state.copy(isChecking = false))
    }

    fun invalidate() {
        generation++
        clearPromo()
        historyJob?.cancel()
        historyJob = null
        configJob?.cancel()
        configJob = null
        submitJob?.cancel()
        submitJob = null
        stopChecking()
        savePaymentId(null)
        update(PaymentCheckoutState())
    }

    private fun readable(error: Exception, creatingPayment: Boolean = false): String {
        val language = currentState().personalizationSettings.language
        if (error is BackendException) {
            when (error.message) {
                "Промокод недействителен или срок его действия истёк" ->
                    return tr(language, "Промокод недействителен или истёк. Проверьте код.", "This promo code is invalid or expired. Check the code.")
                "Промокод на скидку можно применить только перед оплатой" ->
                    return tr(language, "Введите промокод при оплате тарифа.", "Enter the promo code at checkout.")
                "Нельзя использовать собственный промокод" ->
                    return tr(language, "Свой промокод использовать нельзя. Введите другой.", "You cannot use your own promo code. Enter a different one.")
                "Реферальный промокод уже использован", "Промокод уже использован" ->
                    return tr(language, "Вы уже использовали этот промокод.", "You have already used this promo code.")
                "Промокод не действует на выбранный тариф" ->
                    return tr(language, "Промокод не действует на выбранный тариф.", "This promo code does not apply to this plan.")
                "Для этого промокода уже создан платёж. Продолжите его в истории оплат",
                "Завершите предыдущую оплату с реферальным кодом" ->
                    return tr(language, "Платёж с этим кодом уже создан. Продолжите его в истории оплат.", "A payment with this code already exists. Continue it in payment history.")
                "Укажите корректную почту в профиле перед оплатой" ->
                    return tr(language, "Перед оплатой укажите почту в профиле.", "Add an email to your profile before paying.")
                "Plan not found", "Выберите платный тариф" ->
                    return tr(language, "Тариф недоступен. Выберите другой.", "This plan is unavailable. Choose a different plan.")
                "Payments are not available yet", "Platega is not configured yet" ->
                    return tr(language, "Оплата временно недоступна. Попробуйте позже.", "Payments are temporarily unavailable. Try again later.")
            }
        }
        // A missing response does not imply that the invoice was not created.
        val unknownOutcome = when (error) {
            is IOException, is JSONException -> true
            is BackendException -> error.statusCode == 0 || error.statusCode == 408 || error.statusCode in 500..599
            else -> error.message == "invalid_payment_response"
        }
        if (creatingPayment && unknownOutcome) {
            return tr(language,
                "Не удалось подтвердить создание платежа. Перед повторной оплатой проверьте историю оплат.",
                "Could not confirm payment creation. Check your payment history before paying again.",
            ) + " (PAY-01)"
        }
        return AppErrorMapper.readableNetworkError(language, error)
    }
}

private val PAYMENT_FAILURE_STATUSES = setOf("failed", "canceled", "refunded")
