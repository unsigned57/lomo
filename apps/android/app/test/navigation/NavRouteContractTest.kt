package com.lomo.app.navigation

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class NavRouteContractTest : AppFunSpec() {
    init {
        test("given typed routes when serialized for navigation then app owned stable route names are used") {
            NavRoute.Main.serializer().descriptor.serialName shouldBe "main"
            NavRoute.Settings.serializer().descriptor.serialName shouldBe "settings"
            NavRoute.Trash.serializer().descriptor.serialName shouldBe "trash"
            NavRoute.Tag.serializer().descriptor.serialName shouldBe "tag"
            NavRoute.ImageViewer.serializer().descriptor.serialName shouldBe "imageViewer"
            NavRoute.DailyReview.serializer().descriptor.serialName shouldBe "dailyReview"
            NavRoute.Gallery.serializer().descriptor.serialName shouldBe "gallery"
            NavRoute.GalleryReel.serializer().descriptor.serialName shouldBe "galleryReel"
            NavRoute.Statistics.serializer().descriptor.serialName shouldBe "statistics"
            NavRoute.Share.serializer().descriptor.serialName shouldBe "share"
        }
    }
}
