package com.lomo.ui.component.menu

import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.toImmutableList

class ActionSheetLayoutPlanTest : UiComponentsFunSpec() {
    init {
        test("given mixed tiles and capsules in declaration order when planned then each section keeps order") {
            val subActions =
                listOf(
                    action("image", ActionItemPlacement.Capsule),
                    action("text", ActionItemPlacement.Capsule),
                )
            val plan =
                planActionSheet(
                    listOf(
                        action("edit", ActionItemPlacement.Tile),
                        action("quote", ActionItemPlacement.FeaturedCapsule),
                        action("history", ActionItemPlacement.Capsule),
                        action("copy", ActionItemPlacement.Tile),
                        action("pin", ActionItemPlacement.Tile),
                        action("delete", ActionItemPlacement.Capsule, isDestructive = true),
                        action("share", ActionItemPlacement.Tile, subActions = subActions),
                    ),
                )

            assertSoftly(plan) {
                tiles.labels() shouldBe listOf("edit", "copy", "pin", "share")
                tiles.last().subActions.labels() shouldBe listOf("image", "text")
                featuredCapsules.labels() shouldBe listOf("quote")
                capsules.labels() shouldBe listOf("history", "delete")
            }
        }

        test("given capsule actions only when planned then only the capsule tier is populated") {
            val plan =
                planActionSheet(
                    listOf(
                        action("restore", ActionItemPlacement.Capsule),
                        action("purge", ActionItemPlacement.Capsule, isDestructive = true),
                    ),
                )

            assertSoftly(plan) {
                tiles.shouldBeEmpty()
                featuredCapsules.shouldBeEmpty()
                capsules.labels() shouldBe listOf("restore", "purge")
            }
        }

        test("given five tile actions when planned then the plan is rejected") {
            val error =
                shouldThrow<IllegalArgumentException> {
                    planActionSheet(
                        listOf("a", "b", "c", "d", "e").map { label -> action(label, ActionItemPlacement.Tile) },
                    )
                }

            error.message shouldBe "Action sheet supports at most 4 tiles, got 5: a, b, c, d, e"
        }
    }

    private fun List<ActionItemUi>.labels(): List<String> = map(ActionItemUi::label)

    private fun action(
        label: String,
        placement: ActionItemPlacement,
        isDestructive: Boolean = false,
        subActions: List<ActionItemUi> = emptyList(),
    ): ActionItemUi = ActionItemUi(
        icon = LomoIcons.ContentCopy,
        label = label,
        onClick = {},
        isDestructive = isDestructive,
        placement = placement,
        subActions = subActions.toImmutableList(),
    )
}
