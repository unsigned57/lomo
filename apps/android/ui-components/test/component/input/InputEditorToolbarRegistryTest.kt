package com.lomo.ui.component.input

import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.persistentListOf

class InputEditorToolbarRegistryTest : UiComponentsFunSpec() {
    init {
        test("given persisted order when resolved then registry returns deduplicated app provided actions") {
            val camera = contractTool("camera")
            val image = contractTool("image")
            val custom = contractTool("memo-special")
            val registry =
                InputToolbarRegistry.create(
                    InputToolbarRegistryState(
                        tools = persistentListOf(camera, image, custom),
                    ),
                )

            val tools =
                registry.resolveTools(
                    persistedOrder = listOf("memo-special", "camera", "unknown", "memo-special", "record"),
                )

            tools.map { it.id } shouldContainExactly
                listOf(
                    InputToolbarActionId("memo-special"),
                    InputToolbarActionId("camera"),
                    InputToolbarActionId("image"),
                )
            registry.normalizePersistedOrder(
                listOf("memo-special", "camera", "unknown", "memo-special"),
            ) shouldContainExactly
                listOf(InputToolbarActionId("memo-special"), InputToolbarActionId("camera"))
        }

        test("given grouped capture tool when resolved then subTools are preserved and legacy leaf ids are dropped") {
            val capture =
                contractTool("capture").copy(
                    subTools = persistentListOf(
                        contractTool("camera"),
                        contractTool("record"),
                        contractTool("video"),
                    ),
                )
            val image = contractTool("image")
            val registry =
                InputToolbarRegistry.create(
                    InputToolbarRegistryState(
                        tools = persistentListOf(capture, image),
                    ),
                )

            val tools =
                registry.resolveTools(
                    persistedOrder = listOf("camera", "image", "record", "video", "capture"),
                )

            tools.map { it.id } shouldContainExactly
                listOf(
                    InputToolbarActionId("image"),
                    InputToolbarActionId("capture"),
                )
            tools.first { it.id == InputToolbarActionId("capture") }.subTools.map { it.id } shouldContainExactly
                listOf(
                    InputToolbarActionId("camera"),
                    InputToolbarActionId("record"),
                    InputToolbarActionId("video"),
                )
        }

        test("given action metadata when resolved then registry preserves app owned command slots") {
            val actionId = InputToolbarActionId("app-owned-action")
            val tool =
                contractTool(actionId.persistedId).copy(
                    enabled = false,
                    tintRole = InputToolbarToolTintRole.Highlight,
                    command = InputEditorCommand.Action(actionId),
                )
            val registry =
                InputToolbarRegistry.create(
                    InputToolbarRegistryState(
                        tools = persistentListOf(tool),
                    ),
                )

            val tools = registry.resolveTools(persistedOrder = emptyList()).associateBy { it.id }

            tools.getValue(actionId).enabled shouldBe false
            tools.getValue(actionId).tintRole shouldBe InputToolbarToolTintRole.Highlight
            tools.getValue(actionId).command shouldBe InputEditorCommand.Action(actionId)
        }
    }

    private fun contractTool(id: String): InputToolbarTool = InputToolbarTool(
        id = InputToolbarActionId(id),
        icon = LomoIcons.Image,
        contentDescriptionRes = android.R.string.ok,
        command = InputEditorCommand.Action(InputToolbarActionId(id)),
        enabled = true,
    )
}
