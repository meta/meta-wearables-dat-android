/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.pixelandtexel.birdspotter.features.settings

import android.os.Looper
import com.meta.pixelandtexel.birdspotter.domain.GlassesAccess
import com.meta.pixelandtexel.birdspotter.domain.GlassesDeviceInfo
import com.meta.pixelandtexel.birdspotter.domain.GlassesPermission
import com.meta.pixelandtexel.birdspotter.domain.GlassesRegistrationState
import com.meta.pixelandtexel.birdspotter.domain.GlassesSessionRepository
import com.meta.pixelandtexel.birdspotter.domain.GlassesSessionState
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import org.robolectric.Shadows.shadowOf

/** Glasses whose session stays STARTED until its collector hangs up, counting how many are held. */
internal class HeldGlassesSession : GlassesSessionRepository {
  var held = 0
    private set

  var opened = 0
    private set

  override fun registrationStateStream(): Flow<GlassesRegistrationState> = emptyFlow()

  override fun deviceInfoStream(): Flow<GlassesDeviceInfo?> = emptyFlow()

  override fun sessionStream(): Flow<GlassesSessionState> = flow {
    opened++
    held++
    try {
      emit(GlassesSessionState.STARTED)
      awaitCancellation()
    } finally {
      held--
    }
  }

  override suspend fun access(permission: GlassesPermission): GlassesAccess = GlassesAccess.GRANTED
}

/** Drains the main looper until [condition] holds, or gives up so the assertion after it fails. */
internal fun settle(attempts: Int = 200, condition: () -> Boolean) {
  repeat(attempts) {
    if (condition()) return
    shadowOf(Looper.getMainLooper()).idle()
    Thread.sleep(5)
  }
}
