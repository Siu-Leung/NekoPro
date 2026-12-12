/*******************************************************************************
 *                                                                             *
 *  Copyright (C) 2017 by Max Lv <max.c.lv@gmail.com>                          *
 *  Copyright (C) 2017 by Mygod Studio <contact-shadowsocks-android@mygod.be>  *
 *                                                                             *
 *  This program is free software: you can redistribute it and/or modify       *
 *  it under the terms of the GNU General Public License as published by       *
 *  the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                        *
 *                                                                             *
 *  This program is distributed in the hope that it will be useful,            *
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 *  GNU General Public License for more details.                               *
 *                                                                             *
 *  You should have received a copy of the GNU General Public License          *
 *  along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                             *
 *******************************************************************************/

package io.nekohasekai.sagernet

import android.app.Activity
import android.content.Intent
import android.content.pm.ShortcutManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import androidx.core.content.getSystemService
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ui.VpnRequestActivity

/**
 * Resolves the target profile ID for a shortcut launch:
 * - Returns `-1L` when [hasProfileExtra] is `false` (generic Quick Toggle shortcut).
 * - Returns [rawProfileId] when [hasProfileExtra] is `true`, [rawProfileId] > `0L`, and [profileExists] holds.
 * - Returns `null` when [hasProfileExtra] is `true` for `0L`, negative IDs, or deleted profiles so
 *   `DataStore.selectedProxy` is never overwritten with a dangling/zero profile ID.
 */
internal inline fun resolveShortcutTargetProfileId(
    hasProfileExtra: Boolean,
    rawProfileId: Long,
    profileExists: (Long) -> Boolean,
): Long? {
    if (!hasProfileExtra) return -1L
    return if (rawProfileId > 0L && profileExists(rawProfileId)) rawProfileId else null
}

@Suppress("DEPRECATION")
class QuickToggleShortcut : Activity(), SagerConnection.Callback {
    private val connection = SagerConnection(SagerConnection.CONNECTION_ID_SHORTCUT, listenForDeath = true)
    private var hasProfileExtra = false
    private var profileId = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == Intent.ACTION_CREATE_SHORTCUT) {
            setResult(RESULT_OK, ShortcutManagerCompat.createShortcutResultIntent(this,
                ShortcutInfoCompat.Builder(this, "toggle")
                    .setIntent(Intent(this,
                        QuickToggleShortcut::class.java).setAction(Intent.ACTION_MAIN))
                    .setIcon(IconCompat.createWithResource(this,
                        R.drawable.ic_qu_shadowsocks_launcher))
                    .setShortLabel(getString(R.string.quick_toggle))
                    .build()))
            finish()
        } else if (intent?.component?.className != QuickToggleShortcut::class.java.name) {
            // The exported QuickToggleShortcutCreator alias only handles ACTION_CREATE_SHORTCUT.
            finish()
        } else {
            hasProfileExtra = intent.hasExtra("profile")
            profileId = intent.getLongExtra("profile", -1L)
            connection.connect(this, this)
            if (Build.VERSION.SDK_INT >= 25) {
                getSystemService<ShortcutManager>()?.reportShortcutUsed(if (profileId > 0L) "shortcut-profile-$profileId" else "toggle")
            }
        }
    }

    override fun onServiceConnected(service: ISagerNetService) {
        val stateOrdinal = try {
            service.state
        } catch (_: RemoteException) {
            finish()
            return
        }
        val targetId = resolveShortcutTargetProfileId(hasProfileExtra, profileId) { candidateId ->
            SagerDatabase.proxyDao.getById(candidateId) != null
        }
        if (targetId == null) {
            finish()
            return
        }
        val state = BaseService.State.values().getOrNull(stateOrdinal)
        when {
            state != null && state.canStop -> {
                if (targetId == DataStore.selectedProxy || targetId == -1L) {
                    SagerNet.stopService()
                } else {
                    DataStore.selectedProxy = targetId
                    SagerNet.reloadService(io.nekohasekai.sagernet.bg.ReloadReason.SelectorOnly(targetId))
                }
            }
            state == BaseService.State.Stopped || state == BaseService.State.Idle -> {
                if (targetId > 0L) DataStore.selectedProxy = targetId
                if (DataStore.serviceMode == Key.MODE_VPN && VpnService.prepare(this) != null) {
                    startActivity(Intent(this, VpnRequestActivity::class.java))
                } else {
                    SagerNet.startService()
                }
            }
        }
        finish()
    }

    override fun onServiceDisconnected() {
        finish()
    }

    override fun onBinderDied() {
        finish()
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}

    override fun onDestroy() {
        connection.disconnect(this)
        super.onDestroy()
    }
}
