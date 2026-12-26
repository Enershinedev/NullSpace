package com.mirage.vpn.core

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.XrayConfigSanitizer

internal data class EnginePlan(
    val config: String,
    val nativeHy2: Boolean,
    val fallbackReason: String? = null,
) {
    fun actualEngineKind(protocol: ProfileProtocol): EngineKind = when {
        nativeHy2 -> EngineKind.NATIVE_HY2
        protocol == ProfileProtocol.HYSTERIA2 -> EngineKind.XRAY_HY2
        else -> EngineKind.XRAY
    }

    fun notice(): String {
        if (!nativeHy2) return ""
        return buildString {
            if (fallbackReason != null) append("Переход на нативную Hysteria 2. ")
            append("DNS приложений задаёт Android. Имя сервера разрешает системная сеть. ")
            append("Перехват DNS в Xray недоступен.")
        }
    }
}

internal class ProfileConfigException(message: String?, cause: Throwable? = null) : Exception(message, cause)

// Use the same outbound selection and testXray validation for URL tests and VPN.
// A null credential means pingBatch, which only reads the outbounds.
internal suspend fun planEngine(
    profile: VpnProfile,
    settings: AppSettings,
    auth: SocksCredentials?,
    validate: suspend (String) -> CoreValidationResult,
): EnginePlan = planEngine(
    profile = profile,
    settings = settings,
    auth = auth,
    isolateControlTargets = false,
    validate = validate,
)

internal suspend fun planEngine(
    profile: VpnProfile,
    settings: AppSettings,
    auth: SocksCredentials?,
    isolateControlTargets: Boolean,
    allowGeckoInXray: Boolean = false,
    disableChromeParrotInXray: Boolean = false,
    allowNativeFallback: Boolean = true,
    validate: suspend (String) -> CoreValidationResult,
): EnginePlan {
    val hy2 = profile.protocol == ProfileProtocol.HYSTERIA2
    val raw = profile.configJson
    if (hy2) {
        val fields = Hysteria2ConfigHelper.validate(raw)
        if (!fields.ok) throw ProfileConfigException(fields.message)
        if (!settings.hy2ViaXray) return EnginePlan(raw, true)
    }
    val source = if (hy2) Hysteria2XrayConverter.toXrayOutboundConfig(
        hy2ConfigJson = raw,
        allowGecko = allowGeckoInXray,
        disableChromeParrot = disableChromeParrotInXray,
    ).getOrElse {
        if (!allowNativeFallback) throw ProfileConfigException(it.message ?: "Ошибка конвертации Hy2", it)
        return EnginePlan(raw, true, it.message ?: "Ошибка конвертации Hy2")
    } else raw
    val config = try {
        XrayConfigSanitizer.sanitize(source, auth?.port, settings, auth, isolateControlTargets)
    } catch (e: org.json.JSONException) {
        throw ProfileConfigException(e.message, e)
    } catch (e: IllegalArgumentException) {
        throw ProfileConfigException(e.message, e)
    }
    val validation = validate(config)
    if (validation.ok) return EnginePlan(config, false)
    if (hy2 && allowNativeFallback) return EnginePlan(raw, true, validation.message)
    throw ProfileConfigException("Ошибка конфига Xray: ${validation.message}")
}

// runXray reconstructs the instance. Only explicit configuration diagnostics
// can change the engine here. Binding, transport and lifecycle errors propagate.
internal fun isXrayConfigFailure(error: Exception): Boolean {
    val message = error.message.orEmpty().lowercase()
    return !isBindConflict(message) && listOf(
        "failed to load config", "failed to build config", "infra/conf:", "invalid mode ",
    ).any { it in message }
}
