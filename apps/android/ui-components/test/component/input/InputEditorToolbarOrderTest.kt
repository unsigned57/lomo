package com.lomo.ui.component.input

import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.persistentListOf

class InputEditorToolbarOrderTest : UiComponentsFunSpec() {
    init {
        test("empty persisted order follows app provided toolbar metadata order") {
            val tools = persistentListOf(contractTool("primary"), contractTool("secondary"), contractTool("tertiary"))
            val toolIds =
                InputToolbarRegistry
                    .create(InputToolbarRegistryState(tools = tools))
                    .resolveTools(persistedOrder = emptyList())
                    .map(InputToolbarTool::id)

            toolIds shouldContainExactly
                listOf(
                    InputToolbarActionId("primary"),
                    InputToolbarActionId("secondary"),
                    InputToolbarActionId("tertiary"),
                )
        }

        test("persisted toolbar order is deduplicated and completed with default tools") {
            val tools = persistentListOf(contractTool("primary"), contractTool("secondary"), contractTool("tertiary"))
            val toolIds =
                InputToolbarRegistry
                    .create(InputToolbarRegistryState(tools = tools))
                    .resolveTools(
                        persistedOrder = listOf("tertiary", "primary", "unknown", "tertiary"),
                    ).map(InputToolbarTool::id)

            toolIds shouldContainExactly
                listOf(
                    InputToolbarActionId("tertiary"),
                    InputToolbarActionId("primary"),
                    InputToolbarActionId("secondary"),
                )
        }

        test("action enablement comes from app metadata") {
            val disabledAction =
                InputToolbarRegistry
                    .create(
                        InputToolbarRegistryState(
                            tools = persistentListOf(contractTool("primary").copy(enabled = false)),
                        ),
                    )
                    .resolveTools(persistedOrder = emptyList())
                    .first()

            disabledAction.enabled shouldBe false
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
