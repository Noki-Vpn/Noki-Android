package com.noki.vpn

import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.AuthRefreshRejectedException
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.PinnedServerUnavailableException
import com.noki.vpn.data.SettingsUnavailableException
import java.io.IOException
import java.net.SocketTimeoutException

object AppErrorMapper {
    fun readableErrorType(error: Throwable): String {
        return when (error) {
            is BackendException -> "backend_${error.statusCode}"
            is IOException -> "network"
            else -> error::class.java.simpleName.ifBlank { "error" }
        }
    }

    fun readableAuthError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        return when (error) {
            is BackendException -> when (error.statusCode) {
                401 -> tr(language, "Неверная почта, имя пользователя или пароль", "Incorrect email, username or password")
                422 -> tr(language, "Проверьте почту или имя пользователя и пароль", "Check your email or username and password")
                else -> readableNetworkError(language, error)
            }

            else -> readableNetworkError(language, error)
        }
    }

    fun readableGoogleAuthError(
        language: AppLanguage,
        error: Throwable,
    ): String = when (error) {
        is BackendException -> when (error.statusCode) {
            401 -> tr(language, "Google не подтвердил вход", "Google could not verify this sign-in")
            409 -> tr(
                language,
                "Этот e-mail уже используется. Войдите по e-mail",
                "This email is already in use. Sign in with email",
            )
            else -> readableNetworkError(language, error)
        }
        else -> readableNetworkError(language, error)
    }

    fun readableTelegramAuthError(
        language: AppLanguage,
        error: Throwable,
    ): String = when (error) {
        is BackendException -> when (error.statusCode) {
            401 -> tr(
                language,
                "Не удалось подтвердить вход через Telegram",
                "Could not verify Telegram sign-in",
            )
            409 -> tr(
                language,
                "Эта ссылка Telegram уже использована. Попробуйте войти ещё раз",
                "This Telegram sign-in was already used. Please try again",
            )
            429 -> tr(
                language,
                "Слишком много попыток. Попробуйте позже",
                "Too many attempts. Try again later",
            )
            503 -> tr(
                language,
                "Вход через Telegram временно недоступен",
                "Telegram sign-in is temporarily unavailable",
            )
            else -> readableNetworkError(language, error)
        }
        is IOException -> tr(
            language,
            "Нет соединения с сервером",
            "Cannot reach the server",
        )
        else -> tr(
            language,
            "Не удалось войти через Telegram. Попробуйте ещё раз",
            "Could not sign in with Telegram. Please try again",
        )
    }

    fun readableTelegramSdkError(
        language: AppLanguage,
        code: String,
    ): String = when (code) {
        "callback_not_received" -> tr(
            language,
            "Telegram не завершил вход. Попробуйте ещё раз",
            "Telegram did not complete sign-in. Please try again",
        )
        "telegram_exchange_failed" -> tr(
            language,
            "Не удалось подтвердить ответ Telegram. Попробуйте ещё раз",
            "Could not verify the Telegram response. Please try again",
        )
        "missing_id_token", "invalid_callback" -> tr(
            language,
            "Не удалось получить данные от Telegram. Попробуйте ещё раз",
            "Could not get data from Telegram. Please try again",
        )
        else -> tr(
            language,
            "Не удалось открыть вход через Telegram. Попробуйте ещё раз",
            "Could not open Telegram sign-in. Please try again",
        )
    }

    fun readableRegistrationError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        return when (error) {
            is BackendException -> when (error.statusCode) {
                409 -> when {
                    error.message == "Credentials setup is not required" ->
                        tr(language, "Регистрация уже завершена. Обновляем данные аккаунта", "Registration is already complete. Refreshing your account")

                    error.message.contains("email", ignoreCase = true) ->
                        tr(language, "Такой e-mail уже зарегистрирован", "This email is already registered")

                    error.message.contains("username", ignoreCase = true) ->
                        tr(language, "Такой username уже занят, попробуйте другой", "This username is taken, try another")

                    else ->
                        tr(language, "Не удалось завершить регистрацию: конфликт данных. Повторите попытку", "Registration could not be completed: conflicting data. Please try again")
                }
                422 -> readableRegistrationValidationError(language, error.message)
                else -> readableNetworkError(language, error)
            }

            else -> readableNetworkError(language, error)
        }
    }

    fun readableAccountSecurityError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        return when (error) {
            is BackendException -> when {
                error.statusCode == 401 && error.message.contains("password", ignoreCase = true) ->
                    tr(language, "Текущий пароль указан неверно", "Current password is incorrect")

                error.message == "Current account email is required" || error.message == "Подтвердите текущую почту аккаунта" ->
                    tr(language, "Сначала подтвердите текущую почту аккаунта", "Verify your current email first")

                error.message == "Сначала привяжите почту к аккаунту" ->
                    tr(language, "Сначала привяжите почту к аккаунту", "Link an email to your account first")

                error.statusCode == 403 ->
                    tr(language, "Доступно только владельцу аккаунта", "Available to the account owner only")

                error.statusCode == 409 && error.message.contains("alternative login", ignoreCase = true) ->
                    tr(
                        language,
                        "Сначала привяжите e-mail и задайте пароль",
                        "Link an email and set a password first",
                    )

                error.statusCode == 409 && error.message.contains("telegram", ignoreCase = true) ->
                    tr(language, "Этот Telegram уже привязан к другому аккаунту", "This Telegram account is already linked")

                error.statusCode == 409 && error.message.contains("email", ignoreCase = true) ->
                    tr(language, "Такой e-mail уже используется", "This email is already in use")

                error.statusCode == 409 && error.message.contains("username", ignoreCase = true) ->
                    tr(language, "Такое имя пользователя уже занято", "This username is already taken")

                error.statusCode == 409 ->
                    tr(language, "Эти данные уже используются другим аккаунтом", "These details are already used by another account")

                error.statusCode == 422 ->
                    readableRegistrationValidationError(language, error.message)

                else -> readableNetworkError(language, error)
            }

            else -> readableNetworkError(language, error)
        }
    }

    fun readableRegistrationEmailError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        return when (error) {
            is BackendException ->
                if (error.statusCode == 409) {
                    tr(language, "Такой e-mail уже зарегистрирован", "This email is already registered")
                } else {
                    readableRegistrationError(language, error)
                }

            else -> readableRegistrationError(language, error)
        }
    }

    fun readableRegistrationUsernameError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        return when (error) {
            is BackendException ->
                when {
                    error.statusCode == 409 ->
                        tr(language, "Такой username уже занят, попробуйте другой", "This username is taken, try another")

                    error.statusCode == 422 && error.message.contains("unsupported", ignoreCase = true) ->
                        tr(
                            language,
                            "Используйте латиницу, цифры, _, - или .",
                            "Use Latin letters, digits, _, - or .",
                        )

                    else -> readableRegistrationError(language, error)
                }

            else -> readableRegistrationError(language, error)
        }
    }

    fun readablePasswordRecoveryError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        return when (error) {
            is BackendException -> when {
                error.statusCode == 404 ->
                    tr(language, "Пользователь с таким e-mail не найден", "No user found with this email")

                error.statusCode == 422 ->
                    readableRegistrationValidationError(language, error.message)

                else -> readableNetworkError(language, error)
            }

            else -> readableNetworkError(language, error)
        }
    }

    fun readableInviteError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        return when (error) {
            is BackendException -> when (error.statusCode) {
                404 -> tr(language, "Код приглашения неверный или истек", "Invite code is invalid or expired")
                409 -> if (error.message == "Device is already linked") {
                    tr(language, "Устройство уже привязано", "Device is already linked")
                } else {
                    readableNetworkError(language, error)
                }
                422 -> tr(language, "Проверьте код приглашения", "Check invite code")
                else -> readableNetworkError(language, error)
            }

            else -> readableNetworkError(language, error)
        }
    }

    fun readableDeviceNameError(language: AppLanguage, error: Throwable): String =
        if (error is BackendException && error.statusCode == 403) {
            tr(language, "Попробуйте другое имя", "Try another name")
        } else {
            readableNetworkError(language, error)
        }

    fun readableNetworkError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        if (error is AuthRefreshRejectedException || error is BackendException && error.statusCode == 401) {
            return tr(language, "Сессия истекла. Войдите в аккаунт снова", "Your session expired. Sign in again")
        }
        return when (error) {
            is BackendException -> when {
                error.statusCode == 426 && error.message == "client_update_required" ->
                    readableVpnError(language, "client_update_required")

                error.message == "Verification code expired" ->
                    tr(language, "Срок действия кода истёк. Запросите новый код", "This code has expired. Request a new code")

                error.message == "Invalid verification code" ->
                    tr(language, "Неверный код. Проверьте код в последнем письме", "Incorrect code. Check the latest email")

                error.message == "Too many verification attempts" ->
                    tr(language, "Слишком много неверных попыток. Запросите новый код", "Too many invalid attempts. Request a new code")

                error.message == "Verification code was sent recently" ->
                    tr(language, "Код уже отправлен. Проверьте почту и папку «Спам»", "A code was just sent. Check your inbox and spam folder")

                error.message == "SMTP is not configured" || error.message == "Failed to send verification email" ->
                    tr(language, "Не удалось отправить письмо. Запросите код позже", "Could not send the email. Request a code later")

                error.message == "Account is unavailable" ->
                    tr(language, "Аккаунт недоступен. Обратитесь в поддержку", "Your account is unavailable. Contact support")

                error.message == "Device is not available" || error.message == "Device is unavailable" ->
                    tr(language, "Проверьте доступ этого устройства в разделе «Устройства»", "Check this device’s access in Devices")

                error.message == "owner_device_required" || error.message == "Active owner device required" ->
                    tr(language, "Доступно только владельцу аккаунта", "Available to the account owner only")

                error.statusCode == 422 &&
                    error.message.trim() == "Устройство INCY с таким названием уже существует" ->
                    tr(language, "Устройство INCY с таким названием уже существует", "An INCY device with this name already exists")

                error.statusCode == 422 ->
                    tr(language, "Проверьте введенные данные", "Check the entered data")

                isDeviceLimitError(error) -> deviceLimitMessage(language)

                error.message.contains("Device limit", ignoreCase = true) ->
                    tr(language, "Достигнут лимит устройств для текущего тарифа", "Device limit reached for the current plan")

                error.message.equals("Active subscription required", true) || error.message.equals("active subscription is required", true) ->
                    tr(language, "Для подключения нужен активный тариф", "An active plan is required to connect")

                error.message.contains("profile is not ready", ignoreCase = true) ->
                    tr(language, "VPN-профиль еще готовится", "Your VPN profile is still being prepared")

                error.statusCode == 403 ->
                    tr(language, "Недостаточно прав для этого действия", "You do not have permission to do this")

                error.statusCode == 413 ->
                    tr(language, "Файл слишком большой. Выберите файл поменьше", "This file is too large. Choose a smaller file")

                error.statusCode == 429 ->
                    tr(language, "Слишком много попыток. Попробуйте позже", "Too many attempts. Try again later")

                error.statusCode in 500..599 ->
                    tr(language, "Сервис временно недоступен. Попробуйте позже", "Service temporarily unavailable. Try again later") +
                        " (HTTP-${error.statusCode})"

                else -> {
                    // The server detail can contain JSON, internal identifiers or personal data.
                    val code = if (error.statusCode in 400..499) "HTTP-${error.statusCode}" else "APP-02"
                    tr(language, "Не удалось выполнить запрос. Повторите попытку", "Request failed. Please try again") + " ($code)"
                }
            }

            is SettingsUnavailableException -> when (error.reason) {
                SettingsUnavailableException.Reason.UNAVAILABLE ->
                    tr(language, "Разблокируйте устройство и повторите попытку", "Unlock your device and try again")
                SettingsUnavailableException.Reason.CORRUPT ->
                    tr(language, "Не удалось прочитать настройки. Обратитесь в поддержку", "Could not read settings. Contact support")
            }

            is SocketTimeoutException ->
                tr(language, "Сервер не ответил вовремя. Повторите попытку", "The server took too long to respond. Try again")

            is IOException ->
                tr(language, "Нет соединения с сервером. Проверьте интернет", "Cannot reach the server. Check your internet connection")

            else ->
                tr(language, "Не удалось выполнить действие. Повторите попытку", "Could not complete the action. Please try again") + " (APP-01)"
        }
    }

    fun readableVpnError(language: AppLanguage, reason: String): String =
        vpnMessage(language, reason, compact = false)

    fun localizeConnectionReason(language: AppLanguage, reason: String, failed: Boolean = false): String =
        if (!failed && reason.isBlank()) "" else vpnMessage(language, reason, compact = true)

    // The service may pass raw network exceptions. Display only known messages,
    // leaving the original reason to the diagnostic log.
    private fun vpnMessage(language: AppLanguage, reason: String, compact: Boolean): String {
        fun text(ru: String, en: String, detailRu: String = ru, detailEn: String = en): String =
            if (compact) tr(language, ru, en) else tr(language, detailRu, detailEn)

        if (isDeviceLimitReason(reason)) {
            return if (compact) tr(language, "Достигнут лимит устройств", "Device limit reached")
            else deviceLimitMessage(language)
        }
        if (isTrafficLimitReason(reason)) return tr(language, "Трафик закончился", "Traffic limit reached")
        return when (reason) {
            "user_stop" -> ""
            "runtime_replacement_in_progress", "ru_entry_selection_changed" ->
                text("Переподключение", "Reconnecting")
            "empty_selected_apps" -> text("Не выбраны приложения", "No apps selected")
            "client_update_required", "ru_route_version_required" -> text(
                "Обновите Noki для подключения", "Update Noki to connect",
                "Обновите Noki для подключения. Обновление доступно в «Безопасности».",
                "Update Noki to connect. The update is available in Security.",
            )
            "underlay_unavailable", "underlay_none", "underlay_waiting_validation" -> text(
                "Ожидание сети", "Waiting for network",
                "Нет доступной сети. VPN восстановится автоматически.", "No network available. VPN will reconnect automatically.",
            )
            "underlay_access_blocked" -> text(
                "Нет доступа к сети", "Network access blocked",
                "Проверьте, разрешён ли Noki доступ к интернету в настройках Android.",
                "Check that Android allows Noki to access the internet.",
            )
            "permission_denied" -> text(
                "Нужно разрешение на VPN", "VPN permission needed",
                "Нажмите кнопку подключения и разрешите Android создать VPN.",
                "Tap Connect and allow Android to set up the VPN.",
            )
            "auth_required", "account_changed", "Device identity mismatch", "Device identity required",
            "Device is not registered", "Device is not active for this account", "Missing authentication token" ->
                text("Войдите в Noki заново", "Sign in to Noki again")
            "settings_unavailable" -> text(
                "Настройки недоступны", "Settings unavailable",
                "Не удалось прочитать настройки. Разблокируйте устройство и откройте Noki снова.",
                "Could not read your settings. Unlock your device and reopen Noki.",
            )
            "runtime_unavailable", "core_start_error", "ru_wireguard_runtime_start_failed" -> text(
                "Не удалось запустить VPN", "VPN could not start",
                "Не удалось запустить VPN. Перезапустите Noki и попробуйте ещё раз.",
                "Could not start the VPN. Restart Noki and try again.",
            )
            "interface_error", "ru_wireguard_interface_error" -> text(
                "Android не запустил VPN", "Android could not start the VPN",
                "Проверьте разрешение на VPN и убедитесь, что другой VPN отключён.",
                "Check your VPN permission and make sure no other VPN is running.",
            )
            "runtime_readiness_error", "runtime_readiness_probe_failed" -> text(
                "Нет ответа через VPN", "No response through VPN",
                "Не удалось проверить соединение через VPN. Проверьте сеть или выберите другой сервер.",
                "Could not verify the VPN connection. Check your network or choose another server.",
            )
            "underlay_recovery_exhausted", "watchdog_recovery_exhausted", "watchdog_recovery_exhausted_lockdown",
            "watchdog_recovery_attempts_exhausted", "transition_error" -> text(
                "Соединение с VPN потеряно", "VPN connection lost",
                "Связь с VPN прервалась. Проверьте интернет и подключитесь снова.",
                "The VPN connection was lost. Check your internet connection and reconnect.",
            )
            "profile_prepare_error", "unusable_profile", "vpn_preparation_timeout" -> text(
                "Не удалось подготовить VPN", "Could not prepare the VPN",
                "Не удалось получить настройки VPN. Проверьте интернет и попробуйте ещё раз.",
                "Could not load VPN settings. Check your internet connection and try again.",
            )
            "selection_changed" -> text("Выбор сервера изменился", "Server selection changed",
                "Сервер изменился во время подключения. Подключитесь снова.",
                "Your server changed during setup. Please reconnect.")
            "ru_wireguard_exit_probe_failed" -> text(
                "Сервер за RU-реле недоступен", "Server beyond RU relay unavailable",
                "RU-реле подключено. Выберите другой сервер VPN.", "RU relay connected. Choose another VPN server.",
            )
            "ru_multihop_conflict" -> if (compact) tr(language, "RU-реле несовместимо с MultiHop", "RU relay conflicts with MultiHop")
                else com.noki.vpn.ui.multiHopUnavailableText(language)
            "ru_location_not_allowed" -> text("Локация недоступна с RU-реле", "Location unavailable via RU relay",
                "Выберите другую локацию для подключения через RU-реле.", "Choose another location for the RU relay.")
            "ru_wireguard_session_timeout" -> text("RU-реле не ответило", "RU relay timed out",
                "RU-реле не ответило вовремя. Проверьте интернет и попробуйте ещё раз.",
                "The RU relay did not respond in time. Check your internet connection and try again.")
            "ru_wireguard_authorization_revoked", "ru_entry_credential_expired", "ru_entry_expired",
            "ru_entry_key_unavailable", "ru_wireguard_key_unavailable", "ru_session_closed",
            "ru_entry_lease_changed", "ru_wireguard_session_changed", "ru_entry_renewal_identity_changed",
            "RU session not found" -> text("Доступ к RU-реле изменился", "RU relay access changed",
                "Подключитесь снова, чтобы обновить доступ к RU-реле.", "Reconnect to renew access to the RU relay.")
            "ru_wireguard_prepare_failed", "ru_wireguard_session_unavailable", "ru_wireguard_selection_invalid",
            "ru_entry_unavailable", "ru_relay_pair_unavailable", "ru_catalog_incomplete",
            "ru_session_policy_incomplete", "ru_session_reservation_incomplete" -> text(
                "RU-реле недоступно", "RU relay unavailable",
                "Не удалось подключиться через RU-реле. Повторите попытку позже.",
                "Could not connect through the RU relay. Try again later.",
            )
            "entry_route_unavailable", "entry_route_not_confirmed", "entry_route_recheck_failed",
            "entry_route_exit_rejected", "entry_route_no_handshake", "MultiHop route unavailable" -> text(
                "Выбранный маршрут недоступен", "Selected route unavailable",
                "Не удалось подключиться по выбранному маршруту. Выберите другой сервер.",
                "Could not connect through the selected route. Choose another server.",
            )
            PinnedServerUnavailableException.CODE, "Exit node unavailable", "Selected server is offline",
            "Server not found", "Location not found" -> text(
                "Выбранный сервер недоступен", "Selected server unavailable",
                "Выбранный сервер недоступен. Выберите другой сервер или «Автовыбор».",
                "The selected server is unavailable. Choose another server or Auto.",
            )
            "runtime_config_invalid", "domain_regexp_invalid" -> text("Проверьте настройки VPN", "Check VPN settings",
                "Не удалось применить настройки VPN. Проверьте правила для сайтов.",
                "Could not apply VPN settings. Check your website rules.")
            "rules_error" -> text("Проверьте список приложений", "Check your app list",
                "Не удалось применить правила VPN. Проверьте выбранные приложения.",
                "Could not apply VPN rules. Check the apps you selected.")
            "app_owner_check_unavailable" -> text("Для фильтра нужен Android 10+", "App filtering needs Android 10+",
                "Фильтр по приложениям требует Android 10 или новее.", "App filtering requires Android 10 or later.")
            "temporary_vpn_limit" -> text("Лимит временных подключений", "Temporary connection limit reached",
                "Лимит временных подключений исчерпан. Попробуйте позже.",
                "Temporary connection limit reached. Try again later.")
            "temporary_vpn_prepare_error" -> text("Временный VPN недоступен", "Temporary VPN unavailable",
                "Не удалось запустить временный VPN. Проверьте интернет и попробуйте ещё раз.",
                "Could not start the temporary VPN. Check your internet connection and try again.")
            else -> text("Ошибка VPN (VPN-01)", "VPN error (VPN-01)",
                "Не удалось подключиться. Если ошибка повторится, сообщите поддержке код VPN-01.",
                "Could not connect. If this happens again, give support the code VPN-01.")
        }
    }

    fun isTrafficLimitError(error: Throwable): Boolean {
        return error is BackendException &&
            error.message.contains("traffic", ignoreCase = true) &&
            error.message.contains("limit", ignoreCase = true)
    }

    fun isDeviceLimitError(error: Throwable): Boolean {
        return error is BackendException &&
            (
                error.message.contains("device_limit", ignoreCase = true) ||
                    error.message.contains("outside current plan device limit", ignoreCase = true)
            )
    }

    fun isDeviceLimitReason(reason: String): Boolean {
        return reason.equals("device_limit", ignoreCase = true) ||
            reason.contains("outside current plan device limit", ignoreCase = true)
    }

    fun isTrafficLimitReason(reason: String): Boolean {
        return reason.equals("traffic_limit", ignoreCase = true) ||
            reason.equals("free_traffic_limit", ignoreCase = true)
    }

    fun deviceLimitMessage(language: AppLanguage): String {
        return tr(
            language,
            "Устройство не входит в лимит тарифа. Проверьте подключенные устройства.",
            "This device is outside your plan limit. Check connected devices.",
        )
    }

    fun readableRegistrationValidationError(
        language: AppLanguage,
        message: String,
    ): String {
        return when {
            message.contains("verification_code", ignoreCase = true) &&
                (
                    message.contains("at most", ignoreCase = true) ||
                        message.contains("max_length", ignoreCase = true)
                ) -> tr(
                    language,
                    "Код должен быть не длиннее 12 символов",
                    "Code must be at most 12 characters",
                )

            message.contains("verification_code", ignoreCase = true) ->
                tr(language, "Код должен быть не короче 4 символов", "Code must be at least 4 characters")

            message.contains("password", ignoreCase = true) ->
                tr(language, "Пароль должен быть не короче 8 символов", "Password must be at least 8 characters")

            message.contains("username", ignoreCase = true) ->
                tr(
                    language,
                    "Username должен быть не короче 3 символов и использовать латиницу, цифры, _, - или .",
                    "Username must be at least 3 characters and use Latin letters, digits, _, - or .",
                )

            message.contains("email", ignoreCase = true) ->
                tr(language, "Введите корректный e-mail", "Enter a valid email")

            else ->
                tr(language, "Проверьте введенные данные", "Check the entered data")
        }
    }

    private fun tr(
        language: AppLanguage,
        russian: String,
        english: String,
    ): String {
        return if (language == AppLanguage.RU) russian else english
    }
}
