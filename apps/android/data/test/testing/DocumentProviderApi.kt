package com.lomo.data.testing

import io.kotest.core.spec.style.FunSpec
import io.mockk.clearStaticMockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlin.reflect.KClass

/** Install the Android stubs once per spec. Each provider starts with fresh answers and call history. */
internal fun FunSpec.documentProviderApi(vararg classes: KClass<*>) {
    beforeSpec { mockkStatic(*classes) }
    afterTest { clearStaticMockk(*classes) }
    afterSpec { unmockkStatic(*classes) }
}
