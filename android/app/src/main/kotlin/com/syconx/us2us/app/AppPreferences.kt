package com.syconx.us2us.app

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.syconx.us2us.domain.NotificationPreferences
import com.syconx.us2us.domain.ThemePreference
import com.syconx.us2us.ui.env.U2Preferences
import com.syconx.us2us.ui.l10n.AppLanguage

/**
 * Device-level preferences that must be readable before unlocking (the lock screen is themed and
 * localized too): theme, language, screen-awake opt-in and the save notice's acknowledgement. Not sensitive, so
 * they live in plain shared preferences (excluded from backups like everything else); everything
 * else is in the vault. The keys are the iOS ones.
 *
 * The language is also applied as the app's per-app locale ([AppLanguage.apply]), which recreates
 * the activity; the app's state lives in the application and survives it.
 */
class AppPreferences(private val store: SharedPreferences, private val appliesLanguage: Boolean = true) : U2Preferences, NotificationPreferences {
    private var themeState by mutableStateOf(store.getString(THEME_KEY, null)?.let(ThemePreference::fromRaw) ?: ThemePreference.System)
    private var languageState by mutableStateOf(AppLanguage.fromRaw(store.getString(LANGUAGE_KEY, null)) ?: AppLanguage.System)
    private var saveNoticeState by mutableStateOf(store.getBoolean(SAVE_NOTICE_KEY, false))
    private var keepScreenOnState by mutableStateOf(store.getBoolean(KEEP_SCREEN_ON_KEY, false))
    private var acceptedTermsState by mutableStateOf(store.getString(ACCEPTED_TERMS_KEY, null))

    /** The Terms of Use version accepted on this phone; not sensitive, and needed before any account exists. */
    override var acceptedTermsVersion: String?
        get() = acceptedTermsState
        set(value) {
            acceptedTermsState = value
            store.edit().apply { if (value == null) remove(ACCEPTED_TERMS_KEY) else putString(ACCEPTED_TERMS_KEY, value) }.apply()
        }

    override var keepScreenOn: Boolean
        get() = keepScreenOnState
        set(value) {
            keepScreenOnState = value
            store.edit().putBoolean(KEEP_SCREEN_ON_KEY, value).apply()
        }

    override var theme: ThemePreference
        get() = themeState
        set(value) {
            themeState = value
            store.edit().putString(THEME_KEY, value.raw).apply()
        }

    override var language: AppLanguage
        get() = languageState
        set(value) {
            languageState = value
            store.edit().putString(LANGUAGE_KEY, value.raw).apply()
            if (appliesLanguage) value.apply()
        }

    override var hasAcknowledgedSaveNotice: Boolean
        get() = saveNoticeState
        set(value) {
            saveNoticeState = value
            store.edit().apply { if (value) putBoolean(SAVE_NOTICE_KEY, true) else remove(SAVE_NOTICE_KEY) }.apply()
        }

    /**
     * This phone registered with Firebase for notifications (the user turned them on here;
     * PROTOCOL §4.8). Kept outside the vault so that the registration is deleted even when the
     * vault that held the setting is gone (a wipe, an erase, a restore over it), and read at
     * launch, before any unlock, to let Firebase show a notification. It says only that
     * notifications were turned on on this phone.
     */
    override var holdsNotificationRegistration: Boolean
        get() = store.getBoolean(NOTIFICATION_REGISTRATION_KEY, false)
        set(value) {
            store.edit().apply { if (value) putBoolean(NOTIFICATION_REGISTRATION_KEY, true) else remove(NOTIFICATION_REGISTRATION_KEY) }.apply()
        }

    /** The account came to this phone by a restore or a transfer and notifications were not turned on here yet. */
    override var notificationsStayedBehind: Boolean
        get() = store.getBoolean(NOTIFICATIONS_STAYED_BEHIND_KEY, false)
        set(value) {
            store.edit().apply { if (value) putBoolean(NOTIFICATIONS_STAYED_BEHIND_KEY, true) else remove(NOTIFICATIONS_STAYED_BEHIND_KEY) }.apply()
        }

    /**
     * `U2ResetPreferences`: forgets the saved theme, language, save notice and accepted terms (as on
     * iOS). The mark of a Firebase registration stays: only deleting the registration clears it.
     */
    fun reset() {
        store.edit().remove(THEME_KEY).remove(LANGUAGE_KEY).remove(SAVE_NOTICE_KEY).remove(KEEP_SCREEN_ON_KEY).remove(ACCEPTED_TERMS_KEY)
            .remove(NOTIFICATIONS_STAYED_BEHIND_KEY).apply()
        themeState = ThemePreference.System
        saveNoticeState = false
        keepScreenOnState = false
        acceptedTermsState = null
        language = AppLanguage.System
    }

    /** Makes the per-app locale match the saved language (a launch after the system lost it, or a restore of the app). */
    fun applyLanguage() {
        if (appliesLanguage) languageState.apply()
    }

    companion object {
        const val THEME_KEY = "u2.theme"
        const val LANGUAGE_KEY = "u2.language"
        const val SAVE_NOTICE_KEY = "u2.saveNotice.acknowledged"
        const val KEEP_SCREEN_ON_KEY = "u2.keepScreenOn"
        const val ACCEPTED_TERMS_KEY = "u2.acceptedTerms"
        const val NOTIFICATION_REGISTRATION_KEY = "u2.notifications.registered"
        const val NOTIFICATIONS_STAYED_BEHIND_KEY = "u2.notifications.stayedBehind"

        /** The file the app's preferences are kept in. */
        const val FILE = "us2us.preferences"

        fun of(context: Context): AppPreferences = AppPreferences(context.getSharedPreferences(FILE, Context.MODE_PRIVATE))
    }
}
