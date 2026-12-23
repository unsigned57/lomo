package com.lomo.app.feature.main

import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass
import com.lomo.app.testing.AppFunSpec
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe

class MainScreenAdaptiveLayoutPolicyTest : AppFunSpec() {
    init {
        test("given compact and medium windows when the sidebar placement resolves then it is a modal drawer") {
            for (width in listOf(360, 411, 600, 700, 839)) {
                withClue("width=${width}dp") {
                    resolveMainSidebarPlacement(WindowSizeClass(minWidthDp = width, minHeightDp = 800)) shouldBe
                        MainSidebarPlacement.ModalDrawer
                }
            }
            withClue("a phone held sideways is wide but too short for a docked pane") {
                resolveMainSidebarPlacement(WindowSizeClass(minWidthDp = 891, minHeightDp = 411)) shouldBe
                    MainSidebarPlacement.ModalDrawer
            }
        }

        test("given expanded and larger windows when the sidebar placement resolves then it is a docked pane") {
            for (width in listOf(840, 1_280, 1_600)) {
                withClue("width=${width}dp") {
                    resolveMainSidebarPlacement(WindowSizeClass(minWidthDp = width, minHeightDp = 800)) shouldBe
                        MainSidebarPlacement.DockedPane
                }
            }
        }

        test(
            "given phone foldable and tablet windows when the modal drawer width resolves then a scrim strip remains",
        ) {
            assertSoftly {
                resolveMainModalDrawerWidth(windowWidth = 360.dp) shouldBe 304.dp
                resolveMainModalDrawerWidth(windowWidth = 411.dp) shouldBe 355.dp
                resolveMainModalDrawerWidth(windowWidth = 700.dp) shouldBe 360.dp
                resolveMainModalDrawerWidth(windowWidth = 40.dp) shouldBe 0.dp
            }
        }

        test(
            "given the docked pane at any visibility when the geometry resolves then the feed stays inside the window",
        ) {
            val window = 2_560
            val pane = 600
            for (step in 0..10) {
                val visibility = step / 10f
                val geometry = resolveMainDockedGeometry(
                    windowWidthPx = window,
                    paneWidthPx = pane,
                    paneVisibility = visibility,
                )
                withClue("visibility=$visibility geometry=$geometry") {
                    assertSoftly {
                        (geometry.paneOffsetPx + pane) shouldBe geometry.feedOffsetPx
                        (geometry.feedOffsetPx + geometry.feedWidthPx) shouldBe window
                    }
                }
            }
            resolveMainDockedGeometry(window, pane, paneVisibility = 1f) shouldBe
                MainDockedGeometry(paneOffsetPx = 0, feedOffsetPx = pane, feedWidthPx = window - pane)
            resolveMainDockedGeometry(window, pane, paneVisibility = 0f) shouldBe
                MainDockedGeometry(paneOffsetPx = -pane, feedOffsetPx = 0, feedWidthPx = window)
            resolveMainDockedGeometry(window, pane, paneVisibility = 1.004f) shouldBe
                MainDockedGeometry(paneOffsetPx = 0, feedOffsetPx = pane, feedWidthPx = window - pane)
        }

        test(
            "given each placement and pane state when the navigation toggle resolves then it names what a press does",
        ) {
            assertSoftly {
                for (paneShown in listOf(true, false)) {
                    withClue("modal drawer, remembered pane shown=$paneShown") {
                        resolveMainSidebarToggle(MainSidebarPlacement.ModalDrawer, dockedPaneShown = paneShown) shouldBe
                            MainSidebarToggle.OpenDrawer
                    }
                }
                resolveMainSidebarToggle(MainSidebarPlacement.DockedPane, dockedPaneShown = true) shouldBe
                    MainSidebarToggle.CollapsePane
                resolveMainSidebarToggle(MainSidebarPlacement.DockedPane, dockedPaneShown = false) shouldBe
                    MainSidebarToggle.ExpandPane
            }
        }
    }
}
