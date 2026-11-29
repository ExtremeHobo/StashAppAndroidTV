package com.github.damontecres.stashapp.util

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.github.damontecres.stashapp.R
import com.github.damontecres.stashapp.proto.PinPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Properties

/**
 * PIN / presence prefs live in Proto DataStore (Compose UI) and optionally SharedPreferences
 * (legacy leanback). Initial setup historically wrote PIN only to DataStore while
 * [com.github.damontecres.stashapp.RootActivity] read SharedPreferences — that skipped the PIN gate.
 *
 * Always prefer DataStore, then heal SharedPreferences so legacy readers stay consistent.
 */
object AppPin {
    private const val TAG = "AppPin"
    private const val BOOTSTRAP_FILE = "presence_bootstrap.properties"

    fun pinPreferences(context: Context): PinPreferences =
        runBlocking {
            context.preferences.data
                .first()
                .pinPreferences
        }

    fun hasPin(context: Context): Boolean = resolvePinCode(context).isNotNullOrBlank()

    fun resolvePinCode(context: Context): String {
        val proto = pinPreferences(context)
        val protoPin = proto.pin.trim()
        val shared =
            PreferenceManager
                .getDefaultSharedPreferences(context)
                .getString(context.getString(R.string.pref_key_pin_code), "")
                ?.trim()
                .orEmpty()
        val pin = protoPin.ifBlank { shared }
        if (pin.isBlank()) {
            return ""
        }
        // Heal whichever store is missing the PIN so both gates stay consistent.
        if (protoPin.isBlank()) {
            runBlocking {
                context.preferences.updateData {
                    it.updatePinPreferences { this.pin = pin }
                }
            }
        }
        if (shared != pin) {
            healSharedPreferences(context, proto.toBuilder().setPin(pin).build())
        }
        return pin
    }

    fun presenceConfig(context: Context): PresencePinUnlock.Config {
        val proto = pinPreferences(context)
        val protoConfig = configFromProto(proto)
        val sharedPrefs = PreferenceManager.getDefaultSharedPreferences(context)
        val sharedConfig = PresencePinUnlock.configFrom(sharedPrefs, context)

        if (!protoConfig.isConfigured && sharedConfig.isConfigured) {
            // Fallback migration path: if DataStore is missing a complete HA config
            // but SharedPreferences already has one, trust SP and backfill DataStore.
            persistPresenceConfig(context, sharedConfig)
            return sharedConfig
        }

        if (!protoConfig.isConfigured) {
            val boot = loadBootstrapConfig(context)
            if (boot != null && boot.isConfigured) {
                Log.i(TAG, "Loaded presence config from $BOOTSTRAP_FILE")
                persistPresenceConfig(context, boot)
                deleteBootstrapFile(context)
                return boot
            }
            Log.i(
                TAG,
                "Presence not configured: protoEnabled=${protoConfig.enabled} " +
                    "protoHasToken=${protoConfig.haToken.isNotBlank()} " +
                    "sharedEnabled=${sharedConfig.enabled} " +
                    "sharedHasToken=${sharedConfig.haToken.isNotBlank()}",
            )
            // Do NOT heal incomplete proto into SharedPreferences — that wipes a good SP token.
            return protoConfig
        }

        // DataStore is source-of-truth once configured; heal SP for legacy readers.
        healSharedPreferences(context, proto)
        return protoConfig
    }

