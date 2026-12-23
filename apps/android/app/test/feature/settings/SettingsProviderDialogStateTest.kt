package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.SyncBackendType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe

class SettingsProviderDialogStateTest : AppFunSpec() {
    init {
        test("provider text route derives provider and secret policy for all remote providers") {
            val dialogState = SettingsDialogState()
            val gitRoute = SettingsDialogRoute.RemoteProviderText(RemoteProviderTextField.GitRemoteUrl)
            val webDavRoute = SettingsDialogRoute.RemoteProviderText(RemoteProviderTextField.WebDavPassword)
            val s3Route = SettingsDialogRoute.RemoteProviderText(RemoteProviderTextField.S3RcloneEncryptedSuffix)

            dialogState.openProviderTextDialog(
                field = RemoteProviderTextField.GitRemoteUrl,
                initialValue = "https://example/repo.git",
            )
            dialogState.providerTextFormState.value shouldBe "https://example/repo.git"
            dialogState.updateProviderTextValue("https://example/updated.git")

            assertSoftly(dialogState) {
                activeProviderDialogRoute shouldBe gitRoute
                gitRoute.provider shouldBe SyncBackendType.GIT
                gitRoute.secret shouldBe false
                providerTextFormState.value shouldBe "https://example/updated.git"
                providerTextFormState.secretVisible shouldBe false
            }

            dialogState.openProviderTextDialog(field = RemoteProviderTextField.WebDavPassword, initialValue = "")
            dialogState.updateProviderTextValue("app-password")
            dialogState.toggleProviderTextSecretVisibility()

            assertSoftly(dialogState) {
                activeProviderDialogRoute shouldBe webDavRoute
                webDavRoute.provider shouldBe SyncBackendType.WEBDAV
                webDavRoute.secret shouldBe true
                providerTextFormState.value shouldBe "app-password"
                providerTextFormState.secretVisible shouldBe true
            }

            dialogState.openProviderTextDialog(
                field = RemoteProviderTextField.S3RcloneEncryptedSuffix,
                initialValue = ".bin",
            )
            dialogState.dismissProviderDialog()

            dialogState.activeProviderDialogRoute shouldBe null
            dialogState.providerTextFormState.value shouldBe ""
            dialogState.providerTextFormState.secretVisible shouldBe false
        }

        test("provider selection and confirmation routes retain provider-specific field identity") {
            val dialogState = SettingsDialogState()
            val selectionRoute =
                SettingsDialogRoute.RemoteProviderSelection(RemoteProviderSelectionField.S3EncryptionMode)
            val confirmationRoute =
                SettingsDialogRoute.RemoteProviderConfirmation(RemoteProviderConfirmationAction.GitResetRepository)

            dialogState.openProviderSelectionDialog(RemoteProviderSelectionField.S3EncryptionMode)
            dialogState.activeProviderDialogRoute shouldBe selectionRoute
            selectionRoute.provider shouldBe SyncBackendType.S3

            dialogState.openProviderConfirmationDialog(RemoteProviderConfirmationAction.GitResetRepository)
            dialogState.activeProviderDialogRoute shouldBe confirmationRoute
            confirmationRoute.provider shouldBe SyncBackendType.GIT
        }
    }
}
