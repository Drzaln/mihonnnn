package eu.kanade.tachiyomi.data.sync

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

@Inject
@SingleIn(AppScope::class)
class SyncPreferences(
    preferenceStore: PreferenceStore,
) {

    val syncKey: Preference<String> = preferenceStore.getString(Preference.privateKey("sync_key"), "")

    val deviceId: Preference<String> = preferenceStore.getString(Preference.appStateKey("sync_device_id"), "")

    val peerAddress: Preference<String> = preferenceStore.getString(Preference.appStateKey("sync_peer_address"), "")

    val foregroundService: Preference<Boolean> = preferenceStore.getBoolean(
        Preference.appStateKey("sync_foreground_service"),
        false,
    )
}