    fun writePinToSharedPreferences(
        context: Context,
        pin: String,
        autoSubmit: Boolean? = null,
    ) {
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putString(context.getString(R.string.pref_key_pin_code), pin)
            if (autoSubmit != null) {
                putBoolean(context.getString(R.string.pref_key_pin_code_auto), autoSubmit)
            }
        }
    }

    private fun configFromProto(proto: PinPreferences): PresencePinUnlock.Config =
        PresencePinUnlock.Config(
            enabled = proto.presenceUnlockEnabled,
            haUrl =
                proto.haUrl
                    .trim()
                    .trimEnd('/')
                    .ifBlank { PresencePinUnlock.DEFAULT_HA_URL },
            haToken = proto.haToken.trim(),
            samEntity = proto.haSamEntity.trim().ifBlank { PresencePinUnlock.DEFAULT_SAM_ENTITY },
            meghanEntity =
                proto.haMeghanEntity.trim().ifBlank { PresencePinUnlock.DEFAULT_MEGHAN_ENTITY },
            guestEntity =
                proto.haGuestEntity.trim().ifBlank { PresencePinUnlock.DEFAULT_GUEST_ENTITY },
        )

    private fun persistPresenceConfig(
        context: Context,
        config: PresencePinUnlock.Config,
    ) {
        runBlocking {
            context.preferences.updateData {
                it.updatePinPreferences {
                    presenceUnlockEnabled = config.enabled
                    haUrl = config.haUrl
                    haToken = config.haToken
                    haSamEntity = config.samEntity
                    haMeghanEntity = config.meghanEntity
                    haGuestEntity = config.guestEntity
                }
            }
        }
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putBoolean(context.getString(R.string.pref_key_presence_unlock_enabled), config.enabled)
            putString(context.getString(R.string.pref_key_ha_url), config.haUrl)
            putString(context.getString(R.string.pref_key_ha_token), config.haToken)
            putString(context.getString(R.string.pref_key_ha_sam_entity), config.samEntity)
            putString(context.getString(R.string.pref_key_ha_meghan_entity), config.meghanEntity)
            putString(context.getString(R.string.pref_key_ha_guest_entity), config.guestEntity)
        }
    }

    private fun bootstrapFile(context: Context): File? {
        val dir = context.getExternalFilesDir(null) ?: return null
        return File(dir, BOOTSTRAP_FILE)
    }

    private fun loadBootstrapConfig(context: Context): PresencePinUnlock.Config? {
        val file = bootstrapFile(context) ?: return null
        if (!file.isFile) return null
        return try {
            val props = Properties()
            file.inputStream().use { props.load(it) }
            PresencePinUnlock.Config(
                enabled = props.getProperty("enabled", "true").toBooleanStrictOrNull() ?: true,
                haUrl =
                    props
                        .getProperty("ha_url", PresencePinUnlock.DEFAULT_HA_URL)
                        .trim()
                        .trimEnd('/')
                        .ifBlank { PresencePinUnlock.DEFAULT_HA_URL },
                haToken = props.getProperty("ha_token", "").trim(),
                samEntity =
                    props
                        .getProperty("sam_entity", PresencePinUnlock.DEFAULT_SAM_ENTITY)
                        .trim()
                        .ifBlank { PresencePinUnlock.DEFAULT_SAM_ENTITY },
                meghanEntity =
                    props
                        .getProperty("meghan_entity", PresencePinUnlock.DEFAULT_MEGHAN_ENTITY)
                        .trim()
                        .ifBlank { PresencePinUnlock.DEFAULT_MEGHAN_ENTITY },
                guestEntity =
                    props
                        .getProperty("guest_entity", PresencePinUnlock.DEFAULT_GUEST_ENTITY)
                        .trim()
                        .ifBlank { PresencePinUnlock.DEFAULT_GUEST_ENTITY },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read $BOOTSTRAP_FILE", e)
            null
        }
    }

    private fun deleteBootstrapFile(context: Context) {
        try {
            bootstrapFile(context)?.delete()
        } catch (_: Exception) {
            // Best-effort cleanup; config is already persisted.
        }
    }

    private fun healSharedPreferences(
        context: Context,
        proto: PinPreferences,
    ) {
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putString(context.getString(R.string.pref_key_pin_code), proto.pin)
            putBoolean(
                context.getString(R.string.pref_key_pin_code_auto),
                proto.autoSubmit,
            )
            putBoolean(
                context.getString(R.string.pref_key_presence_unlock_enabled),
                proto.presenceUnlockEnabled,
            )
            putString(
                context.getString(R.string.pref_key_ha_url),
                proto.haUrl.ifBlank { PresencePinUnlock.DEFAULT_HA_URL },
            )
            putString(context.getString(R.string.pref_key_ha_token), proto.haToken)
            putString(
                context.getString(R.string.pref_key_ha_sam_entity),
                proto.haSamEntity.ifBlank { PresencePinUnlock.DEFAULT_SAM_ENTITY },
            )
            putString(
                context.getString(R.string.pref_key_ha_meghan_entity),
                proto.haMeghanEntity.ifBlank { PresencePinUnlock.DEFAULT_MEGHAN_ENTITY },
            )
            putString(
                context.getString(R.string.pref_key_ha_guest_entity),
                proto.haGuestEntity.ifBlank { PresencePinUnlock.DEFAULT_GUEST_ENTITY },
            )
        }
    }
}
