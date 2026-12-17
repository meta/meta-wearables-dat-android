/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.pixelandtexel.birdspotter.features.settings

import android.content.Context
import android.os.Looper
import com.meta.pixelandtexel.birdspotter.data.catalog.Species
import com.meta.pixelandtexel.birdspotter.data.catalog.SpeciesGroup
import com.meta.pixelandtexel.birdspotter.data.catalog.SpeciesWithMedia
import com.meta.pixelandtexel.birdspotter.data.display.DisplaySettingsStore
import com.meta.pixelandtexel.birdspotter.domain.BirdCatalogRepository
import com.meta.pixelandtexel.birdspotter.domain.GlassesDisplayRepository
import com.meta.pixelandtexel.birdspotter.domain.GlassesSessionState
import com.meta.pixelandtexel.birdspotter.domain.IdentifyQuery
import com.meta.pixelandtexel.birdspotter.ui.previews.PreviewCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * The display screen's two pieces of policy: **which birds a query offers to send**, and **when the
 * custom card is ready to go up.**
 *
 * The matching itself belongs to Explore and is pinned by `ExploreViewModelTest`; what is under
 * test here is only the seam this screen adds — a blank field offers the whole guide, anything else
 * offers Explore's matches — against `PreviewCatalog.guide` for the same reason that test uses it.
 * The custom card's rule is the other seam: a bird chosen and a message with ink in it, or the
 * button never appears.
 *
 * Scenario names are fixed by the testing-parity rule.
 */
@RunWith(RobolectricTestRunner::class)
class GlassesDisplayViewModelTest {

  private val guide = PreviewCatalog.guide

  private val glasses = HeldGlassesSession()
  private val panel = CountingDisplay()
  private val viewModel by lazy {
    GlassesDisplayViewModel(
        glasses,
        panel,
        EmptyCatalog,
        DisplaySettingsStore(
            RuntimeEnvironment.getApplication()
                .getSharedPreferences("display", Context.MODE_PRIVATE),
        ),
    )
  }

  @Test
  fun openingTheScreenHoldsNoSession() {
    val state = viewModel.uiState
    shadowOf(Looper.getMainLooper()).idle()

    assertFalse(state.value.isRunning)
    assertEquals(0, glasses.opened)
  }

  @Test
  fun stopReleasesTheGlassesAndClearsThePanel() {
    viewModel.start()
    settle { viewModel.uiState.value.sessionState == GlassesSessionState.STARTED }
    viewModel.show(PreviewCatalog.blueJay)
    settle { viewModel.uiState.value.shownBird != null }
    assertEquals(1, glasses.held)

    viewModel.stop()
    settle { glasses.held == 0 && panel.clears == 1 }

    val state = viewModel.uiState.value
    assertEquals(0, glasses.held)
    assertEquals(1, panel.clears)
    assertFalse(state.isRunning)
    assertNull(state.sessionState)
    assertNull(state.shownBird)
  }

  private fun ids(species: List<SpeciesWithMedia>): List<String> = species.map { it.species.id }

  @Test
  fun aBlankQueryOffersTheWholeGuideInBrowseOrder() {
    // The screen opens ready to send: every bird on the table, in the order the guide
    // prints them, with nothing typed.
    val birds = GlassesDisplayViewModel.birdsFor("", guide)

    assertEquals(
        listOf(
            "american-crow",
            "blue-jay",
            "common-raven",
            "american-robin",
            "eastern-bluebird",
            "wood-thrush",
        ),
        ids(birds),
    )
  }

  @Test
  fun aWhitespaceQueryIsBlank() {
    // A field somebody spaced through must not read as a search for nothing.
    val birds = GlassesDisplayViewModel.birdsFor("   ", guide)

    assertEquals(6, birds.size)
  }

  @Test
  fun aQueryOffersWhatExploreWouldFind() {
    // One search policy in the app: what this field matches is exactly what Explore's
    // matches, so a bird findable there is sendable here by the same letters.
    val birds = GlassesDisplayViewModel.birdsFor("corvus", guide)

    assertEquals(listOf("american-crow", "common-raven"), ids(birds))
  }

  @Test
  fun aCustomCardNeedsBothABirdAndAMessage() {
    // Half a setup sends nothing: no bird means nowhere for the line to go, and no
    // line means the ordinary card already says it better.
    assertTrue(GlassesDisplayViewModel.customCardReady(PreviewCatalog.blueJay, "The one to watch."))
    assertFalse(GlassesDisplayViewModel.customCardReady(null, "The one to watch."))
    assertFalse(GlassesDisplayViewModel.customCardReady(PreviewCatalog.blueJay, ""))
  }

  @Test
  fun aWhitespaceMessageIsNoMessage() {
    // A message somebody spaced through must not put a card up with a blank last line.
    assertFalse(GlassesDisplayViewModel.customCardReady(PreviewCatalog.blueJay, "   \n"))
  }
}

private class CountingDisplay : GlassesDisplayRepository {
  var clears = 0
    private set

  override suspend fun showGallery(bird: SpeciesWithMedia, message: String?) = Unit

  override suspend fun clear() {
    clears++
  }
}

private object EmptyCatalog : BirdCatalogRepository {
  override suspend fun allSpecies(): List<Species> = emptyList()

  override suspend fun browseGroups(): List<SpeciesGroup> = emptyList()

  override suspend fun findById(speciesId: String): SpeciesWithMedia? = null

  override suspend fun identifyCandidates(query: IdentifyQuery): List<SpeciesWithMedia> =
      emptyList()

  override suspend fun birdOfTheDay(epochDay: Long): SpeciesWithMedia? = null

  override suspend fun seedVersion(): Int? = null
}
